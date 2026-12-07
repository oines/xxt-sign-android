package com.xxt.sign.sign

import android.content.Context
import com.hyphenate.EMCallBack
import com.hyphenate.EMConnectionListener
import com.hyphenate.EMError
import com.hyphenate.EMMessageListener
import com.hyphenate.chat.EMClient
import com.hyphenate.chat.EMLoginExtensionInfo
import com.hyphenate.chat.EMMessage
import com.hyphenate.chat.EMOptions
import com.xxt.sign.core.Account
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import com.xxt.sign.net.CxApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 环信 IM 长连接：学习通官方「秒弹」用的就是它。
 *
 * ## 为什么只接**刷课账号**这一个通道
 *
 * 一条环信长连接只能登一个 IM 账号，而一个 IM 账号只能收到**它自己所在课堂**的推送。
 * 多账号各连一条既不现实（SDK 是进程级单例），也会互相踢。
 * 所以这里的账号固定取 [Settings.studyAccountId]（刷课页选的那个），
 * 推送只代表「这个账号的课堂里出现了签到」；真正的提交仍然按签到页勾选的账号走。
 *
 * ## 流程
 * 1. 用该账号的 Cookie 调 `userLogin4Uname.do` 拿 `imAccount` 口令（DES 密文，内存里解密）；
 * 2. 初始化环信 SDK（AppKey `cx-dev#cxstudy`），`setCustomOSPlatform(2)` 让它和手机端
 *    官方 App 分成两个平台，不互相顶下线；
 * 3. 监听群消息 `ext.attachment.att_chat_course`（`atype == 2` 签到 / `74` 签退）；
 * 4. 收到后拉一次 `signDetail(aid)` 确认还在进行，再通过 [events] / [onPushAlert] 交给界面。
 */
object ImPushManager {

    enum class State { STOPPED, CONNECTING, CONNECTED, DISCONNECTED, KICKED, ERROR }

    data class Status(
        val state: State = State.STOPPED,
        val accountId: String = "",
        val accountName: String = "",
        val detail: String = "未开启"
    )

    /** 一次秒弹：推送内容 + 已经核实过的活动 + 推送来自哪个账号 */
    data class PushEvent(
        val notice: ImSignNotice,
        val detected: SignPlanner.Detected,
        val sourceAccountId: String,
        val sourceAccountName: String,
        val receivedAt: Long = System.currentTimeMillis()
    )

    /**
     * 自定义平台代号（SDK 只定义「1–100 的自定义代号」，2 是本项目的约定值）。
     * 作用：服务端把本机当成另一个平台的设备，不会和手机上的官方学习通互踢。
     */
    private const val OS_PLATFORM_CUSTOM = 2
    private const val CUSTOM_DEVICE_NAME = "XXTSign-Client"

    /** 忽略超过 5 分钟的历史离线消息，防止刚连上时把旧签到弹出来 */
    internal const val MAX_MSG_AGE_MS = 5 * 60_000L

    /** 同一个 aid 10 分钟内只弹一次 */
    internal const val DEDUP_TTL_MS = 10 * 60_000L

    private const val LOGIN_TIMEOUT_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectLock = Mutex()

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /** replay = 1：界面重建（旋转 / 从后台回来）还能拿到最近一次推送 */
    private val _events = MutableSharedFlow<PushEvent>(replay = 1, extraBufferCapacity = 8)
    val events: SharedFlow<PushEvent> = _events.asSharedFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var sdkInitialized = false

    @Volatile
    private var listenersRegistered = false

    @Volatile
    private var activeAccount: Account? = null

    @Volatile
    private var activeImUser: String = ""

    @Volatile
    private var latestPendingEvent: PushEvent? = null

    /** 后台通知回调：由 [SignPushService] 注册，App 不在前台时弹通知 */
    @Volatile
    var onPushAlert: ((PushEvent) -> Unit)? = null

    private val dedupLock = Any()
    private val recentAids = LinkedHashMap<String, Long>()

    private val connectionListener = object : EMConnectionListener {
        override fun onConnected() {
            val acc = activeAccount ?: return
            _status.value = Status(
                state = State.CONNECTED,
                accountId = acc.id,
                accountName = acc.display,
                detail = "已连接（${acc.display}）"
            )
            LogStore.add("[IM] 环信长连接已建立（${acc.display}）", true)
        }

        override fun onDisconnected(errorCode: Int) {
            val acc = activeAccount ?: return
            if (_status.value.state == State.STOPPED || _status.value.state == State.KICKED) return
            val detail = when (errorCode) {
                EMError.USER_LOGIN_ANOTHER_DEVICE -> "账号在其它设备登录，已暂停"
                EMError.USER_REMOVED -> "环信账号状态异常"
                else -> "连接断开（$errorCode），SDK 会自动重连"
            }
            val nextState =
                if (errorCode == EMError.USER_LOGIN_ANOTHER_DEVICE) State.KICKED else State.DISCONNECTED
            _status.value = Status(nextState, acc.id, acc.display, detail)
            LogStore.add("[IM] $detail", false)
        }

        override fun onLogout(errorCode: Int, info: EMLoginExtensionInfo?) {
            val acc = activeAccount ?: return
            val dev = info?.deviceInfo?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
            val detail = if (errorCode == EMError.USER_LOGIN_ANOTHER_DEVICE) {
                "环信账号在其它设备登录$dev，已暂停监听"
            } else {
                "环信连接已退出（code=$errorCode$dev）"
            }
            _status.value = Status(State.KICKED, acc.id, acc.display, detail)
            LogStore.add("[IM] $detail", false)
        }
    }

    private val messageListener = EMMessageListener { messages ->
        messages.forEach { handleIncomingMessage(it) }
    }

    // -------------------------------------------------------------- 对外状态

    /** 取出尚未处理的最新秒弹（5 分钟内有效）；[aid] 非空时只匹配该活动 */
    fun peekPending(aid: String? = null): PushEvent? {
        val ev = latestPendingEvent ?: return null
        if (System.currentTimeMillis() - ev.receivedAt > MAX_MSG_AGE_MS) {
            latestPendingEvent = null
            return null
        }
        if (!aid.isNullOrBlank() && ev.detected.aid != aid) return null
        return ev
    }

    /**
     * 标记这条推送已被用户处理（点了「立即签到」或「忽略」）。
     * **只在用户真正处理时调用**：太早清掉会让旋转屏幕后的卡片凭空消失。
     */
    fun consumePending(aid: String) {
        val ev = latestPendingEvent ?: return
        if (ev.detected.aid == aid) latestPendingEvent = null
    }

    fun clearPending() {
        latestPendingEvent = null
    }

    /** 刷课页选中的那个账号 */
    fun studyAccount(): Account? {
        val id = Settings.studyAccountId
        if (id.isBlank()) return null
        return AccountStore.get(id)
    }

    // -------------------------------------------------------------- 连接管理

    /**
     * 启动（或切换账号后重启）长连接。
     *
     * @return null = 已连上；非空 = 失败原因（给界面直接显示）
     */
    suspend fun start(ctx: Context): String? = connectLock.withLock {
        val appCtx = ctx.applicationContext
        appContext = appCtx

        val account = studyAccount()
        if (account == null) {
            val msg = if (Settings.studyAccountId.isBlank()) {
                "先在「刷课」页选一个账号，推送通道用它登录"
            } else {
                "刷课账号已被删除，请重新选择"
            }
            _status.value = Status(State.ERROR, "", "", msg)
            return@withLock msg
        }

        val current = _status.value
        if (current.state == State.CONNECTED && current.accountId == account.id) {
            return@withLock null
        }

        activeAccount = account
        _status.value = Status(
            state = State.CONNECTING,
            accountId = account.id,
            accountName = account.display,
            detail = "正在连接环信（${account.display}）…"
        )

        return@withLock try {
            val (session, err) = SignEngine.sessionFor(account)
            if (session == null) error("账号会话不可用：$err")
            val creds = session.fetchImCredentials()
                ?: error("没取到 IM 凭证，请重新登录该账号后再试")

            ensureSdkInitialized(appCtx)
            loginEasemob(creds.username, creds.password)
            activeImUser = creds.username
            _status.value = Status(
                state = State.CONNECTED,
                accountId = account.id,
                accountName = account.display,
                detail = "已连接（${account.display}）"
            )
            LogStore.add("[IM] 已连接环信推送，监听账号：${account.display}", true)
            null
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            _status.value = Status(
                state = State.ERROR,
                accountId = account.id,
                accountName = account.display,
                detail = "连接失败：$msg"
            )
            LogStore.add("[IM] 启动失败：$msg", false)
            msg
        }
    }

    /** 停止监听并退出环信连接 */
    suspend fun stop() = connectLock.withLock {
        val wasRunning = _status.value.state != State.STOPPED
        activeAccount = null
        activeImUser = ""
        latestPendingEvent = null
        if (sdkInitialized) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val client = EMClient.getInstance()
                    if (client.isLoggedIn) client.logout(false)
                }
            }
        }
        _status.value = Status()
        if (wasRunning) LogStore.add("[IM] 已停止环信长连接监听", true)
    }

    /** 供 Service.onDestroy 调用：在独立作用域里安全登出，不受服务协程取消影响 */
    fun stopAsync() {
        scope.launch { runCatching { stop() } }
    }

    // -------------------------------------------------------------- 环信 SDK

    private suspend fun ensureSdkInitialized(appCtx: Context) {
        if (sdkInitialized) {
            registerListeners()
            return
        }
        // EMClient.init 会初始化本地存储和网络线程，按官方建议放主线程
        withContext(Dispatchers.Main.immediate) {
            synchronized(this@ImPushManager) {
                if (!sdkInitialized) {
                    val options = EMOptions().apply {
                        appKey = ImSignParser.EASEMOB_APP_KEY
                        setCustomOSPlatform(OS_PLATFORM_CUSTOM)
                        setCustomDeviceName(CUSTOM_DEVICE_NAME)
                        requireAck = true
                        requireDeliveryAck = false
                        setAutoDownloadThumbnail(false)
                        isDeleteMessagesAsExitGroup = true
                        autoLogin = false
                    }
                    EMClient.getInstance().init(appCtx, options)
                    EMClient.getInstance().setDebugMode(false)
                    sdkInitialized = true
                }
                registerListeners()
            }
        }
    }

    private fun registerListeners() {
        if (listenersRegistered) return
        synchronized(this) {
            if (listenersRegistered) return
            val client = EMClient.getInstance()
            client.addConnectionListener(connectionListener)
            client.chatManager().addMessageListener(messageListener)
            listenersRegistered = true
        }
    }

    private suspend fun loginEasemob(username: String, password: String) =
        withTimeout(LOGIN_TIMEOUT_MS) {
            val client = EMClient.getInstance()
            if (client.isLoggedIn && client.currentUser == username) {
                registerListeners()
                return@withTimeout
            }
            if (client.isLoggedIn) {
                withContext(Dispatchers.IO) { runCatching { client.logout(false) } }
            }
            suspendCancellableCoroutine<Unit> { cont ->
                client.login(username, password, object : EMCallBack {
                    override fun onSuccess() {
                        registerListeners()
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onError(code: Int, error: String?) {
                        if (code == EMError.USER_ALREADY_LOGIN && client.currentUser == username) {
                            registerListeners()
                            if (cont.isActive) cont.resume(Unit)
                            return
                        }
                        if (cont.isActive) {
                            cont.resumeWithException(
                                IllegalStateException("环信登录失败[$code]：${error ?: "未知错误"}")
                            )
                        }
                    }
                })
            }
        }

    // -------------------------------------------------------------- 消息处理

    private fun handleIncomingMessage(message: EMMessage) {
        if (message.direct() != EMMessage.Direct.RECEIVE) return

        val now = System.currentTimeMillis()
        val msgTime = message.msgTime
        val ext = runCatching { message.ext() }.getOrNull() ?: return
        val rawAttachment = ext["attachment"] ?: return

        val notice = ImSignParser.parseAttachment(rawAttachment, if (msgTime > 0L) msgTime else now)
        if (notice == null) {
            // 群里还有普通聊天 / 其它类型卡片，这里只留一行可排查的痕迹
            LogStore.add("[IM] 忽略非签到消息：${rawAttachment.toString().take(160)}", false)
            return
        }
        if (!isFreshMessage(msgTime, now)) {
            LogStore.add("[IM] 忽略历史消息：${notice.displayTitle}（aid=${notice.aid}）", true)
            return
        }
        if (!recordAidIfNew(notice.aid, now)) return

        scope.launch { processNotice(notice) }
    }

    private suspend fun processNotice(notice: ImSignNotice) {
        val src = activeAccount ?: return
        val (session, err) = SignEngine.sessionFor(src)
        if (session == null) {
            LogStore.add("[IM] 收到 ${notice.displayTitle}，但账号会话不可用：$err", false)
            forgetAid(notice.aid)
            return
        }

        // 拉不到详情就别硬弹：伪造的 detail 会让后续按「普通签到」直接提交
        val detail: JSONObject? = runCatching { CxApi(session).signDetail(notice.aid) }.getOrNull()
        if (detail == null) {
            LogStore.add("[IM] 收到 ${notice.displayTitle}（aid=${notice.aid}），但活动详情拉不到，跳过", false)
            forgetAid(notice.aid)
            return
        }
        if (detail.optInt("status", 1) == 2) {
            LogStore.add("[IM] 活动已结束，跳过：${notice.displayTitle}（aid=${notice.aid}）", true)
            return
        }

        val courseId = notice.courseId.ifBlank { detail.optString("courseId") }
        val classId = notice.classId.ifBlank { detail.optString("clazzId") }
        val filter = Settings.courseFilter
        if (filter.isNotEmpty() && courseId.isNotBlank() && classId.isNotBlank() &&
            "$courseId:$classId" !in filter
        ) {
            LogStore.add("[IM] ${notice.displayTitle} 不在已选课堂范围内，已忽略", true)
            return
        }

        val otherId = detail.optInt("otherId", -1)
        val label = if (otherId >= 0) CxApi.label(detail) else notice.typeLabel
        val targets = signTargetAccounts()
        val detected = SignPlanner.Detected(
            aid = notice.aid,
            courseId = courseId,
            classId = classId,
            courseName = notice.courseName.ifBlank { "未知课程" },
            otherId = otherId,
            isSignOut = notice.isSignOut ||
                detail.optInt("activeType", CxApi.TYPE_ACTIVITY_SIGN) == CxApi.TYPE_ACTIVITY_SIGN_OUT,
            label = label,
            accountIds = targets.map { it.id },
            accountNames = targets.map { it.display },
            detail = detail
        )

        val event = PushEvent(notice, detected, src.id, src.display)
        latestPendingEvent = event
        LogStore.add(
            "[IM] 捕获推送：${detected.title}（aid=${detected.aid}，来自 ${src.display}，" +
                "将对 ${targets.size} 个已选账号执行）",
            true
        )
        _events.tryEmit(event)
        onPushAlert?.invoke(event)
    }

    /** 真正要签的账号 = 签到页勾选的那批（和「检测签到」按钮同一套语义） */
    private fun signTargetAccounts(): List<Account> {
        val all = AccountStore.accounts.value
        val ids = Settings.signAccountIds
        if (ids.isEmpty()) return all
        return all.filter { it.id in ids }.ifEmpty { all }
    }

    internal fun isFreshMessage(msgTime: Long, now: Long = System.currentTimeMillis()): Boolean {
        if (msgTime <= 0L) return true
        return now - msgTime <= MAX_MSG_AGE_MS
    }

    internal fun recordAidIfNew(aid: String, now: Long = System.currentTimeMillis()): Boolean =
        synchronized(dedupLock) {
            val iter = recentAids.entries.iterator()
            while (iter.hasNext()) {
                if (now - iter.next().value > DEDUP_TTL_MS * 3) iter.remove()
            }
            val prev = recentAids[aid]
            if (prev != null && now - prev < DEDUP_TTL_MS) return@synchronized false
            recentAids[aid] = now
            true
        }

    /** 处理失败时把去重标记撤掉，免得一次网络抖动吃掉 10 分钟内这个活动的机会 */
    internal fun forgetAid(aid: String) = synchronized(dedupLock) {
        recentAids.remove(aid)
    }

    internal fun resetDedupForTest() = synchronized(dedupLock) {
        recentAids.clear()
    }
}
