package com.autoscroll.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.accessibilityservice.AccessibilityServiceInfo
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/**
 * 系统无障碍状态监听器：**默认只读**，仅在可选条件下追加写回。
 *
 * 参考 WuDi-ZhanShen/AccessibilityManager 的「事件驱动、不轮询、不主动唤醒」思路。
 * 读 Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES 与注册 ContentObserver
 * 都是公开能力，不需要 WRITE_SECURE_SETTINGS。
 *
 * - 默认路径（未授权，或用户没开「无障碍自动守护」开关）：检测到自己的服务被
 *   系统从启用列表移除时，只记录诊断、发一条可点击的常驻通知、并在开关恢复时
 *   触发既有的 ensureScanRunning()；用户点通知进系统设置页手动重新开启。
 *   这一路径与引入可选守护之前逐字一致，不写回任何系统设置。
 * - 可选自动守护：WRITE_SECURE_SETTINGS 是 signature|privileged 权限，普通 APK
 *   **运行时申请不到**，必须由外部一次性授予（adb pm grant / Shizuku）。本项目
 *   不调用 requestPermissions、不会弹权限框。仅当 checkCallingOrSelfPermission
 *   返回 GRANTED 且 prefs.keepAliveAutoGuard 为 true 时，才把本服务扁平名**追加**
 *   到 ENABLED_ACCESSIBILITY_SERVICES（绝不替换、删除或改写已有条目），并做限流；
 *   任一条件不满足就完全降级回上面的默认只读路径。
 *
 * 由 ForegroundController（前台服务，START_STICKY）持有：进程存活期间持续监听，
 * 进程被系统重建后 onCreate 会做一次立即检查，等价于原项目 doDaemon() 的首帧检查。
 * 不新增服务、不新增进程、不轮询，也不触碰识别链路与三层自愈。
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

    /** 连续写回失败次数（进程内计数），达到上限后暂停写回，避免与系统设置反复互相触发。 */
    private var consecutiveAutoRestoreFailures = 0

    /** 是否已安排过写回后的延迟兜底检查，避免重复 postDelayed。 */
    private var alertFallbackPosted = false

    /** 延迟兜底只做一次 checkNow()，由 healthy 分支的服务实例守卫决定是否弹引导。 */
    private val alertFallbackRunnable = Runnable {
        alertFallbackPosted = false
        checkNow()
    }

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
            // alertDue 与原来的 showAlert 判据完全等价，未授权时行为逐字不变。
            val alertDue = changed || prefs.lastAccessibilityLostAtMillis == 0L
            if (alertDue) {
                prefs.lastAccessibilityLostAtMillis = System.currentTimeMillis()
            }
            // 可选自动守护：写诊断之后、showAlert 之前；不满足授权 + 开关条件时
            // 内部直接返回，不写系统设置、不改变原有通知与一键恢复行为。
            tryAutoRestore()
            if (alertDue) showAlert()
            return
        }
        // 可选自动守护的延迟兜底：OR 口径判 healthy（字符串已含服务名），但服务实例
        // 确实没重绑时，不能走 cancelAlert()，改为弹一键恢复引导并落一条诊断。
        // 未授权 / 未开开关 / 没有成功写回时此守卫完全不生效，原 healthy 路径逐字不变。
        if (prefs.keepAliveAutoGuard && canWriteSecureSettings() &&
            prefs.lastAutoRestoreResult == AUTO_RESTORE_RESULT_OK &&
            System.currentTimeMillis() - prefs.lastAutoRestoreAtMillis >= AUTO_RESTORE_ALERT_GRACE_MS &&
            !AutoScrollAccessibilityService.isServiceConnected()
        ) {
            prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_REBIND_FAILED
            showAlert()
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

    /**
     * WRITE_SECURE_SETTINGS 是 signature|privileged 权限，普通 APK 运行时申请不到，
     * 只能由外部一次性授予。这里只做只读探测：绝不调用 requestPermissions，
     * 因此普通安装既不会失败也不会弹权限框。
     */
    private fun canWriteSecureSettings(): Boolean =
        appContext.checkCallingOrSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 可选自动守护的唯一入口：仅在「已授权 + 用户开启 App 内开关」时追加写回。
     *
     * 只追加本服务的扁平名，绝不整体替换、绝不删除或改写任何已有条目；另在
     * ACCESSIBILITY_ENABLED 被系统归零（!= 1）时把这个 0/1 标量补写为 1，
     * 这是 AOSP 绑定服务的前提，不改变「不删改其它服务条目」的安全语义。
     * 列表已命中时仍检查总开关，只有两者都满足才短路返回。
     * 写回会再次触发 ContentObserver，故用 lastAutoRestoreAtMillis 做 3 秒
     * 最小间隔限流，连续失败达 3 次后暂停；任一条件不满足即返回 false
     * 并完全降级回只读通知链路。
     */
    private fun tryAutoRestore(): Boolean {
        if (!prefs.keepAliveAutoGuard) {
            prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_OFF
            return false
        }
        if (!canWriteSecureSettings()) {
            prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_NO_PERMISSION
            return false
        }
        if (consecutiveAutoRestoreFailures >= MAX_AUTO_RESTORE_FAILURES) {
            // 只更新结果文案，不刷时间基准、不计失败、不刷成功计数。
            prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_THROTTLED
            return false
        }
        val now = System.currentTimeMillis()
        val last = prefs.lastAutoRestoreAtMillis
        if (last > 0L && now - last < AUTO_RESTORE_MIN_INTERVAL_MS) {
            prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_THROTTLED
            return false
        }
        val resolver = appContext.contentResolver
        val flat = try {
            ComponentName(appContext, AutoScrollAccessibilityService::class.java).flattenToString()
        } catch (e: Throwable) {
            return false
        }
        val current = try {
            Settings.Secure.getString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
        } catch (e: Throwable) {
            consecutiveAutoRestoreFailures++
            prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_FAILED
            return false
        }
        // AOSP：写回服务列表后 AccessibilityManagerService 绑定服务的前提是
        // ACCESSIBILITY_ENABLED == 1；manageServicesLocked() 会在启用服务数为 0 时
        // 把它归零。读不到按 0 处理，交给下面的补写分支，异常会记入失败降级。
        val accessibilityEnabled = try {
            Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        } catch (e: Throwable) {
            0
        }
        // 沿用 isServiceListed() 的包名前缀 + 类名兼容口径判断列表是否已命中。
        // 短路必须同时要求总开关为 1：列表命中但总开关被归零时继续走补写分支，
        // 否则「字符串已含 flat、服务永远不回来、也没有通知引导」的死局无法打破。
        val listedNow = isServiceListed(appContext) || current.contains(flat)
        val needsEnable = accessibilityEnabled != 1
        if (listedNow && !needsEnable) return true
        // 明显损坏的原值（异常长 / 含换行控制符）一律不动系统设置。
        if (current.length > MAX_SECURE_VALUE_LENGTH ||
            current.contains('\n') || current.contains('\r')
        ) {
            consecutiveAutoRestoreFailures++
            prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_FAILED
            return false
        }
        val next = if (current.isEmpty()) flat else "$current:$flat"
        // 限流基准在真正尝试前落盘：写回触发的 ContentObserver 会立刻再进来一次。
        prefs.lastAutoRestoreAtMillis = now
        return try {
            var written = true
            // 只追加本服务扁平名，绝不替换 / 删除 / 改写任何已有条目。
            if (!listedNow) {
                written = Settings.Secure.putString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    next
                )
            }
            // ACCESSIBILITY_ENABLED 是 0/1 标量，只在被归零时补写 1，不影响服务列表语义。
            if (written && needsEnable) {
                written = Settings.Secure.putInt(
                    resolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    1
                )
            }
            if (written) {
                consecutiveAutoRestoreFailures = 0
                prefs.autoRestoreCount = prefs.autoRestoreCount + 1
                prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_OK
                scheduleAlertFallback()
                true
            } else {
                consecutiveAutoRestoreFailures++
                prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_FAILED
                false
            }
        } catch (e: Throwable) {
            consecutiveAutoRestoreFailures++
            prefs.lastAutoRestoreResult = AUTO_RESTORE_RESULT_FAILED
            false
        }
    }

    /**
     * 写回成功后显式安排一次延迟兜底检查。
     * 只靠 showAlert() 里的跳过窗口不会「10 秒后自动弹通知」：写回触发的
     * ContentObserver 会因 OR 口径判 healthy 而走 cancelAlert()。这里用已有 handler
     * 投一次 checkNow()，由 checkNow() 的服务实例守卫决定是否需要弹引导。
     */
    private fun scheduleAlertFallback() {
        if (alertFallbackPosted) return
        alertFallbackPosted = true
        handler.postDelayed(alertFallbackRunnable, AUTO_RESTORE_ALERT_GRACE_MS)
    }

    /** 检测到被移除时的可点击常驻通知：只引导，不替用户改系统设置。 */
    private fun showAlert() {
        // 成功写回后先给系统重新绑定留出窗口，不立即弹恢复通知；
        // 超时仍不 healthy 就照常弹，保证用户一定看得到手动引导。
        if (prefs.keepAliveAutoGuard && canWriteSecureSettings() &&
            prefs.lastAutoRestoreResult == AUTO_RESTORE_RESULT_OK &&
            System.currentTimeMillis() - prefs.lastAutoRestoreAtMillis < AUTO_RESTORE_ALERT_GRACE_MS
        ) return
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

        /** 可选自动守护的最小写回间隔：写回本身会再次触发 ContentObserver。 */
        private const val AUTO_RESTORE_MIN_INTERVAL_MS = 3000L
        /** 成功写回后不立即弹恢复通知的窗口；超时仍不 healthy 就照常弹。 */
        private const val AUTO_RESTORE_ALERT_GRACE_MS = 10_000L
        /** 连续写回失败上限，达到后暂停写回并降级回只读通知链路。 */
        private const val MAX_AUTO_RESTORE_FAILURES = 3
        /** ENABLED_ACCESSIBILITY_SERVICES 正常取值很短，超长视为异常，不追加。 */
        private const val MAX_SECURE_VALUE_LENGTH = 4096

        private const val AUTO_RESTORE_RESULT_OK = "成功"
        private const val AUTO_RESTORE_RESULT_NO_PERMISSION = "未授权"
        private const val AUTO_RESTORE_RESULT_OFF = "未开启开关"
        private const val AUTO_RESTORE_RESULT_FAILED = "写回失败"
        private const val AUTO_RESTORE_RESULT_THROTTLED = "限流跳过"
        /** 写回成功但延迟兜底检查时服务实例仍未重绑：只作诊断，不计写回失败。 */
        private const val AUTO_RESTORE_RESULT_REBIND_FAILED = "已写回但服务未重绑"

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
