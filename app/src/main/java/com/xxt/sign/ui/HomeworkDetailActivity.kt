package com.xxt.sign.ui

import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.radiobutton.MaterialRadioButton
import com.xxt.sign.R
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.Settings
import com.xxt.sign.databinding.ActivityHomeworkDetailBinding
import com.xxt.sign.sign.SignEngine
import com.xxt.sign.work.AnswerProvider
import com.xxt.sign.work.HomeworkAi
import com.xxt.sign.work.HomeworkApi
import com.xxt.sign.work.HomeworkCourse
import com.xxt.sign.work.HomeworkQuestion
import com.xxt.sign.work.HomeworkTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 作业题目详情：可以选题、暂存、交卷，也可以问 AI。
 *
 * 打开链路：task-work 状态页 → doHomeWork 地址 → 按 index 一页一题地取。
 *
 * 写请求只有两种，而且都**只会在用户自己点按钮时**发生：
 *  - 「暂存全部」：逐题暂存本次修改过的答案。
 *  - 「交卷」：复用同一暂存流程，全部成功后再正式提交。
 *
 * 本类不会自动提交，也不会替用户答题：AI 只在用户点「问 AI」（或自己打开
 * 「自动 AI 建议」开关）时查询，仅供用户参考。
 */
class HomeworkDetailActivity : AppCompatActivity() {

    private lateinit var b: ActivityHomeworkDetailBinding

    private lateinit var api: HomeworkApi
    private var provider: AnswerProvider? = null
    private lateinit var entryUrl: String

    private var total = 1
    private var index = 0
    private val questions = HashMap<Int, HomeworkQuestion>()

    /** qid -> 用户选的答案（"A" 或 "AB"），只存在内存里，点暂存/交卷才写服务器 */
    private val answers = HashMap<String, String>()

    /** 只有用户改过的题才需要写回，包括清空先前暂存的多选答案。 */
    private val dirtyQids = mutableSetOf<String>()

    /** 服务端返回的最新作答 id（workRelationAnswerId），暂存后会变 */
    private var answerId = ""

    /** 每题只查一次 AI：qid -> 已拿到的结果（含「没查到」），切回该题时直接复用 */
    private val aiCache = HashMap<String, AiResult>()

    private data class AiResult(val answer: String, val source: String, val raw: String)

    private var loadJob: Job? = null
    private var askJob: Job? = null
    private var workJob: Job? = null
    private var loading = true
    private var askSeq = 0
    private var submitting = false
    private var submitted = false

    /** 已交卷的作业：task-work 给的入口带 status=，只能查看，不能再暂存/交卷 */
    private var reviewOnly = false

    private var types: HomeworkTypes? = null
    private val hasUnsupportedType: Boolean
        get() = questions.values.any { !it.isChoice } || types?.let { it.choiceCount < it.total } == true

    private val accountId: String by lazy { intent.getStringExtra(EXTRA_ACCOUNT_ID) ?: Settings.studyAccountId }
    private val courseTitle: String by lazy { intent.getStringExtra(EXTRA_COURSE_TITLE).orEmpty() }
    private val workTitle: String by lazy { intent.getStringExtra(EXTRA_TITLE).orEmpty() }
    private val workId: String by lazy { intent.getStringExtra(EXTRA_WORK_ID).orEmpty() }
    private val courseId: String by lazy { intent.getStringExtra(EXTRA_COURSE_ID).orEmpty() }
    private val classId: String by lazy { intent.getStringExtra(EXTRA_CLASS_ID).orEmpty() }
    private val cpi: String by lazy { intent.getStringExtra(EXTRA_CPI).orEmpty() }
    private val course by lazy { HomeworkCourse(courseId, classId, cpi, courseTitle) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityHomeworkDetailBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.setNavigationOnClickListener { leaveDetail() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leaveDetail()
        })
        b.tvDetailCourse.text = courseTitle
        b.tvDetailTitle.text = workTitle.ifBlank { getString(R.string.title_homework_detail) }

        b.btnPrev.setOnClickListener { go(-1) }
        b.btnNext.setOnClickListener { go(1) }
        b.btnAsk.setOnClickListener { askAi(questions[index], forced = true) }
        b.btnSave.setOnClickListener { saveAnswers(finalSubmit = false) }
        b.btnSubmit.setOnClickListener { confirmSubmit() }

        b.switchAutoAi.isChecked = Settings.homeworkAutoAi
        b.switchAutoAi.setOnCheckedChangeListener { _, checked ->
            Settings.homeworkAutoAi = checked
            if (checked) {
                askAi(questions[index], forced = false)
            } else {
                resetAiHint()
            }
        }

        provider = HomeworkAi.provider()
        updateButtons()
        load()
    }

    private fun leaveDetail() {
        if (submitting) return toast("正在保存或交卷，请稍候")
        if (dirtyQids.isEmpty() || submitted) return finish()
        MaterialAlertDialogBuilder(this)
            .setTitle("还有 ${dirtyQids.size} 题未暂存")
            .setMessage("离开会丢失这些修改。返回作业后，可以点「暂存全部」保存。")
            .setNegativeButton("继续作答", null)
            .setPositiveButton("放弃修改并离开") { _, _ -> finish() }
            .show()
    }

    override fun onDestroy() {
        loadJob?.cancel()
        askJob?.cancel()
        workJob?.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------ 打开作业

    private fun load() {
        if (workId.isBlank() || courseId.isBlank()) {
            status("缺少作业参数，请返回重进")
            return
        }
        b.detailProgress.visibility = View.VISIBLE
        status("正在打开作业…")
        loadJob = lifecycleScope.launch {
            try {
                check(accountId == Settings.studyAccountId) { "账号已切换，请返回作业列表" }
                val acc = AccountStore.get(accountId) ?: error("账号未选择，请先到「账号」页勾选")
                val (session, err) = SignEngine.sessionFor(acc)
                api = HomeworkApi(checkNotNull(session) { err.ifBlank { "请重新登录" } })
                val resolved = api.resolve(course, workId)
                entryUrl = checkNotNull(resolved.doHomeWorkUrl) { resolved.message }
                types = resolved.types
                // 新作业必须先打开状态页给出的原始入口，继续作答可能直接返回中间某一题。
                val first = api.open(course, workId, entryUrl)
                reviewOnly = first.formFields.isEmpty() || Regex("[?&]status=1(?:&|$)").containsMatchIn(entryUrl)
                answerId = first.answerId.ifEmpty { resolved.answerId }
                if (!reviewOnly && answerId.isEmpty()) {
                    // 部分页面在开始作答后才会在「继续答题」链接上给出记录编号。
                    val started = api.resolve(course, workId)
                    if (started.answerId.isNotEmpty() && started.doHomeWorkUrl != null) {
                        entryUrl = started.doHomeWorkUrl
                        answerId = started.answerId
                    }
                }
                total = maxOf(first.total, first.pageIndex + 1, types?.total ?: 1)
                showPage(rememberPage(first))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status("打开失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                loading = false
                b.detailProgress.visibility = View.GONE
                updateButtons()
            }
        }
    }

    /** 同一题重读表单时保留本地修改。服务端已暂存的答案只在首次加载该题时回显。 */
    private fun rememberPage(q: HomeworkQuestion): HomeworkQuestion {
        val previous = questions[q.pageIndex]
        check(q.pageIndex >= 0 && (previous == null || previous.qid == q.qid)) {
            "题目顺序已变化，请重新打开作业"
        }
        if (previous != null && q.qid in answers) {
            check(previous.type == q.type && previous.options == q.options) {
                "选项已变化，请重新打开作业核对答案"
            }
        }
        check(questions.values.none { it.qid == q.qid && it.pageIndex != q.pageIndex }) {
            "返回了重复题目，请重试"
        }
        if (q.answerId.isNotBlank()) {
            check(answerId.isEmpty() || q.answerId == answerId) { "作答记录已变化，请重新打开作业" }
            answerId = q.answerId
        }
        if (q.isChoice && q.qid !in answers) {
            val stored = q.formFields[q.answerField].orEmpty().trim()
            val selected = if (q.isMulti) {
                q.options.filter { stored.contains(it.key, ignoreCase = true) }.joinToString("") { it.key }
            } else {
                q.options.firstOrNull { it.key.equals(stored, ignoreCase = true) }?.key.orEmpty()
            }
            if (selected.isNotEmpty()) answers[q.qid] = selected
        }
        total = maxOf(total, q.total, q.pageIndex + 1)
        questions[q.pageIndex] = q
        return q
    }

    private suspend fun readPage(target: Int): HomeworkQuestion =
        rememberPage(api.question(entryUrl, workId, answerId, target))

    private fun go(delta: Int) {
        if (submitting || loading) return
        val target = index + delta
        if (target !in 0 until total) return
        val cached = questions[target]
        if (cached != null) {
            showPage(cached)
            return
        }
        loading = true
        b.detailProgress.visibility = View.VISIBLE
        updateButtons()
        status("正在读取第 ${target + 1} 题…")
        loadJob = lifecycleScope.launch {
            try {
                showPage(readPage(target))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status("读取失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                loading = false
                b.detailProgress.visibility = View.GONE
                updateButtons()
            }
        }
    }

    private fun showPage(q: HomeworkQuestion) {
        askJob?.cancel()
        askSeq++
        index = q.pageIndex
        status(if (dirtyQids.isNotEmpty()) "还有 ${dirtyQids.size} 题修改未暂存" else "")
        val suffix = when {
            submitted -> " · 已交卷"
            reviewOnly -> " · 只读"
            else -> ""
        }
        b.tvQuestionMeta.text = "第 ${index + 1}/$total 题 · ${q.typeName}$suffix"
        b.tvQuestionStem.text = q.stem.ifBlank { "（题干为空）" }
        buildOptions(q)
        b.tvHint.text = when {
            submitted -> "已交卷，当前作答只能查看。"
            reviewOnly -> "当前作业只能查看。"
            hasUnsupportedType -> "可以暂存所有已作答的选择题和判断题。其他题型请到学习通完成后交卷。"
            else -> "暂存全部会保存这份作业中已修改的答案。交卷前会再次确认。"
        }
        b.scrollDetail.scrollTo(0, 0)
        updateButtons()
        if (!submitted) afterRender(q)
    }

    /** 渲染完题目后：优先显示已经问过的 AI 结果，没有缓存时才按开关自动问 AI */
    private fun afterRender(q: HomeworkQuestion) {
        val cached = aiCache[q.qid]
        if (cached != null) {
            showAi(cached)
        } else if (Settings.homeworkAutoAi) {
            askAi(q, forced = false)
        } else {
            resetAiHint()
        }
    }

    // ------------------------------------------------------------ 选项

    private fun buildOptions(q: HomeworkQuestion) {
        b.llQuestionOptions.removeAllViews()
        if (!q.isChoice) return
        if (q.options.isEmpty()) {
            b.llQuestionOptions.addView(noteView("没有解析到选项"))
            return
        }
        val current = answers[q.qid].orEmpty()
        val editable = !submitted && !submitting && !reviewOnly && q.answerField.isNotBlank()
        if (!reviewOnly && q.answerField.isBlank()) {
            b.llQuestionOptions.addView(noteView("未找到这道题的作答字段，请重新打开作业"))
        }
        if (q.isMulti) {
            for (opt in q.options) {
                val cb = MaterialCheckBox(this).apply {
                    text = "${opt.key}. ${opt.text}"
                    isChecked = current.contains(opt.key)
                    isEnabled = editable
                    setOnClickListener { toggleMulti(q, opt.key, isChecked) }
                }
                b.llQuestionOptions.addView(cb)
            }
        } else {
            val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
            for (opt in q.options) {
                val rb = MaterialRadioButton(this).apply {
                    id = View.generateViewId()
                    text = if (q.isJudge) opt.text else "${opt.key}. ${opt.text}"
                    isChecked = current == opt.key
                    isEnabled = editable
                    setOnClickListener { selectSingle(q, opt.key) }
                }
                group.addView(rb)
            }
            b.llQuestionOptions.addView(group)
        }
    }

    private fun selectSingle(q: HomeworkQuestion, key: String) {
        if (submitting || submitted || reviewOnly || answers[q.qid] == key) return
        answers[q.qid] = key
        dirtyQids += q.qid
        status("还有 ${dirtyQids.size} 题修改未暂存")
        updateButtons()
    }

    private fun toggleMulti(q: HomeworkQuestion, key: String, checked: Boolean) {
        if (submitting || submitted || reviewOnly) return
        val selected = answers[q.qid].orEmpty().map { it.toString() }.toMutableSet()
        if (checked) selected.add(key) else selected.remove(key)
        // 按选项顺序拼接，和服务端 H5 的拼接方式一致（如 "AB"）
        answers[q.qid] = q.options.map { it.key }.filter { it in selected }.joinToString("")
        dirtyQids += q.qid
        status("还有 ${dirtyQids.size} 题修改未暂存")
        updateButtons()
    }

    private fun noteView(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(ContextCompat.getColor(this@HomeworkDetailActivity, R.color.muted))
        setPadding(0, dp(4), 0, dp(4))
    }

    // ------------------------------------------------------------ 暂存 / 交卷

    private fun confirmSubmit() {
        if (loading || submitting || submitted || reviewOnly || hasUnsupportedType) return
        if (answers.values.none { it.isNotBlank() }) {
            toast("请先作答")
            return
        }
        // 状态页缺少完整题型摘要时，交卷前才补读尚未看过的题。读取失败可以重试。
        if (types?.total != total && questions.size < total) {
            checkRemainingTypes()
            return
        }
        val answered = answers.values.count { it.isNotBlank() }
        MaterialAlertDialogBuilder(this)
            .setTitle("交卷")
            .setMessage("共 $total 题，已读取的题目中有 $answered 题已作答。\n将先暂存所有修改，再提交整份作业。交卷后不能再修改。")
            .setNegativeButton("取消", null)
            .setPositiveButton("交卷") { _, _ -> saveAnswers(finalSubmit = true) }
            .show()
    }

    private fun checkRemainingTypes() {
        loading = true
        updateButtons()
        b.detailProgress.visibility = View.VISIBLE
        loadJob = lifecycleScope.launch {
            try {
                var page = 0
                while (page < total) {
                    if (page !in questions) {
                        status("正在确认题型（${page + 1}/$total）…")
                        if (!readPage(page).isChoice) {
                            status("第 ${page + 1} 题需要在学习通作答。其他已选答案可以暂存。")
                            return@launch
                        }
                    }
                    page++
                }
                status("")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status("题型确认失败，请重试：${e.message}")
                return@launch
            } finally {
                loading = false
                b.detailProgress.visibility = View.GONE
                updateButtons()
            }
            confirmSubmit()
        }
    }

    /** 写入前核对题号、题目和表单，防止翻页失败时把选项写到另一题。 */
    private suspend fun writeAnswer(cached: HomeworkQuestion, tempSave: Boolean) {
        check(accountId == Settings.studyAccountId) { "作业账号已切换，请返回列表" }
        // 新作业可能直到首次暂存才分配编号，此时保留打开作业时返回的原始表单。
        val q = if (answerId.isEmpty()) cached else readPage(cached.pageIndex)
        check(q.qid == cached.qid && q.type == cached.type && q.isChoice) { "题目已变化，请重新打开作业" }
        check(q.formFields.isNotEmpty() && q.answerField.isNotBlank()) { "没有可用的作答表单" }
        val value = answers.getValue(q.qid)
        val form = LinkedHashMap(q.formFields)
        form[q.answerField] = value
        form.putIfAbsent("type${q.qid}", q.type.toString())
        form["questionId"] = q.qid
        form["index"] = q.pageIndex.toString()
        if (answerId.isNotEmpty()) form["workRelationAnswerId"] = answerId
        check(accountId == Settings.studyAccountId) { "作业账号已切换，请返回列表" }
        val result = api.submit(form, tempSave, q.pageUrl)
        check(result.ok) { result.message }
        if (result.answerId.isNotEmpty()) answerId = result.answerId
        if (tempSave && answerId.isEmpty()) {
            val current = api.resolve(course, workId)
            check(current.answerId.isNotEmpty()) { "未能确认作答记录，请重新打开作业检查草稿" }
            answerId = current.answerId
            current.doHomeWorkUrl?.let { entryUrl = it }
        }
    }

    private fun saveAnswers(finalSubmit: Boolean) {
        if (loading || submitting || submitted || reviewOnly) return
        if (finalSubmit && hasUnsupportedType) return
        val pages = questions.values.sortedBy { it.pageIndex }
        val pending = pages.filter { it.qid in dirtyQids }
        val lastAnswered = pages.lastOrNull { !answers[it.qid].isNullOrBlank() }
        if (finalSubmit && lastAnswered == null) return
        if (!finalSubmit && pending.isEmpty()) {
            toast(if (answers.isEmpty()) "请先作答" else "所有修改都已暂存")
            return
        }
        submitting = true
        updateButtons()
        questions[index]?.let(::buildOptions)
        b.detailProgress.visibility = View.VISIBLE
        workJob = lifecycleScope.launch {
            var saved = 0
            try {
                for (q in pending) {
                    status("正在暂存第 ${q.pageIndex + 1} 题（${saved + 1}/${pending.size}）…")
                    writeAnswer(q, tempSave = true)
                    dirtyQids.remove(q.qid)
                    saved++
                }
                if (!finalSubmit) {
                    status("已暂存全部修改，共 $saved 题")
                    return@launch
                }
                status("正在交卷…")
                writeAnswer(checkNotNull(lastAnswered), tempSave = false)
                submitted = true
                setResult(RESULT_OK)
                questions[index]?.let(::showPage)
                status("交卷成功")
                toast("交卷成功")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failed = pending.getOrNull(saved)
                val reason = e.message ?: e.javaClass.simpleName
                if (failed != null) {
                    status("已暂存 $saved/${pending.size} 题，第 ${failed.pageIndex + 1} 题保存失败：$reason。可重试剩余题目。")
                } else {
                    status("交卷未确认：$reason。请核对作业状态。")
                }
            } finally {
                submitting = false
                b.detailProgress.visibility = View.GONE
                questions[index]?.let(::buildOptions)
                updateButtons()
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun updateButtons() {
        val busy = loading || submitting || questions[index] == null
        val editable = !busy && !submitted && !reviewOnly
        b.btnPrev.isEnabled = !busy && index > 0
        b.btnNext.isEnabled = !busy && index + 1 < total
        b.btnAsk.isEnabled = !busy && askJob?.isActive != true
        b.btnSave.isEnabled = editable && dirtyQids.isNotEmpty()
        b.btnSubmit.isEnabled = editable && !hasUnsupportedType
    }

    // ------------------------------------------------------------ AI

    private fun resetAiHint() {
        b.tvAiTitle.text = "AI 建议"
        b.tvAiAnswer.text = "点下方「问 AI」获取建议"
        b.tvAiSource.text = ""
        b.tvAiRaw.text = ""
    }

    private fun showAi(result: AiResult) {
        b.tvAiTitle.text = "AI 建议"
        b.tvAiAnswer.text = result.answer
        b.tvAiSource.text = result.source
        b.tvAiRaw.text = result.raw
    }

    private fun askAi(q: HomeworkQuestion?, forced: Boolean) {
        if (q == null) return
        val p = provider ?: return
        Log.i(TAG, "askAi qid=${q.qid} forced=$forced cached=${aiCache.containsKey(q.qid)}")
        if (!forced) {
            val cached = aiCache[q.qid]
            if (cached != null) {
                showAi(cached)
                return
            }
        }
        askJob?.cancel()
        b.btnAsk.isEnabled = false
        if (!p.configured) {
            b.tvAiTitle.text = "AI 建议"
            b.tvAiAnswer.text = "还没有配置题库 / 大模型"
            b.tvAiSource.text = "到「做题」页 →「答题设置」里配置题库或大模型，再回来点「问 AI」。"
            b.tvAiRaw.text = ""
            b.btnAsk.isEnabled = true
            return
        }
        b.tvAiTitle.text = "AI 建议"
        b.tvAiAnswer.text = "正在问题库 / 大模型…"
        b.tvAiSource.text = HomeworkAi.describe()
        b.tvAiRaw.text = ""
        val qid = q.qid
        val mine = ++askSeq
        askJob = lifecycleScope.launch {
            try {
                p.clearLlmRaw()
                val ans = p.search(q.toWorkQuestion())
                if (mine != askSeq) return@launch
                val result = if (ans == null) {
                    AiResult(
                        answer = "没有找到答案",
                        source = p.lastLlmError.ifBlank { HomeworkAi.describe() },
                        raw = ""
                    )
                } else {
                    val raw = p.lastLlmRaw
                    AiResult(
                        answer = q.prettyAnswer(ans.value).ifBlank { ans.value },
                        source = "来源：${ans.source} · ${HomeworkAi.describe()}",
                        raw = if (raw.isBlank()) "" else "大模型原文：\n$raw"
                    )
                }
                aiCache[qid] = result
                // 用户可能已经切到别的题：只有仍停在这题时才更新界面
                if (mine == askSeq) showAi(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mine != askSeq) return@launch
                val result = AiResult(
                    answer = "问 AI 失败",
                    source = e.message ?: e.javaClass.simpleName,
                    raw = ""
                )
                aiCache[qid] = result
                showAi(result)
            } finally {
                if (mine == askSeq) b.btnAsk.isEnabled = !submitting
            }
        }
    }

    // ------------------------------------------------------------ 杂项

    private fun status(text: String) {
        b.tvDetailStatus.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        b.tvDetailStatus.text = text
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val TAG = "XXT-HW"
        const val EXTRA_WORK_ID = "homework_work_id"
        const val EXTRA_COURSE_ID = "homework_course_id"
        const val EXTRA_CLASS_ID = "homework_class_id"
        const val EXTRA_CPI = "homework_cpi"
        const val EXTRA_COURSE_TITLE = "homework_course_title"
        const val EXTRA_TITLE = "homework_title"
        const val EXTRA_ACCOUNT_ID = "homework_account_id"
    }
}
