package com.xxt.sign.work

import com.xxt.sign.App
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import com.xxt.sign.sign.SignEngine
import com.xxt.sign.study.StudyApi
import com.xxt.sign.study.StudyCheckStore
import com.xxt.sign.study.StudyCourse
import com.xxt.sign.study.CourseRunQueue
import com.xxt.sign.net.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 「做题」页的独立运行器：只扫章节测验，不碰视频。
 *
 * 和刷课完全分开，复用 [QuizAutoRunner] 的扫描/去重/交卷逻辑，但由用户手动选择课程。
 */
object QuizRunManager {

    data class State(
        val accountId: String = "",
        val paper: String = "",
        val editable: Boolean = false,
        val writing: Boolean = false,
        val storeOnly: Boolean = false,
        val completed: Set<String> = emptySet(),
        val running: Boolean = false,
        val finished: Boolean = false,
        val status: String = "就绪",
        val currentCourse: String = "",
        val currentCourseKey: String = "",
        val currentChapter: String = "",
        val currentChapterId: String = "",
        val doneCourses: Int = 0,
        val totalCourses: Int = 0,
        val totalChapters: Int = 0,
        val submitted: Int = 0,
        val needsHuman: Int = 0,
        val failed: Int = 0,
        /** 当前卷子第几题 / 共几题 */
        val questionIndex: Int = 0,
        val questionTotal: Int = 0,
        /** 按所选章节数计算，整章完成后再更新到下一章。 */
        val percent: Int = 0,
        /** "courseKey#chapterId" -> 已提交 / 需人工 / 未完成 */
        val chapterResults: Map<String, String> = emptyMap(),
        /** 当前正在停留的题目详情；做题页/详情页用它显示题干/选项/大模型输出 */
        val detail: QuizQuestionLive? = null,
        /** 本次运行看过的题目历史（详情页可前后切换） */
        val questions: List<QuizQuestionLive> = emptyList(),
        /** 当前倒计时秒数：本题停留或提交前等待 */
        val waitSeconds: Int = 0,
        /** 倒计时结束的绝对时间（epoch ms），详情页据此计算剩余秒数 */
        val waitUntil: Long = 0L,
        /** 倒计时含义：「识别中」/「本题停留」/「提交前等待」 */
        val waitLabel: String = "",
        /** 刚识别出题干、题库/大模型还在查答案（此时详情页先显示题干和选项） */
        val searching: Boolean = false,
        /** 用户手改过的答案 qid -> value */
        val overrides: Map<String, String> = emptyMap()
    ) {
        fun canEdit(key: String) = running && editable && key.isNotEmpty() && paper == key
    }

    fun chapterResultKey(courseKey: String, chapterId: String): String = "$courseKey#$chapterId"

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var job: Job? = null
    private var calls: QuizCalls? = null
    private var generation = 0L
    private var skip = false
    private var submit = false

    fun isRunning() = state.value.running

    @Synchronized
    private fun change(id: Long, block: (State) -> State) {
        val s = state.value
        if (id != generation || !s.running || s.accountId != Settings.studyAccountId)
            throw CancellationException("做题任务已失效")
        _state.value = block(s)
    }

    @Synchronized
    fun setAnswerOverride(paper: String, qid: String, value: String) {
        val s = state.value
        if (!s.canEdit(paper) || s.accountId != Settings.studyAccountId) return
        fun update(q: QuizQuestionLive) = if (q.paper == paper && q.qid == qid)
            q.copy(answer = value, source = "手动") else q
        // 空字符串表示明确留空，缺少键才表示采用原答案。
        _state.value = s.copy(overrides = s.overrides + (qid to value),
            questions = s.questions.map(::update), detail = s.detail?.let(::update))
    }

    @Synchronized
    fun skipWait(paper: String, qid: String): Boolean {
        val s = state.value
        if (!s.canEdit(paper) || s.detail?.qid != qid || s.waitLabel != "本题停留" ||
            s.waitUntil <= System.currentTimeMillis()) return false
        skip = true
        return true
    }

    @Synchronized
    fun submitNow(paper: String): Boolean {
        val s = state.value
        if (!s.canEdit(paper) || submit) return false
        submit = true
        _state.value = s.copy(editable = false, waitUntil = 0, waitSeconds = 0)
        return true
    }

    private suspend fun waitOrSkip(id: Long, ms: Long) {
        val end = android.os.SystemClock.elapsedRealtime() + ms
        while (true) {
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                if (generation != id) throw CancellationException()
                if (submit || skip) {
                    skip = false
                    return
                }
            }
            val left = end - android.os.SystemClock.elapsedRealtime()
            if (left <= 0) return
            delay(left.coerceAtMost(200))
        }
    }

    @Synchronized
    fun start(accountId: String, courses: List<StudyCourse>, chapterSelection: Map<String, Set<String>>): Boolean {
        if (isRunning() || accountId.isBlank() || accountId != Settings.studyAccountId) return false
        val selected = chapterSelection.mapValues { it.value.toSet() }
        val plan = courses.distinctBy { it.key }.filter { !selected[it.key].isNullOrEmpty() }
        if (plan.isEmpty()) return false
        CourseRunQueue.pauseAll()
        val id = ++generation
        val requests = QuizCalls()
        calls = requests
        _state.value = State(accountId = accountId, running = true, storeOnly = Settings.quizStoreOnly,
            status = "准备中…", totalCourses = plan.size,
            totalChapters = plan.sumOf { selected.getValue(it.key).size })
        job = CoroutineScope(Dispatchers.IO).launch {
            try {
                val account = AccountStore.get(accountId) ?: error("账号不存在")
                val (session, err) = SignEngine.sessionFor(account, requests)
                checkNotNull(session) { err }
                currentCoroutineContext().ensureActive()
                val engine = buildEngine(session, id, requests)
                val runner = QuizAutoRunner(StudyApi(session)) { work ->
                    change(id) {
                        skip = false
                        submit = false
                        it.clearPaper().copy(paper = "$id:${work.key}", currentChapter = work.chapterTitle,
                            currentChapterId = work.chapterId, status = "做题：${work.courseTitle} · ${work.chapterTitle}")
                    }
                    try {
                        engine.run(work).also { result ->
                            if (result.outcome != QuizOutcome.SUBMITTED && result.outcome != QuizOutcome.SAVED) {
                                LogStore.add("[做题] ${work.chapterTitle}：${result.message}", result.outcome.completed)
                            }
                        }
                    } finally {
                        change(id) { it.clearPaper().copy(status = "正在核对剩余测验…") }
                    }
                }
                val counts = mutableMapOf<QuizOutcome, Int>()
                var missing = 0
                var finishedChapters = 0
                fun summary(): String = buildList {
                    counts.forEach { (outcome, n) -> add("${outcome.label} $n 份") }
                    if (finishedChapters > 0) add("已完成 $finishedChapters 章")
                    if (missing > 0) add("未读全 $missing 章")
                }.joinToString("，")
                for ((index, course) in plan.withIndex()) {
                    change(id) { it.copy(currentCourse = course.title, currentCourseKey = course.key,
                        status = "读取测验（${index + 1}/${plan.size}）：${course.title}") }
                    runner.runSelected(course, selected.getValue(course.key)) { chapter, result ->
                        change(id) { s ->
                            if (result.error.isNotBlank()) missing++
                            if (result.finished) finishedChapters++
                            result.papers.values.forEach { counts[it] = counts.getOrDefault(it, 0) + 1 }
                            if (result.papers.isNotEmpty()) {
                                StudyCheckStore.setQuizProgress(accountId, course.key, chapter, result.papers.size,
                                    result.papers.values.count { it.completed })
                            }
                            val key = chapterResultKey(course.key, chapter)
                            s.copy(chapterResults = s.chapterResults + (key to result.label),
                                completed = if (result.complete) s.completed + key else s.completed,
                                submitted = counts.getOrDefault(QuizOutcome.SUBMITTED, 0),
                                needsHuman = counts.getOrDefault(QuizOutcome.HUMAN, 0),
                                failed = counts.getOrDefault(QuizOutcome.FAILED, 0) + missing,
                                percent = (s.chapterResults.size + 1) * 100 / s.totalChapters,
                                status = summary())
                        }
                    }
                    change(id) { it.copy(doneCourses = index + 1) }
                }
                val ok = missing == 0 && counts.keys.all { it.completed || it == QuizOutcome.SAVED }
                val message = (if (ok) "做题完成：" else "做题结束，需核对：") + summary()
                change(id) { it.end(message) }
                LogStore.add("[做题] $message", ok)
            } catch (e: Exception) {
                synchronized(this@QuizRunManager) {
                    if (id == generation && isRunning()) {
                        val reason = if (e is CancellationException) "已停止" else "做题失败：${e.message}"
                        _state.value = state.value.end(reason)
                    }
                }
            } finally {
                requests.cancel()
            }
        }
        return true
    }

    private fun State.clearPaper() = copy(paper = "", editable = false, writing = false, overrides = emptyMap(),
        currentChapter = "", currentChapterId = "", questionIndex = 0, questionTotal = 0,
        detail = null, waitSeconds = 0, waitUntil = 0L, waitLabel = "", searching = false)

    private fun State.end(reason: String) = clearPaper().copy(running = false, finished = true,
        currentCourse = "", currentCourseKey = "", status = reason)

    @Synchronized
    fun stop(reason: String = "用户停止") {
        if (!isRunning()) return
        generation++
        job?.cancel()
        calls?.cancel()
        calls = null
        job = null
        val note = if (state.value.writing) "，请核对已发出的请求" else ""
        _state.value = state.value.end(reason + note)
        LogStore.add("[做题] $reason$note", false)
    }

    @Synchronized
    fun accountChanged(accountId: String) {
        if (state.value.accountId == accountId) return
        stop("账号已切换，做题已停止")
        _state.value = State(accountId = accountId)
    }

    private fun buildEngine(session: com.xxt.sign.net.CxSession, id: Long, requests: QuizCalls): QuizEngine {
        val client = Http.base.newBuilder().eventListener(requests).build()
        return QuizEngine(
            api = WorkApi(session),
            answers = AnswerProvider(
                provider = Settings.quizProvider,
                endpoint = Settings.quizEndpoint,
                token = Settings.quizToken,
                client = client,
                llm = buildLlm(client)
            ),
            config = QuizConfig(
                storeOnly = state.value.storeOnly,
                perQuestionMinSec = Settings.quizPerQuestionMin,
                perQuestionMaxSec = Settings.quizPerQuestionMax,
                submitWaitMinSec = Settings.quizSubmitWaitMin,
                submitWaitMaxSec = Settings.quizSubmitWaitMax,
                gapSeconds = Settings.quizGapSeconds,
                fontThreshold = Settings.quizFontThreshold,
                hitThreshold = Settings.quizHitThreshold,
                llmFallback = Settings.quizLlmFallback
            ),
            decoderFactory = { b64 ->
                FontBytes.decode(b64)?.let { bytes ->
                    FontDecoder(
                        source = AndroidGlyphSource(App.ctx, bytes),
                        references = AndroidReferenceFonts.list(App.ctx),
                        size = 16,
                        fixedThreshold = Settings.quizFontThreshold
                    )
                }
            },
            sleeper = { ms -> waitOrSkip(id, ms) },
            onStep = { index, total ->
                change(id) {
                    val fraction = (index - 1).toFloat() / total.coerceAtLeast(1)
                    val progress = ((it.chapterResults.size + fraction) * 100 / it.totalChapters).toInt()
                    it.copy(questionIndex = index, questionTotal = total, percent = maxOf(it.percent, progress))
                }
            },
            onQuestion = { raw ->
                change(id) { s ->
                    val searching = raw.source == "识别中"
                    val manual = s.overrides[raw.qid]
                    val q = raw.copy(paper = s.paper, answer = manual ?: raw.answer,
                        source = if (manual != null) "手动" else raw.source)
                    val last = s.questions.lastOrNull()
                    val history = if (last?.paper == q.paper && last.qid == q.qid)
                        s.questions.dropLast(1) + q else (s.questions + q).takeLast(100)
                    skip = false
                    s.copy(detail = q, questions = history, editable = !submit,
                        searching = searching, waitSeconds = q.waitSeconds,
                        waitUntil = if (searching) 0L else System.currentTimeMillis() + q.waitSeconds * 1000L,
                        waitLabel = if (searching) "识别中" else "本题停留")
                }
            },
            onSubmitWait = { seconds ->
                change(id) {
                    skip = false
                    it.copy(searching = false, waitSeconds = seconds,
                        waitUntil = System.currentTimeMillis() + seconds * 1000L, waitLabel = "提交前等待")
                }
            },
            shouldSubmitNow = { synchronized(this) { id != generation || submit } },
            overrides = { state.value.overrides },
            lockAnswers = {
                var snapshot = emptyMap<String, String>()
                change(id) {
                    snapshot = it.overrides
                    it.copy(editable = false, writing = true, waitSeconds = 0, waitUntil = 0,
                        status = if (it.storeOnly) "正在暂存…" else "正在交卷并核对结果…")
                }
                snapshot
            }
        )
    }

    private fun buildLlm(client: okhttp3.OkHttpClient): LlmClient? {
        if (!Settings.quizLlmEnabled) return null
        val key = Settings.quizLlmKey.trim()
        if (key.isEmpty()) return null
        return LlmClient(
            http = OkHttpLlmHttp(client),
            apiKey = key,
            baseUrl = Settings.quizLlmBaseUrl,
            model = Settings.quizLlmModel,
            effort = Settings.quizLlmEffort,
            webSearch = Settings.quizWebSearch &&
                Settings.quizLlmBaseUrl.contains("deepseek.com", ignoreCase = true)
        )
    }
}
