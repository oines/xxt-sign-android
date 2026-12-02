package com.xxt.sign

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import com.xxt.sign.sign.SignEngine
import com.xxt.sign.study.StudyApi
import com.xxt.sign.work.AndroidGlyphSource
import com.xxt.sign.work.AndroidReferenceFonts
import com.xxt.sign.work.AnswerProvider
import com.xxt.sign.work.FontBytes
import com.xxt.sign.work.FontDecoder
import com.xxt.sign.work.LlmClient
import com.xxt.sign.study.CourseAuditStore
import com.xxt.sign.study.CourseAuditor
import com.xxt.sign.study.CourseSweepCursor
import com.xxt.sign.study.StudyManager
import com.xxt.sign.study.StudyPlan
import com.xxt.sign.work.QuizAutoRunner
import com.xxt.sign.work.QuizConfig
import com.xxt.sign.work.QuizEngine
import com.xxt.sign.work.WorkApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * 课程学习自动处理服务：负责章节测验巡检和课程进度体检。
 * 签到由签到页按用户操作触发，不在后台自动执行。
 */
class CourseAutomationService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /** 挂机答题单独跑，别把签到巡检堵住 */
    private var quizJob: Job? = null
    private val quizLock = Mutex()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFY_ONGOING, buildOngoing("课程自动处理准备中…"), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFY_ONGOING, buildOngoing("课程自动处理准备中…"))
        }
        if (job == null) {
            running = true
            job = scope.launch { loop() }
            LogStore.add("课程自动处理已启动")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        job?.cancel()
        scope.cancel()
        LogStore.add("课程自动处理已停止")
        super.onDestroy()
    }

    private suspend fun loop() {
        while (scope.isActive) {
            runCatching { round() }
                .onFailure { LogStore.add("[巡检] 异常：${it.message}", false) }
            delay(60_000L)
        }
    }

    private suspend fun round() {
        maybeSweepCourse()
        val active = com.xxt.sign.study.CourseRunQueue.anyActive()
        updateOngoing(if (active) "课程任务运行中 · 测验自动巡检待命" else "课程自动处理待命")
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ONGOING, "课程自动处理", NotificationManager.IMPORTANCE_LOW).apply {
                description = "章节测验与课程体检状态"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, "测验提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "章节测验巡检结果"
                enableVibration(true)
            }
        )
    }

    private fun contentIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
        return PendingIntent.getActivity(
            this, 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stopIntent(): PendingIntent {
        val i = Intent(this, CourseAutomationService::class.java).setAction(ACTION_STOP)
        return PendingIntent.getService(
            this, 1, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    // ------------------------------------------------------ 挂机答题

    /** LLM 只在开关打开且填了 key 时启用 */
    private fun buildLlm(): LlmClient? {
        if (!Settings.quizLlmEnabled) return null
        val key = Settings.quizLlmKey.trim()
        if (key.isEmpty()) return null
        return LlmClient(
            apiKey = key,
            baseUrl = Settings.quizLlmBaseUrl,
            model = Settings.quizLlmModel
        )
    }

    private fun maybeStartQuizPatrol() {
        // 课程暂停也算「用户开了这门课」：视频可以停，测验照样继续做。
        // 只有一次都没点过开始的账号才不跑，避免无谓请求。
        if (com.xxt.sign.study.CourseRunQueue.states.value.isEmpty()) return
        val acc = AccountStore.get(Settings.studyAccountId) ?: return
        if (System.currentTimeMillis() - Settings.quizLastPatrolAt < Settings.quizPatrolMinutes * 60_000L) return
        if (quizJob?.isActive == true) return
        Settings.quizLastPatrolAt = System.currentTimeMillis()
        quizJob = scope.launch {
            quizLock.withLock {
                runCatching { quizPatrol(acc) }
                    .onFailure { LogStore.add("[测验] 巡检异常：${it.message}", false) }
            }
        }
    }

    /** 每轮体检一门课（轮转），把视频缺口排进刷课流水线 */
    private suspend fun maybeSweepCourse() {
        if (!com.xxt.sign.study.CourseRunQueue.anyActive()) return
        if (quizLock.isLocked) return
        if (StudyManager.isRunning()) return
        if (System.currentTimeMillis() - Settings.courseSweepLastAt < Settings.quizPatrolMinutes * 60_000L) return
        Settings.courseSweepLastAt = System.currentTimeMillis()
        val acc = AccountStore.get(Settings.studyAccountId) ?: return

        val (session, err) = SignEngine.sessionFor(acc)
        if (session == null) {
            LogStore.add("[体检] 登录失败：$err", false)
            return
        }
        val studyApi = StudyApi(session)
        val courses = runCatching { studyApi.getCourses() }.getOrDefault(emptyList())
        if (courses.isEmpty()) return

        val index = CourseSweepCursor.next(acc.id, courses.size)
        val course = courses[index]
        val page = runCatching { studyApi.getChapterPage(course) }.getOrNull()
        val chapters = page?.chapters.orEmpty()
        if (chapters.isEmpty()) return

        val result = CourseAuditor(studyApi).audit(
            course, chapters, page?.donePoints ?: -1, page?.totalPoints ?: -1
        ) { updateOngoing("体检：$it") }

        // 写回缓存，首页据此显示"还差几个任务点"
        val merged = CourseAuditStore.load(acc.id).filterNot { it.courseId == course.courseId } + result.audit
        CourseAuditStore.save(acc.id, merged)

        val a = result.audit
        updateOngoing("体检 ${index + 1}/${courses.size} · ${a.headline()}")

        if (result.videoChapters.isEmpty()) {
            if (a.onlyHumanLeft || a.allGreen) notifyAlert(a.headline(), "自动能做的都做完了，剩下要你本人处理", high = false)
            return
        }
        if (Settings.quizStoreOnly) {
            LogStore.add("[体检] ${a.headline()}；「只暂存」开着，先不动视频", true)
            return
        }
        // 视频缺口 → 排给刷课流水线（刷完下一轮体检会重新数，测验由巡检接着做）
        StudyManager.plan = StudyPlan(
            accountId = acc.id,
            courses = listOf(course),
            chapterSelection = mapOf(course.key to result.videoChapters.map { it.id }.toSet()),
            concurrency = Settings.studyConcurrency,
            speed = Settings.studySpeed
        )
        LogStore.add("[体检] ${a.headline()}；开始刷 ${result.videoChapters.size} 章视频", true)
        StudyManager.start()
    }

    private suspend fun quizPatrol(acc: com.xxt.sign.core.Account) {
        val (session, err) = SignEngine.sessionFor(acc)
        if (session == null) {
            LogStore.add("[测验] 登录失败：$err", false)
            return
        }
        val studyApi = StudyApi(session)
        val courses = runCatching { studyApi.getCourses() }.getOrDefault(emptyList())
        if (courses.isEmpty()) return

        val config = QuizConfig(
            storeOnly = Settings.quizStoreOnly,
            perQuestionMinSec = Settings.quizPerQuestionMin,
            perQuestionMaxSec = Settings.quizPerQuestionMax,
            submitWaitMinSec = Settings.quizSubmitWaitMin,
            submitWaitMaxSec = Settings.quizSubmitWaitMax,
            gapSeconds = Settings.quizGapSeconds,
            fontThreshold = Settings.quizFontThreshold,
            hitThreshold = Settings.quizHitThreshold,
            llmFallback = Settings.quizLlmFallback
        )
        val engine = QuizEngine(
            api = WorkApi(session),
            answers = AnswerProvider(
                provider = Settings.quizProvider,
                endpoint = Settings.quizEndpoint,
                token = Settings.quizToken,
                llm = buildLlm()
            ),
            config = config,
            decoderFactory = { b64 ->
                FontBytes.decode(b64)?.let { bytes ->
                    FontDecoder(
                        source = AndroidGlyphSource(this, bytes),
                        references = AndroidReferenceFonts.list(this),
                        size = 16,
                        fixedThreshold = Settings.quizFontThreshold
                    )
                }
            },
            log = { msg, ok -> LogStore.add(msg, ok) }
        )
        val runner = QuizAutoRunner(acc.id, studyApi, WorkApi(session), engine)
        // 一轮把当前这门课的测验都摸到（游标轮换课程），否则 58 章要轮好几轮才能碰到
        val pass = runner.patrol(courses, maxCourses = 1, maxQuizzes = 8, maxChaptersPerCourse = 400)
        if (pass.empty) return

        // 每份都要有下落：交了的带分数，没交的说原因
        pass.results.forEach { r ->
            val head = "${r.courseTitle.ifBlank { "课程" }} · ${r.title}"
            when {
                r.needsHuman -> LogStore.add("[测验] $head 需人工：${r.message}", false)
                r.submitted && r.score.isNotBlank() ->
                    LogStore.add("[测验] 已交《$head》：${r.score} 分（答上 ${r.answered}/${r.total}）", true)
                r.submitted -> LogStore.add("[测验] 已交《$head》：答上 ${r.answered}/${r.total}（回查未出分）", true)
                else -> LogStore.add("[测验] $head 没交上：${r.message}", false)
            }
        }

        val lines = pass.results.map { r ->
            val head = r.courseTitle.ifBlank { "课程" } + " · " + r.title
            when {
                r.needsHuman -> "$head：需人工（${r.message}）"
                r.submitted -> {
                    val score = if (r.score.isBlank()) "" else "${r.score} 分｜"
                    val low = if (r.isLowConfidence(Settings.quizHitThreshold)) "（低置信，建议回看）" else ""
                    "$head：$score 答上 ${r.answered}/${r.total} 题$low"
                }
                else -> "$head：${r.message}"
            }
        }
        val submitted = pass.results.count { it.submitted }
        val bank = pass.results.sumOf { it.bankHits }
        val byLlm = pass.results.sumOf { it.llmHits }
        val blank = pass.results.sumOf { it.blanks }
        val title = when {
            pass.pendingHuman > 0 -> "章节测验：$submitted 份已交，${pass.pendingHuman} 份需人工"
            submitted > 0 -> "章节测验：已自动交 $submitted 份"
            else -> "章节测验：${pass.results.size} 份没交上"
        }
        val summary = "答上 ${bank + byLlm} 题 · $blank 题没把握"
        notifyAlert(title, (listOf(summary) + lines).joinToString("\n"), high = pass.pendingHuman > 0)
    }

    private fun buildOngoing(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_tab_study)
            .setContentTitle("课程自动处理")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .addAction(0, "停止", stopIntent())
            .build()

    private fun updateOngoing(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFY_ONGOING, buildOngoing(text))
    }

    private fun notifyAlert(title: String, text: String, high: Boolean) {
        val n = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_tab_quiz)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setPriority(if (high) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(contentIntent())
            .build()
        getSystemService(NotificationManager::class.java).notify(System.currentTimeMillis().toInt(), n)
    }

    companion object {
        const val ACTION_STOP = "com.xxt.sign.COURSE_AUTOMATION_STOP"
        private const val CHANNEL_ONGOING = "xxt_monitor"
        private const val CHANNEL_ALERT = "xxt_alert"
        private const val NOTIFY_ONGOING = 1001

        @Volatile
        var running: Boolean = false
            private set

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, CourseAutomationService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, CourseAutomationService::class.java))
            running = false
        }
    }
}
