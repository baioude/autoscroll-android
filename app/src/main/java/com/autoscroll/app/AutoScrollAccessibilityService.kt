package com.autoscroll.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.accessibilityservice.GestureDescription

/**
 * 无障碍服务核心。
 *
 * 负责：监听前台包名与窗口变化、识别锁屏、派发模拟上滑手势。
 * 具体的滑动时机由 [ScrollEngine] 决定。
 */
class AutoScrollAccessibilityService : AccessibilityService() {

    private lateinit var prefs: Prefs
    private lateinit var licenseManager: LicenseManager
    private lateinit var engine: ScrollEngine
    private val handler = Handler(Looper.getMainLooper())
    private var screenReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        licenseManager = LicenseManager(prefs)
        engine = ScrollEngine(prefs, ::performSwipe, { licenseManager.isLicensed })
        activeEngine = engine
        stopCallback = { engine.stop() }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> engine.onScreenStateChanged(false)
                    Intent.ACTION_SCREEN_ON -> engine.onScreenStateChanged(true)
                }
            }
        }
        registerReceiver(screenReceiver, filter)

        ForegroundController.ensureStarted(this)
        testSwipeAction = { dispatchSwipeGesture() }
        engine.start()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 动态补充配置，确保根节点可读取且监听窗口状态与内容变化。
        val info: AccessibilityServiceInfo = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.flags = info.flags or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        serviceInfo = info
        // 无障碍服务被系统中断后恢复时只回调 onServiceConnected，需重新启动轮询。
        // 显式复核授权，配合 ScrollEngine.start() 内部门禁，两处都不能绕过。
        if (licenseManager.isLicensed) {
            engine.start()
        } else {
            engine.stop()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val packageName = event.packageName?.toString().orEmpty()
            if (packageName.isNotEmpty()) {
                prefs.foregroundPackage = packageName
                engine.onForegroundChanged(packageName)
            }
        }
        engine.onAccessibilityEvent(event, rootInActiveWindow)
    }

    override fun onInterrupt() {
        engine.stop()
    }

    override fun onDestroy() {
        engine.stop()
        screenReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: IllegalArgumentException) {
                // 服务已被系统解绑时忽略
            }
        }
        screenReceiver = null
        activeEngine = null
        stopCallback = null
        testSwipeAction = null
        super.onDestroy()
    }

    /**
     * 构造一条从屏幕 75% 高度滑到 25% 高度的轨迹，持续 300 毫秒。
     * 坐标每次从 DisplayMetrics 实时获取，兼容横竖屏切换和不同分辨率。
     */
    private fun performSwipe(): Boolean {
        // 派发手势前最后一道门禁，防止引擎状态与授权状态出现短暂不一致。
        if (!licenseManager.isLicensed || !prefs.masterEnabled || prefs.paused) return false
        return dispatchSwipeGesture()
    }

    /** 只负责构造并派发上滑手势，不含业务门禁，供引擎与「立即滑动一次」自检共用。 */
    private fun dispatchSwipeGesture(): Boolean {
        // 手势派发能力由 res/xml/accessibility_service_config.xml 的
        // android:canPerformGestures="true" 声明；dispatchGesture 会返回是否派发成功。
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()
        val path = Path().apply {
            moveTo(width / 2f, height * 0.75f)
            lineTo(width / 2f, height * 0.25f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, GESTURE_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                super.onCompleted(gestureDescription)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                super.onCancelled(gestureDescription)
            }
        }, handler)
    }

    companion object {
        private const val GESTURE_DURATION_MS = 300L

        /** 当前存活的滑动引擎，供界面在授权状态变化时立即停机或恢复。 */
        @Volatile
        private var activeEngine: ScrollEngine? = null

        /**
         * 授权失效时由 MainActivity 主动调用的停止回调。
         * 服务未启动时为空，赋值与清空均与引擎生命周期一致。
         */
        @Volatile
        var stopCallback: (() -> Unit)? = null

        /** 免费测试版「立即滑动一次」自检入口；服务未真正连接时为 null。 */
        @Volatile
        var testSwipeAction: (() -> Boolean)? = null

        fun requestTestSwipe(): Boolean = testSwipeAction?.invoke() ?: false

        /** 授权状态变化时由 MainActivity 调用；服务未启动时静默忽略。 */
        fun onLicenseChanged(licensed: Boolean) {
            activeEngine?.onLicenseChanged(licensed)
        }
    }
}
