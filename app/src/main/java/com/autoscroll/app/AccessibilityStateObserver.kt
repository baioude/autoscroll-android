package com.autoscroll.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.accessibilityservice.AccessibilityServiceInfo
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/**
 * 只读的系统无障碍状态监听器。
 *
 * 参考 WuDi-ZhanShen/AccessibilityManager 的「事件驱动、不轮询、不主动唤醒」思路，
 * 但只移植不需要特殊权限的那一半：
 *
 * - 读 Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES 与注册 ContentObserver
 *   都是公开能力，**不需要 WRITE_SECURE_SETTINGS**（该权限为 signature|privileged，
 *   普通 APK 运行时申请不到，需 adb pm grant / Shizuku / root，故本项目不引入）。
 * - 因此这里**不会也不尝试把服务名写回系统设置**；检测到自己的无障碍服务被
 *   系统从启用列表移除时，只做三件事：记录诊断、发一条可点击的常驻通知、
 *   触发既有的 ensureScanRunning()（服务若已被解绑则静默忽略）。
 * - 用户点通知进入系统无障碍设置页手动重新开启，开关回来时 ContentObserver
 *   再次触发，自动撤销通知并尝试恢复识别循环。
 *
 * 由 ForegroundController（前台服务，START_STICKY）持有：进程存活期间持续监听，
 * 进程被系统重建后 onCreate 会做一次立即检查，等价于原项目 doDaemon() 的首帧检查。
 * 不新增服务、不新增进程、不轮询、不申请任何权限，也不触碰识别链路与三层自愈。
 */
class AccessibilityStateObserver(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = Prefs(appContext)
    private val handler = Handler(Looper.getMainLooper())
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private val contentObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            checkNow()
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            // 亮屏 / 解锁是 ROM 重新评估后台与无障碍状态的高频时机，作为
            // ContentObserver 之外的补充检查；与 AccessibilityManager 的 SCREEN_ON
            // 动态广播思路一致，不需要任何权限。
            checkNow()
        }
    }

    @Volatile
    private var registered = false

    /** 上一次检查结论，用于去重，避免设置项抖动时反复弹通知。 */
    @Volatile
    private var lastListed: Boolean? = null

    fun start() {
        if (registered) {
            checkNow()
            return
        }
        registered = true
        try {
            appContext.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                contentObserver
            )
        } catch (e: Throwable) {
            // 个别 ROM 不允许监听该 URI，退化为亮屏 / 解锁时的补充检查。
        }
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            appContext.registerReceiver(screenReceiver, filter)
        } catch (e: Throwable) {
        }
        checkNow()
    }

    fun stop() {
        if (!registered) return
        registered = false
        try {
            appContext.contentResolver.unregisterContentObserver(contentObserver)
        } catch (e: Throwable) {
        }
        try {
            appContext.unregisterReceiver(screenReceiver)
        } catch (e: Throwable) {
        }
        lastListed = null
    }

    /** 立即做一次只读检查；开机广播与前台服务启动都会调用。 */
    fun checkNow() {
        // isEffectivelyEnabled() 是界面与监听共用的保守 OR 口径（避免 ROM 不写设置项时误报）。
        // 监听侧再叠加一次活性校验，专门识别「服务标记说还连着、识别循环其实已停摆」的时序。
        val healthy = isEffectivelyEnabled(appContext) && !isStaleConnected()
        val changed = healthy != lastListed
        lastListed = healthy
        // 每次检查都落诊断（原来在结论未变的早退分支里不写，取证看不到监听是否还活着）。
        prefs.lastAccessibilityListed = healthy
        prefs.lastAccessibilityCheckAtMillis = System.currentTimeMillis()
        if (!healthy) {
            if (changed || prefs.lastAccessibilityLostAtMillis == 0L) {
                prefs.lastAccessibilityLostAtMillis = System.currentTimeMillis()
                showAlert()
            }
            return
        }
        cancelAlert()
        // 开关恢复后立刻汇聚到既有的授权 / 息屏门禁入口，不绕过任何门禁。
        // 只在结论跳变时调用，避免与 onInterrupt 的 1.5s 延迟重启互相取消。
        if (changed) AutoScrollAccessibilityService.ensureScanRunning()
    }

    /**
     * 「服务标记说还连着，但识别循环其实已停摆」的只读活性校验。
     *
     * 根因：AutoScrollAccessibilityService.connected 只在 onDestroy() 里置 false，
     * vivo 等 ROM 中断可能只回调 onInterrupt()（不清标记、也不销毁实例），于是
     * isEffectivelyEnabled() 的 OR 判据被残留的 true 短路，checkNow() 认为一切正常：
     * 不发恢复通知、不记诊断、不汇聚到 ensureScanRunning()，用户既看不到引导，
     * 识别也一直停着。这里只做只读观测：亮屏 + 有过识别记录 + 距上次识别明显超过
     * 巡检周期才认定标记陈旧；息屏或尚无识别记录一律不判陈旧，避免误报。
     * 不写回任何系统设置、不启动组件、不声称能静默恢复。
     */
    private fun isStaleConnected(): Boolean {
        if (!AutoScrollAccessibilityService.isServiceConnected()) return false
        if (!isScreenInteractive()) return false
        // 与既有识别循环门禁对齐（AutoScrollAccessibilityService 的
        // `!screenOn || !prefs.masterEnabled || prefs.paused` 与授权门禁）：
        // 总开关关闭、用户主动暂停、或授权无效时，识别循环本来就是按门禁停的，
        // 不是「服务被杀」，不能据此误发「无障碍服务已被系统关闭」并污染取证。
        if (!prefs.masterEnabled || prefs.paused) return false
        if (!ServerConfig.FREE_TEST_BUILD && !LicenseManager(prefs).isLicensed) return false
        val last = prefs.lastVisualAtMillis
        if (last <= 0L) return false
        return System.currentTimeMillis() - last > STALE_SCAN_GAP_MS
    }

    /** 息屏时识别循环本就被既有门禁停掉，不能据此判定服务异常。 */
    private fun isScreenInteractive(): Boolean {
        val manager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return manager?.isInteractive ?: true
    }

    /** 检测到被移除时的可点击常驻通知：只引导，不替用户改系统设置。 */
    private fun showAlert() {
        val manager = notificationManager ?: return
        createChannelIfNeeded(manager)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(
            appContext,
            REQ_OPEN_ACCESSIBILITY,
            // 通知由前台服务的 applicationContext 发出，不是 Activity 上下文；
            // 缺 NEW_TASK 在部分 ROM 上点击会抛「startActivity from outside of an Activity
            // context」，让「一键重新开启」链路不可达。补 flag 只影响跳转，不改任何设置。
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            flags
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(appContext, CHANNEL_ID)
        } else {
            Notification.Builder(appContext)
        }
        val notification = builder
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle("无障碍服务已被系统关闭")
            .setContentText("自动滑动已停，点此重新开启无障碍服务")
            .setContentIntent(open)
            .setOngoing(true)
            .setAutoCancel(false)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: Throwable) {
        }
    }

    private fun cancelAlert() {
        try {
            notificationManager?.cancel(NOTIFICATION_ID)
        } catch (e: Throwable) {
        }
    }

    private fun createChannelIfNeeded(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "无障碍状态提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "无障碍服务被系统关闭时提醒重新开启"
            setShowBadge(false)
        }
        try {
            manager.createNotificationChannel(channel)
        } catch (e: Throwable) {
        }
    }

    companion object {
        private const val CHANNEL_ID = "autoscroll_accessibility_state"
        private const val NOTIFICATION_ID = 1002
        private const val REQ_OPEN_ACCESSIBILITY = 4
        private const val SERVICE_CLASS_SUFFIX = "AutoScrollAccessibilityService"

        /**
         * 判定「服务标记陈旧」的只读间隔：远大于识别循环 1800ms 的巡检周期与
         * 3×1800ms 的停摆阈值，只在明显停摆时才触发引导，不参与任何恢复计时，
         * 也不代表对外宣称的固定恢复时间。
         */
        private const val STALE_SCAN_GAP_MS = 30_000L

        /**
         * 界面与监听共用的唯一口径。项目历史教训：部分 ROM 不写或改写
         * Settings.Secure 的字符串，服务是否连接应以服务自身生命周期标记为准；
         * 因此先信 isServiceConnected()，再拿只读设置项作补充，避免误报「被关闭」。
         */
        fun isEffectivelyEnabled(context: Context): Boolean =
            AutoScrollAccessibilityService.isServiceConnected() || isServiceListed(context)

        /**
         * 只读判断本 App 的无障碍服务是否仍在系统启用列表里。
         * Settings.Secure 里的条目可能是 `pkg/cls`、`pkg/.Cls` 或完整扁平名，
         * 故按「以本包名为前缀且类名匹配」兼容，不做字符串精确等号。
         */
        fun isServiceListed(context: Context): Boolean {
            val pkg = context.packageName
            return try {
                val value = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                value.split(':').any { it.startsWith(pkg) && it.contains(SERVICE_CLASS_SUFFIX) }
            } catch (e: Throwable) {
                isEnabledByManager(context)
            }
        }

        /** Settings.Secure 读不到时的兜底：系统 AccessibilityManager 同样是公开 API。 */
        private fun isEnabledByManager(context: Context): Boolean {
            val pkg = context.packageName
            return try {
                val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                    as? AccessibilityManager ?: return false
                manager.getEnabledAccessibilityServiceList(
                    AccessibilityServiceInfo.FEEDBACK_ALL_MASK
                ).any { info ->
                    val id = info.id ?: return@any false
                    id.startsWith(pkg) && id.contains(SERVICE_CLASS_SUFFIX)
                }
            } catch (e: Throwable) {
                false
            }
        }
    }
}
