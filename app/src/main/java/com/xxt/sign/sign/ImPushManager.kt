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
import com.xxt.sign.core.SignEvents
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
 * 环信 IM 长连接推送管理（实现学习通官方同款「秒弹」）。
 *
 * 原理：
 *  1. 用当前已登录账号的 Cookie 调 `userLogin4Uname.do`，取服务端下发的 `imAccount.password`（DES 密文）并解密；
 *  2. 初始化环信 SDK（AppKey=`cx-dev#cxstudy`），`setCustomOSPlatform(2)`（Linux 端）避免把本机官方学习通 App 挤下线；
 *  3. 监听群聊实时消息 `ext.attachment.att_chat_course`（`atype == 2` 签到 / `atype == 74` 签退）；
 *  4. 收到实时推送后立刻拉取 `signDetail(aid)` 确认仍在进行中并构造 [SignPlanner.Detected]，
 *     通过 [events] 秒弹到前台界面，同时通知前台服务发高优先级提醒通知。
 */
object ImPushManager {

    enum class State { STOPPED, CONNECTING, CONNECTED, DISCONNECTED, KICKED, ERROR }

    data class Status(
        val state: State = State.STOPPED,
        val accountId: String = "",
        val accountName: String = "",
        val detail: String = "未开启"
    )

    data class PushEvent(
        val notice: ImSignNotice,
        val detected: SignPlanner.Detected,
        val receivedAt: Long = System.currentTimeMillis()
    )

    /** Linux 平台编号，避免与手机端官方学习通 App 发生移动设备互踢 */
    private const val OS_PLATFORM_LINUX = 2
    private const val CUSTOM_DEVICE_NAME = "XXTSign-Linux"

    /** 忽略超过 5 分钟的历史离线消息，防止刚连上时把旧签到弹出来 */
    internal const val MAX_MSG_AGE_MS = 5 * 60_000L

    /** 同一个 aid 10 分钟内只弹一次 */
    internal const val DEDUP_TTL_MS = 10 * 60_000L

    private const val LOGIN_TIMEOUT_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectLock = Mutex()

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _events = MutableSharedFlow<PushEvent>(extraBufferCapacity = 16)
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
            LogStore.add("[IM秒弹] 环信长连接已建立（${acc.display}）", true)
        }

        override fun onDisconnected(errorCode: Int) {
            val acc = activeAccount ?: return
            if (_status.value.state == State.STOPPED || _status.value.state == State.KICKED) return
            val detail = when (errorCode) {
                EMError.USER_LOGIN_ANOTHER_DEVICE -> "账号在其它设备登录，已暂停"
                EMError.USER_REMOVED -> "环信账号状态异常"
                else -> "连接断开（$errorCode），等待自动重连…"
            }
            val nextState = if (errorCode == EMError.USER_LOGIN_ANOTHER_DEVICE) State.KICKED else State.DISCONNECTED
            _status.value = Status(nextState, acc.id, acc.display, detail)
            LogStore.add("[IM秒弹] $detail", false)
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
            LogStore.add("[IM秒弹] $detail", false)
        }
    }

    private val messageListener = EMMessageListener { messages ->
        messages.forEach { handleIncomingMessage(it) }
    }

    /** 取出尚未处理的最新秒弹事件（5 分钟内有效） */
    fun peekPending(aid: String? = null): PushEvent? {
        val ev = latestPendingEvent ?: return null
        if (System.currentTimeMillis() - ev.receivedAt > MAX_MSG_AGE_MS) {
            latestPendingEvent = null
            return null
        }
        if (!aid.isNullOrBlank() && ev.detected.aid != aid) return null
        return ev
    }

    fun consumePending(aid: String) {
        if (latestPendingEvent?.detected?.aid == aid) {
            latestPendingEvent = null
        }
    }

    /**
     * 启动环信长连接监听。
     * @param account 用作哨兵监听的账号（多账号场景下选第一个有效账号，收到推送后统一对全部已选账号生效）
     */
    suspend fun start(ctx: Context, account: Account): Result<Unit> = connectLock.withLock {
        val appCtx = ctx.applicationContext
        appContext = appCtx

        val current = _status.value
        if (current.state == State.CONNECTED && current.accountId == account.id) {
            return@withLock Result.success(Unit)
        }

        activeAccount = account
        _status.value = Status(
            state = State.CONNECTING,
            accountId = account.id,
            accountName = account.display,
            detail = "正在连接环信（${account.display}）…"
        )

        return@withLock runCatching {
            val (session, err) = SignEngine.sessionFor(account)
            if (session == null) {
                error("账号会话不可用：$err")
            }
            val creds = session.fetchImCredentials()
                ?: error("未能从 userLogin4Uname.do 获取 IM 凭据，请重新登录后重试")

            ensureSdkInitialized(appCtx)
            loginEasemob(creds.username, creds.password)
            activeImUser = creds.username
            _status.value = Status(
                state = State.CONNECTED,
                accountId = account.id,
                accountName = account.display,
                detail = "已连接（${account.display}）"
            )
            LogStore.add("[IM秒弹] 已连接环信推送，监听账号：${account.display}", true)
        }.onFailure { e ->
            val msg = e.message ?: e.javaClass.simpleName
            _status.value = Status(
                state = State.ERROR,
                accountId = account.id,
                accountName = account.display,
                detail = "连接失败：$msg"
            )
            LogStore.add("[IM秒弹] 启动失败：$msg", false)
        }
    }

    /** 停止监听并退出环信连接 */
    suspend fun stop() = connectLock.withLock {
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
        _status.value = Status(State.STOPPED, "", "", "未开启")
        LogStore.add("[IM秒弹] 已停止环信长连接监听", true)
    }

    /** 供 Service.onDestroy 调用：在独立作用域里安全登出，不受服务协程取消影响 */
    fun stopAsync() {
        scope.launch { stop() }
    }

    private fun ensureSdkInitialized(appCtx: Context) {
        if (sdkInitialized) {
            registerListeners()
            return
        }
        synchronized(this) {
            if (!sdkInitialized) {
                val options = EMOptions().apply {
                    appKey = ImSignParser.EASEMOB_APP_KEY
                    setCustomOSPlatform(OS_PLATFORM_LINUX)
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

    private suspend fun loginEasemob(username: String, password: String) = withTimeout(LOGIN_TIMEOUT_MS) {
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

    private fun handleIncomingMessage(message: EMMessage) {
        if (message.direct() != EMMessage.Direct.RECEIVE) return
        val now = System.currentTimeMillis()
        val msgTime = message.msgTime
        val attachment = runCatching { message.ext()?.get("attachment") }.getOrNull() ?: return
        val notice = ImSignParser.parseAttachment(attachment, if (msgTime > 0L) msgTime else now) ?: return

        if (!isFreshMessage(msgTime, now)) {
            LogStore.add("[IM秒弹] 忽略历史消息：${notice.displayTitle}（aid=${notice.aid}）", true)
            return
        }
        if (!recordAidIfNew(notice.aid, now)) return

        scope.launch { processNotice(notice) }
    }

    private suspend fun processNotice(notice: ImSignNotice) {
        val acc = activeAccount ?: AccountStore.accounts.value.firstOrNull { it.hasSession } ?: return
        val (session, err) = SignEngine.sessionFor(acc)
        if (session == null) {
            LogStore.add("[IM秒弹] 收到 ${notice.displayTitle}，但会话拉取失败：$err", false)
            return
        }
        val api = CxApi(session)
        val detail = runCatching { api.signDetail(notice.aid) }.getOrNull() ?: JSONObject().apply {
            put("id", notice.aid)
            put("activeType", notice.atype)
            if (notice.courseId.isNotBlank()) put("courseId", notice.courseId)
            if (notice.classId.isNotBlank()) put("clazzId", notice.classId)
        }

        // 已结束的活动不弹
        if (detail.optInt("status", 1) == 2) {
            LogStore.add("[IM秒弹] 活动已结束，跳过：${notice.displayTitle}（aid=${notice.aid}）", true)
            return
        }

        val courseId = notice.courseId.ifBlank { detail.optString("courseId") }
        val classId = notice.classId.ifBlank { detail.optString("clazzId") }
        val courseFilter = Settings.courseFilter
        if (courseFilter.isNotEmpty() && courseId.isNotBlank() && classId.isNotBlank() &&
            "$courseId:$classId" !in courseFilter
        ) {
            LogStore.add("[IM秒弹] ${notice.displayTitle} 不在已选课堂范围内，已跳过", true)
            return
        }

        val allAccounts = AccountStore.accounts.value
        val selectedIds = Settings.signAccountIds
        val targetAccounts = if (selectedIds.isEmpty()) allAccounts
        else allAccounts.filter { it.id in selectedIds }.ifEmpty { allAccounts }

        val otherId = detail.optInt("otherId", -1)
        val label = if (otherId >= 0) {
            CxApi.label(detail)
        } else {
            notice.title.ifBlank { notice.atypeName }.ifBlank { if (notice.isSignOut) "签退" else "签到" }
        }
        val detected = SignPlanner.Detected(
            aid = notice.aid,
            courseId = courseId,
            classId = classId,
            courseName = notice.courseName.ifBlank { "未知课程" },
            otherId = otherId,
            isSignOut = notice.isSignOut || detail.optInt("activeType", CxApi.TYPE_ACTIVITY_SIGN) == CxApi.TYPE_ACTIVITY_SIGN_OUT,
            label = label,
            accountIds = targetAccounts.map { it.id },
            accountNames = targetAccounts.map { it.display },
            detail = detail
        )

        val event = PushEvent(notice, detected, System.currentTimeMillis())
        latestPendingEvent = event
        appContext?.let { ctx ->
            SignEvents.publish(ctx, detected.title, "环信 IM 秒弹推送（aid=${detected.aid}）")
        }
        LogStore.add("[IM秒弹] 捕获实时活动：${detected.title}（aid=${detected.aid}，目标 ${targetAccounts.size} 个账号）", true)
        _events.tryEmit(event)
        onPushAlert?.invoke(event)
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

    internal fun resetDedupForTest() = synchronized(dedupLock) {
        recentAids.clear()
    }
}
