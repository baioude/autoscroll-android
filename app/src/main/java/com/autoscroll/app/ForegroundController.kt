package com.autoscroll.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * 前台服务与常驻通知。
 * 通知上提供"暂停/继续"和"停止"两个动作，点击通知正文回到主界面。
 */
class ForegroundController : Service() {

    private lateinit var prefs: Prefs
    /** 只读无障碍状态监听：进程存活期间持续监听，被重建时 onCreate 会做首帧检查。 */
    private var accessibilityStateObserver: AccessibilityStateObserver? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        val observer = AccessibilityStateObserver(this)
        accessibilityStateObserver = observer
        observer.start()
    }

    override fun onDestroy() {
        accessibilityStateObserver?.stop()
        accessibilityStateObserver = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                prefs.paused = !prefs.paused
            }
        }

        createChannelIfNeeded()
        startForeground(NOTIFICATION_ID, buildNotification())
        return START_STICKY
    }

    /** 创建 Android 8.0 及以上必需的通知渠道。 */
    private fun createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "自动滑动常驻通知",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "显示自动滑动运行状态并提供快捷开关"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    /** 根据当前暂停状态构造通知内容。 */
    private fun buildNotification(): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        val toggleIntent = Intent(this, ForegroundController::class.java).setAction(ACTION_TOGGLE_PAUSE)
        val togglePending = PendingIntent.getService(this, REQ_TOGGLE, toggleIntent, flags)

        val stopIntent = Intent(this, ForegroundController::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, REQ_STOP, stopIntent, flags)

        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(this, REQ_OPEN, openIntent, flags)

        val title = if (prefs.paused) "自动滑动已暂停" else "自动滑动正在运行"
        val actionText = if (prefs.paused) "继续" else "暂停"

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }

        return builder
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(title)
            .setContentText("点击打开设置")
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(R.drawable.ic_stat_notify, actionText, togglePending)
            .addAction(R.drawable.ic_stat_notify, "停止", stopPending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "autoscroll_foreground"
        private const val NOTIFICATION_ID = 1001
        private const val REQ_TOGGLE = 1
        private const val REQ_STOP = 2
        private const val REQ_OPEN = 3

        const val ACTION_START = "com.autoscroll.action.START"
        const val ACTION_STOP = "com.autoscroll.action.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.autoscroll.action.TOGGLE_PAUSE"

        /** 启动或刷新常驻服务。 */
        fun ensureStarted(context: Context) {
            val intent = Intent(context, ForegroundController::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** 停止常驻服务并移除通知。 */
        fun stop(context: Context) {
            val intent = Intent(context, ForegroundController::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
