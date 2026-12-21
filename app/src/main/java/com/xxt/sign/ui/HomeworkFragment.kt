package com.xxt.sign.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.xxt.sign.R
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import com.xxt.sign.databinding.FragmentHomeworkBinding
import com.xxt.sign.sign.SignEngine
import com.xxt.sign.study.StudyApi
import com.xxt.sign.study.StudyCourseStore
import com.xxt.sign.work.HomeworkApi
import com.xxt.sign.work.HomeworkCourse
import com.xxt.sign.work.HomeworkItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「作业」页（做题页右上角切换过来）。
 *
 * 列出所有**未交**作业；点开详情可以作答，暂存 / 交卷都由用户手动触发，
 * AI 建议复用章节测验的题库 / 大模型配置。
 * 课程列表复用「刷课」页的缓存（[StudyCourseStore]），账号复用 [Settings.studyAccountId]。
 */
class HomeworkFragment : Fragment() {

    private var _b: FragmentHomeworkBinding? = null
    private val b get() = _b!!

    private val adapter = HomeworkAdapter(::openDetail, ::confirmRedo)
    private var loadJob: Job? = null
    private var redoJob: Job? = null
    private var accountId = ""
    private var knownCourses: List<HomeworkCourse> = emptyList()
    private val detailLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            cache = null
            if (_b != null) {
                if (accountId == Settings.studyAccountId) load(force = true) else refreshAccount()
            }
        }
    }

    /**
     * 当前选中的课程（多选，`courseId:clazzId`）。空 = 全部课程。
     *
     * 直接从 [Settings.homeworkCourseFilter] 读，**持久化**：下次进来还是这几个课程。
     * 同时也是刷新范围 —— 只拉这些课程的作业，不再把全部 14 门课扫一遍（慢的根源）。
     */
    private val courseFilterKeys: Set<String> get() = Settings.homeworkCourseFilter

    /** 未过滤的完整列表，过滤时从它里面筛 */
    private var allItems: List<HomeworkItem> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = FragmentHomeworkBinding.inflate(inflater, container, false).also { _b = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.homeworkRecycler.layoutManager = LinearLayoutManager(requireContext())
        b.homeworkRecycler.adapter = adapter
        b.btnHomeworkRefresh.setOnClickListener { load(force = true, refreshCourses = true) }
        b.btnHomeworkFilter.setOnClickListener { showCourseFilter() }
        b.btnHomeworkSettings.setOnClickListener { QuizSettingsDialog.show(this) }

        val acc = AccountStore.get(Settings.studyAccountId)
        accountId = acc?.id.orEmpty()
        refreshHeader(acc)
        if (acc == null) {
            showEmpty("先到「账号」页勾选一个账号，再回来看作业。")
        } else {
            load(force = false)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAccount()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _b != null) refreshAccount()
    }

    private fun refreshAccount() {
        val acc = AccountStore.get(Settings.studyAccountId)
        refreshHeader(acc)
        val id = acc?.id.orEmpty()
        if (id != accountId) {
            loadJob?.cancel()
            redoJob?.cancel()
            b.btnHomeworkFilter.isEnabled = true
            knownCourses = emptyList()
            adapter.submit(emptyList())
            setBusy(false, "")
            status("")
            accountId = id
            allItems = emptyList()
            if (acc == null) {
                showEmpty("先到「账号」页勾选一个账号，再回来看作业。")
            } else {
                load(force = true)
            }
        }
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        redoJob?.cancel()
        _b = null
        super.onDestroyView()
    }

    // ------------------------------------------------------------ 加载

    private fun load(force: Boolean, refreshCourses: Boolean = false) {
        val acc = AccountStore.get(Settings.studyAccountId) ?: return refreshAccount()
        if (acc.id != accountId) return refreshAccount()
        loadJob?.cancel()
        val filter = courseFilterKeys
        refreshHeader(acc)
        allItems = emptyList()
        adapter.submit(emptyList())
        b.tvHomeworkEmpty.visibility = View.GONE
        setBusy(true, "正在读取课程…")
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) { StudyCourseStore.load(acc.id) }
                val stale = snapshot == null || System.currentTimeMillis() - snapshot.savedAt !in 0 until COURSE_CACHE_MS
                knownCourses = snapshot?.courses.orEmpty().map { HomeworkCourse(it.courseId, it.clazzId, it.cpi, it.title) }
                updateFilterButton()
                val existing = cache
                val keys = if (filter.isEmpty()) knownCourses.map { it.key }.toSet() else filter
                if (!force && !stale && existing != null && existing.accountId == acc.id && keys.isNotEmpty() &&
                    existing.courses.containsAll(keys) && System.currentTimeMillis() - existing.at in 0 until CACHE_MS
                ) {
                    allItems = existing.items.filter { it.course.key in keys }
                    applyFilter()
                    updateEmptyState()
                    status("共 ${allItems.size} 份需要处理的作业（缓存）")
                    return@launch
                }
                cache = null
                status("正在准备账号…")
                val (session, err) = SignEngine.sessionFor(acc)
                checkNotNull(session) { err.ifBlank { "账号不可用，请重新登录" } }
                val problems = mutableListOf<String>()
                if (refreshCourses || stale || knownCourses.isEmpty() || !knownCourses.map { it.key }.containsAll(filter)) {
                    status("正在获取课程列表…")
                    val refreshed = try {
                        withContext(Dispatchers.IO) {
                            val courses = StudyApi(session).getCourses()
                            if (courses.isNotEmpty()) {
                                StudyCourseStore.saveCourses(acc.id, courses, StudyCourseStore.load(acc.id)?.chapters.orEmpty())
                            }
                            courses.map { HomeworkCourse(it.courseId, it.clazzId, it.cpi, it.title) }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                    if (refreshed.isNotEmpty()) knownCourses = refreshed
                    else problems += "课程更新失败，暂用缓存"
                    updateFilterButton()
                }
                check(knownCourses.isNotEmpty()) { "未读到课程，请刷新重试" }
                val scope = knownCourses.filter { filter.isEmpty() || it.key in filter }
                check(scope.isNotEmpty()) { "所选课程不在当前账号的课程列表中，请重新选择课程" }
                val hw = HomeworkApi(session)
                val found = linkedMapOf<String, HomeworkItem>()
                val completed = mutableListOf<HomeworkItem>()
                if (filter.size > scope.size) problems += "有 ${filter.size - scope.size} 门所选课程不在当前课程列表中"
                var pages = 0
                fun publish() {
                    allItems = found.values.sortedWith(compareBy({ !it.unsubmitted }, { it.course.title }))
                    applyFilter()
                }
                // 第一轮只读取列表。每页返回后即可打开未交作业，不等待其他课程、成绩或题型。
                scope.forEachIndexed { i, course ->
                    if (acc.id != Settings.studyAccountId) return@launch
                    status("正在读取作业 ${i + 1}/${scope.size}：${course.title}")
                    try {
                        hw.list(course) { items ->
                            if (acc.id != Settings.studyAccountId) throw CancellationException("账号已切换")
                            pages++
                            for (item in items) {
                                if (item.isPendingReview) continue
                                if (item.unsubmitted) found[item.key] = item
                                else if (item.submitted) completed += item
                            }
                            publish()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problems += "${course.title}：${e.message ?: "列表读取失败"}"
                    }
                }
                // 未交作业点开时读取题型。成绩补充可被刷新、筛选或切换账号立即取消。
                setBusy(false, "")
                val unsubmittedCount = found.size
                var changes = 0
                completed.forEachIndexed { i, item ->
                    if (acc.id != Settings.studyAccountId) return@launch
                    status("未交 $unsubmittedCount 份 · 正在补充成绩 ${i + 1}/${completed.size}")
                    val r = hw.resolve(item.course, item.workId)
                    if (acc.id != Settings.studyAccountId) return@launch
                    val scored = if (r.readable) {
                        item.copy(score = r.score, redoable = r.redoable && r.answerId.isNotBlank(), answerId = r.answerId)
                    } else {
                        problems += "${item.title}：${r.message}"
                        item
                    }
                    if (scored.score.isNotBlank() && !scored.belowFull) return@forEachIndexed
                    found[item.key] = scored
                    if (++changes == 1 || changes % 5 == 0) publish()
                }
                if (changes > 0) publish()
                if (acc.id != Settings.studyAccountId) return@launch
                if (problems.isEmpty()) {
                    cache = ListCache(acc.id, scope.map { it.key }.toSet(), allItems, System.currentTimeMillis())
                    updateEmptyState()
                    status("共 ${allItems.size} 份需要处理的作业：未交 ${allItems.count { it.unsubmitted }} 份，可重做 ${allItems.count { it.redoable }} 份")
                } else {
                    val label = if (pages == 0) "读取失败" else "部分数据未读全"
                    val text = "$label（${problems.size} 处）：${problems.first()}。请刷新重试。"
                    if (allItems.isEmpty()) showEmpty(text) else status(text)
                    if (allItems.isEmpty()) status("")
                    LogStore.add("[作业] ${acc.display}：$text", false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val text = "读取失败：${e.message ?: e.javaClass.simpleName}"
                if (allItems.isEmpty()) showEmpty(text)
                status(if (allItems.isEmpty()) "" else text)
            } finally {
                if (isActive) setBusy(false, "")
            }
        }
    }

    // ------------------------------------------------------------ 课程过滤

    /**
     * 按当前选中的课程过滤后提交给列表；空集合 = 全部课程。
     *
     * 过滤是**本地筛 + 决定刷新范围**双重作用 —— 选中的课程会持久化，
     * 下次刷新只拉这些课的作业（见 [load]）。
     *
     * **绝不在这里"自动清理"用户的选择**。曾经写过一段「选中的课程已经不在
     * allItems 里就清掉」的逻辑，结果 allItems 只是「当前有作业的课程」子集，
     * 用户选了一门暂时没作业的课就被整段清空、退回「全部课程」——
     * 表现就是「只勾一门，确定后还是全部」。用户的选择只能由用户自己改。
     */
    private fun applyFilter() {
        val keys = Settings.homeworkCourseFilter
        val filtered = if (keys.isEmpty()) {
            allItems
        } else {
            allItems.filter { it.course.key in keys }
        }
        adapter.submit(filtered)
        updateFilterButton()
    }

    /** 课程完整清单（缓存里的所有课程，不只是有作业的） */
    private fun allKnownCourses(): List<HomeworkCourse> =
        knownCourses

    private fun updateFilterButton() {
        val bb = _b ?: return
        val keys = Settings.homeworkCourseFilter
        bb.btnHomeworkFilter.text = when {
            keys.isEmpty() -> "全部课程"
            keys.size == 1 -> {
                val key = keys.first()
                val title = allKnownCourses().firstOrNull { it.key == key }?.title
                    ?: allItems.firstOrNull { it.course.key == key }?.course?.title
                title ?: "1 门课程"
            }
            else -> "${keys.size} 门课程"
        }
    }

    /**
     * 课程过滤弹窗：**多选**，并且持久化。
     *
     * 课程来源优先用缓存的全量课程（这样第一次进页面、或某门课暂时没作业也能选），
     * 再并上已加载作业里的课程做兜底。
     */
    private fun showCourseFilter() {
        val ctx = context ?: return
        if (accountId != Settings.studyAccountId) return refreshAccount()

        val cached = allKnownCourses()
        val courses = (cached + allItems.map { it.course }).distinctBy { it.key }
        if (courses.isEmpty()) {
            Toast.makeText(ctx, "尚未读取到课程，请刷新作业列表", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = courses.map { it.title }.toTypedArray()
        val current = Settings.homeworkCourseFilter

        // 用可变集合跟踪勾选，而不是 BooleanArray + 事后反查索引 ——
        // 后者在「全选/全不选」的边界上容易把选择丢掉。
        val picked = LinkedHashSet<String>()
        if (current.isEmpty()) {
            picked.addAll(courses.map { it.key })   // 全部 = 弹窗里显示成全选
        } else {
            picked.addAll(current.filter { key -> courses.any { it.key == key } })
        }
        val checked = BooleanArray(courses.size) { courses[it].key in picked }

        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle("选择要显示/刷新的课程（可多选）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val key = courses[which].key
                if (isChecked) picked.add(key) else picked.remove(key)
            }
            .setPositiveButton("确定", null)   // 先不挂回调，见下面 create() 之后重设
            .setNeutralButton("全部课程", null)
            .setNegativeButton("取消", null)

        val dialog = builder.create()
        dialog.show()

        val ownerId = accountId
        fun select(keys: Set<String>) {
            dialog.dismiss()
            if (ownerId != Settings.studyAccountId || ownerId != accountId) return refreshAccount()
            if (keys == current) return
            Settings.homeworkCourseFilter = keys
            load(force = false)
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener { select(picked.toSet()) }
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener { select(emptySet()) }
    }

    // ------------------------------------------------------------ UI

    private fun refreshHeader(acc: com.xxt.sign.core.Account?) {
        val bb = _b ?: return
        bb.tvHomeworkAccount.text =
            if (acc == null) getString(R.string.title_homework) + "账号：未选择"
            else "${getString(R.string.title_homework)}账号：${acc.display}"
        bb.tvHomeworkHint.text = if (acc == null) {
            "先在「账号」页勾选账号，再刷新作业列表。题目和 AI 建议只读取；暂存/交卷需要你在详情页手动点。"
        } else {
            "只读取题目和 AI 建议；暂存/交卷由你在详情页手动操作。" +
                "右上角「按课程过滤」可多选课程并记住，以后只刷新选中的课程。"
        }
    }

    private fun setBusy(busy: Boolean, text: String) {
        val bb = _b ?: return
        bb.homeworkProgress.visibility = if (busy) View.VISIBLE else View.GONE
        bb.btnHomeworkRefresh.isEnabled = !busy
        if (text.isNotBlank()) status(text)
    }

    private fun status(text: String) {
        val bb = _b ?: return
        bb.tvHomeworkStatus.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        bb.tvHomeworkStatus.text = text
    }

    private fun showEmpty(text: String) {
        val bb = _b ?: return
        adapter.submit(emptyList())
        bb.tvHomeworkEmpty.text = text
        bb.tvHomeworkEmpty.visibility = View.VISIBLE
    }

    private fun updateEmptyState() {
        val bb = _b ?: return
        if (adapter.itemCount == 0) {
            bb.tvHomeworkEmpty.text = if (courseFilterKeys.isNotEmpty()) {
                "选中的课程下没有需要处理的作业，点右上角可以改选课程。"
            } else {
                "没有需要处理的作业（未交的、以及分数不满可重做的都会显示在这里）。"
            }
            bb.tvHomeworkEmpty.visibility = View.VISIBLE
        } else {
            bb.tvHomeworkEmpty.visibility = View.GONE
        }
    }

    private fun openDetail(item: HomeworkItem) {
        if (redoJob?.isActive == true) return
        if (accountId != Settings.studyAccountId) return refreshAccount()
        if (allItems.none { it === item }) return
        launchDetail(item)
    }

    private fun launchDetail(item: HomeworkItem) {
        val ctx = context ?: return
        detailLauncher.launch(
            Intent(ctx, HomeworkDetailActivity::class.java).apply {
                putExtra(HomeworkDetailActivity.EXTRA_ACCOUNT_ID, accountId)
                putExtra(HomeworkDetailActivity.EXTRA_WORK_ID, item.workId)
                putExtra(HomeworkDetailActivity.EXTRA_COURSE_ID, item.course.courseId)
                putExtra(HomeworkDetailActivity.EXTRA_CLASS_ID, item.course.clazzId)
                putExtra(HomeworkDetailActivity.EXTRA_CPI, item.course.cpi)
                putExtra(HomeworkDetailActivity.EXTRA_COURSE_TITLE, item.course.title)
                putExtra(HomeworkDetailActivity.EXTRA_TITLE, item.title)
            }
        )
    }

    // ------------------------------------------------------------ 重做

    private fun confirmRedo(item: HomeworkItem) {
        val ctx = context ?: return
        if (accountId != Settings.studyAccountId) return refreshAccount()
        if (allItems.none { it === item }) return
        val ownerId = accountId
        val scoreText = if (item.score.isNotBlank()) "当前成绩 ${item.score} 分。" else ""
        MaterialAlertDialogBuilder(ctx)
            .setTitle("重做作业")
            .setMessage(
                "${scoreText}重做会覆盖前一次作答记录，作业成绩按最高分计算。\n\n" +
                    "确定重做《${item.title}》吗？"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("重做") { _, _ -> doRedo(item, ownerId) }
            .show()
    }

    private fun doRedo(item: HomeworkItem, ownerId: String) {
        if (ownerId != accountId || ownerId != Settings.studyAccountId) return refreshAccount()
        if (allItems.none { it === item }) return
        if (item.answerId.isBlank()) {
            Toast.makeText(requireContext(), "缺少作答记录 id，先点「刷新作业列表」", Toast.LENGTH_SHORT).show()
            return
        }
        if (redoJob?.isActive == true) return
        val acc = AccountStore.get(ownerId) ?: return
        loadJob?.cancel()
        b.btnHomeworkFilter.isEnabled = false
        setBusy(true, "正在重做《${item.title}》…")
        redoJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (session, err) = SignEngine.sessionFor(acc)
                val hw = HomeworkApi(checkNotNull(session) { err.ifBlank { "请重新登录" } })
                if (ownerId != Settings.studyAccountId) return@launch
                cache = null
                val r = hw.redo(item.course, item.workId, item.answerId)
                if (ownerId != Settings.studyAccountId) return@launch
                if (!r.ok) {
                    val reason = if (r.uncertain) r.message else "重做失败：${r.message}"
                    if (r.uncertain) {
                        allItems = allItems.map { if (it.key == item.key) it.copy(redoable = false) else it }
                        applyFilter()
                    }
                    status(reason)
                    Toast.makeText(requireContext(), reason, Toast.LENGTH_LONG).show()
                    return@launch
                }
                com.xxt.sign.work.HomeworkDrafts(requireContext(), ownerId, item.course, item.workId).apply {
                    awaitingConfirmation = false
                    clear()
                }
                LogStore.add("[作业] ${acc.display}：重做 ${item.course.title}《${item.title}》")
                Toast.makeText(requireContext(), "已重做，正在打开…", Toast.LENGTH_SHORT).show()
                load(force = true)
                if (!isHidden) launchDetail(item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status("重做失败，请刷新作业列表")
                Toast.makeText(
                    requireContext(),
                    "重做失败：${e.message ?: e.javaClass.simpleName}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                if (isActive) {
                    _b?.btnHomeworkFilter?.isEnabled = true
                    if (loadJob?.isActive != true) setBusy(false, "")
                }
            }
        }
    }

    private data class ListCache(val accountId: String, val courses: Set<String>, val items: List<HomeworkItem>, val at: Long)

    private companion object {
        const val CACHE_MS = 10 * 60 * 1000L
        const val COURSE_CACHE_MS = 30 * 60 * 1000L
        var cache: ListCache? = null
    }
}
