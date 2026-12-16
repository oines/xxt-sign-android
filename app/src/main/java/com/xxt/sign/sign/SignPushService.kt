package com.xxt.sign.sign

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.xxt.sign.MainActivity
import com.xxt.sign.R
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 环信 IM 长连接的前台保活服务。
 *
 * 只有在签到页打开「接收通知」时才会起来；作用有两个：
 *  - 让系统不要在切后台 / 锁屏后把长连接杀掉；
 *  - App 不在前台时，来签到就发一条高优先级通知，点一下直接进签到页看卡片。
 */
class SignPushService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var statusJob: Job? = null
    private var connectJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Settings.imPushEnabled = false
            ImPushManager.onPushAlert = null
            ImPushManager.stopAsync()
            running = false
            stopSelf()
            return START_NOT_STICKY
        }

        running = true
        val initial = buildOngoing("正在连接环信推送…")
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFY_ONGOING,
                    initial,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFY_ONGOING, initial)
            }
        }.onFailure {
            // 前台服务起不来（后台限制 / 权限被改）时不要留着空转，直接退出
            LogStore.add("[IM] 前台服务启动失败：${it.message ?: it.javaClass.simpleName}", false)
            running = false
            stopSelf()
            return START_NOT_STICKY
        }

        ImPushManager.onPushAlert = { event ->
            if (!MainActivity.signPageVisible) notifySignPush(event)
        }

        if (statusJob == null) {
            statusJob = scope.launch {
                ImPushManager.status.collect { st ->
                    updateOngoing("IM 秒弹 · ${st.detail}")
                }
            }
        }

        connectJob?.cancel()
        connectJob = scope.launch {
            val err = ImPushManager.start(this@SignPushService)
            if (err != null) {
                LogStore.add("[IM] 连接失败：$err", false)
                updateOngoing("连接失败：$err")
                // 没有可监听的账号时把开关关掉，别让用户以为它在工作
                if (ImPushManager.studyAccount() == null) {
                    Settings.imPushEnabled = false
                    ImPushManager.onPushAlert = null
                    running = false
                    stopSelf()
                }
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        ImPushManager.onPushAlert = null
        connectJob?.cancel()
        statusJob?.cancel()
        scope.cancel()
        ImPushManager.stopAsync()
        super.onDestroy()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ONGOING, "签到推送保活", NotificationManager.IMPORTANCE_LOW).apply {
                description = "保持环信 IM 长连接，实时接收课堂签到推送"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, "收到新签到", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "老师发起签到时立即提醒"
                enableVibration(true)
            }
        )
    }

    private fun openAppIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stopIntent(): PendingIntent {
        val i = Intent(this, SignPushService::class.java).setAction(ACTION_STOP)
        return PendingIntent.getService(
            this,
            REQ_STOP,
            i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildOngoing(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_sign)
            .setContentTitle("学习通签到推送")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "停止接收", stopIntent())
            .build()

    private fun updateOngoing(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFY_ONGOING, buildOngoing(text)) }
    }

    private fun notifySignPush(event: ImPushManager.PushEvent) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val d = event.detected
        val kind = if (d.isSignOut) "新签退" else "新签到"
        val title = "$kind · ${d.courseName}"
        val body = "${d.label} · 来自 ${event.sourceAccountName} · 点开签到页处理"
        val pi = PendingIntent.getActivity(
            this,
            d.aid.hashCode(),
            MainActivity.pushIntent(this, d.aid),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_sign)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setTimeoutAfter((event.receivedAt + ImPushManager.MAX_MSG_AGE_MS - System.currentTimeMillis()).coerceAtLeast(1L))
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(d.aid, NOTIFY_ALERT_BASE, n) }
    }

    companion object {
        const val ACTION_STOP = "com.xxt.sign.SIGN_PUSH_STOP"
        private const val CHANNEL_ONGOING = "xxt_im_push_ongoing"
        private const val CHANNEL_ALERT = "xxt_im_push_alert"
        private const val NOTIFY_ONGOING = 1004
        private const val NOTIFY_ALERT_BASE = 2000
        fun cancelAlert(ctx: Context, aid: String) {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(aid, NOTIFY_ALERT_BASE)
        }
        private const val REQ_OPEN_APP = 2001
        private const val REQ_STOP = 2002

        @Volatile
        var running: Boolean = false
            private set

        /** 启动服务；Android 12+ 的后台限制可能抛异常，这里吞掉并记日志（由界面兜底） */
        fun start(ctx: Context) {
            runCatching {
                ContextCompat.startForegroundService(ctx, Intent(ctx, SignPushService::class.java))
            }.onFailure {
                LogStore.add("[IM] 启动前台服务失败：${it.message ?: it.javaClass.simpleName}", false)
            }
        }

        fun stop(ctx: Context) {
            Settings.imPushEnabled = false
            running = false
            runCatching { ctx.stopService(Intent(ctx, SignPushService::class.java)) }
            ImPushManager.stopAsync()
        }
    }
}
