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
import com.xxt.sign.core.Account
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 环信 IM 长连接前台保活服务：
 *  - 让系统不要在切后台/锁屏后杀掉长连接；
 *  - 收到老师发起的实时签到推送时，后台弹出高优先级提醒通知，点击直接进签到页秒签。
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
        val initial = buildOngoing("环信 IM 秒弹连接中…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFY_ONGOING, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFY_ONGOING, initial)
        }

        ImPushManager.onPushAlert = { event ->
            if (!MainActivity.isForeground) {
                notifySignPush(event)
            }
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
            val sentinel = pickSentinelAccount()
            if (sentinel == null) {
                LogStore.add("[IM秒弹] 没有可用的已登录账号，停止监听", false)
                Settings.imPushEnabled = false
                ImPushManager.stop()
                stopSelf()
                return@launch
            }
            ImPushManager.start(this@SignPushService, sentinel)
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

    private fun pickSentinelAccount(): Account? {
        val all = AccountStore.accounts.value
        if (all.isEmpty()) return null
        val ids = Settings.signAccountIds
        val pool = if (ids.isEmpty()) all else all.filter { it.id in ids }.ifEmpty { all }
        return pool.firstOrNull { it.hasSession } ?: pool.firstOrNull()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ONGOING, "签到秒弹保活", NotificationManager.IMPORTANCE_LOW).apply {
                description = "保持环信 IM 长连接以实时接收课堂签到推送"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, "新签到秒弹提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "老师发起签到时立即弹出高优先级提醒"
                enableVibration(true)
            }
        )
    }

    private fun openAppIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            this, 2001, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stopIntent(): PendingIntent {
        val i = Intent(this, SignPushService::class.java).setAction(ACTION_STOP)
        return PendingIntent.getService(
            this, 2002, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildOngoing(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_tab_sign)
            .setContentTitle("学习通签到秒弹")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "停止", stopIntent())
            .build()

    private fun updateOngoing(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFY_ONGOING, buildOngoing(text)) }
    }

    private fun notifySignPush(event: ImPushManager.PushEvent) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val d = event.detected
        val title = if (d.isSignOut) "新签退秒弹 · ${d.title}" else "新签到秒弹 · ${d.title}"
        val body = "点击立即为 ${d.accountCount} 个已选账号处理"
        val pi = PendingIntent.getActivity(
            this,
            d.aid.hashCode(),
            MainActivity.pushIntent(this, d.aid),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_tab_sign)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(NOTIFY_ALERT_BASE + (d.aid.hashCode() and 0x0FFF), n) }
    }

    companion object {
        const val ACTION_STOP = "com.xxt.sign.SIGN_PUSH_STOP"
        private const val CHANNEL_ONGOING = "xxt_im_push_ongoing"
        private const val CHANNEL_ALERT = "xxt_im_push_alert"
        private const val NOTIFY_ONGOING = 1004
        private const val NOTIFY_ALERT_BASE = 2000

        @Volatile
        var running: Boolean = false
            private set

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, SignPushService::class.java))
        }

        fun stop(ctx: Context) {
            Settings.imPushEnabled = false
            running = false
            ctx.stopService(Intent(ctx, SignPushService::class.java))
            ImPushManager.stopAsync()
        }
    }
}
