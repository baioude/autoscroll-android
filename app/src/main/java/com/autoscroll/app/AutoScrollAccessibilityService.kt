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
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.accessibilityservice.GestureDescription

/**
 * 无障碍服务核心。
 *
 * 负责：监听前台包名与窗口变化、识别锁屏、派发模拟上滑手势。
 * 具体的滑动时机由 [ScrollEngine] 决定。
 *
 * 文本采集刻意遍历所有应用窗口并排除本 App 自身窗口：本 App 有常驻悬浮按钮，
 * 它是最上层可交互窗口，若直接用 rootInActiveWindow，拿到的会是本 App 的窗口树
 * （诊断里出现「自动滑动助手 / 免费测试版」等字样），目标短剧 App 的
 * 「上滑继续观看短剧」反而读不到，识别链永远停在等待态、一次都不滑。
 */
class AutoScrollAccessibilityService : AccessibilityService() {

    private lateinit var prefs: Prefs
    private lateinit var licenseManager: LicenseManager
    private lateinit var engine: ScrollEngine
    private val handler = Handler(Looper.getMainLooper())
    private var screenReceiver: BroadcastReceiver? = null

    /** 一次事件采集到的窗口快照：已排除本 App 自身窗口。 */
    private data class WindowSnapshot(
        val texts: List<String>,
        val roots: List<AccessibilityNodeInfo>,
        val topAppPackage: String
    )

    override fun onCreate() {
        super.onCreate()
        markConnected(true)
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
        markConnected(true)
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
        val snapshot = collectWindowSnapshot()
        var observed = snapshot.topAppPackage
        // 窗口列表暂不可用时，退回窗口状态事件里的包名；桌面 / 系统界面事件一律忽略，
        // 否则会不断重置三态，导致「等待识别」且永不滑动。
        if (observed.isEmpty() &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            val pkg = event.packageName?.toString().orEmpty()
            if (isRealAppPackage(pkg)) observed = pkg
        }
        if (observed.isNotEmpty() && observed != prefs.foregroundPackage) {
            prefs.foregroundPackage = observed
            engine.onForegroundChanged(observed)
        }
        engine.onAccessibilityEvent(event, snapshot.texts, snapshot.roots, observed)
    }

    /**
     * 桌面 / 系统界面 / 输入法的窗口状态事件不代表用户正在看的视频 App。
     * 用它们更新前台会反复清空识别状态与计时基准。
     */
    private fun isRealAppPackage(pkg: String): Boolean {
        if (pkg.isEmpty() || pkg == packageName) return false
        if (pkg == "android" || pkg.startsWith("com.android.systemui")) return false
        if (pkg.startsWith("com.android.inputmethod") || pkg.contains("inputmethod")) return false
        // vivo / 各家桌面常见包名（com.bbk.launcher2、com.android.launcher3 等）
        if (pkg.contains("launcher")) return false
        return true
    }

    /**
     * 遍历所有应用窗口收集文本，而不是只读 rootInActiveWindow。
     * 排除本 App 自身窗口（悬浮按钮 / 设置界面），避免自干扰。
     */
    private fun collectWindowSnapshot(): WindowSnapshot {
        val texts = ArrayList<String>()
        val roots = ArrayList<AccessibilityNodeInfo>()
        var topApp = ""
        try {
            val list = windows
            if (list != null) {
                for (w in list) {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val root = w.root ?: continue
                    val pkg = root.packageName?.toString().orEmpty()
                    if (pkg.isEmpty() || pkg == packageName) continue
                    if (topApp.isEmpty()) topApp = pkg
                    roots.add(root)
                    engine.collectTextsInto(root, texts)
                }
            }
        } catch (e: Exception) {
            // 部分 ROM 在窗口切换瞬间取窗口会抛异常，忽略后走兜底。
        }
        if (texts.isEmpty()) {
            try {
                val fallback = rootInActiveWindow
                if (fallback != null) {
                    val pkg = fallback.packageName?.toString().orEmpty()
                    if (pkg.isNotEmpty() && pkg != packageName) {
                        if (topApp.isEmpty()) topApp = pkg
                        roots.add(fallback)
                        engine.collectTextsInto(fallback, texts)
                    }
                }
            } catch (e: Exception) {
                // 兜底也失败时保持空快照，引擎会落到 PLAYING，不会误滑。
            }
        }
        return WindowSnapshot(texts, roots, topApp)
    }

    override fun onInterrupt() {
        engine.stop()
    }

    override fun onDestroy() {
        engine.stop()
        markConnected(false)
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

        /** 服务是否真正连接。比读 Settings.Secure 可靠，部分 ROM 不写或改写该值。 */
        @Volatile
        private var connected = false

        fun isServiceConnected(): Boolean = connected

        internal fun markConnected(value: Boolean) {
            connected = value
        }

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
