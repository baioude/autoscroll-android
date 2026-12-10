package com.autoscroll.app

import android.content.res.Resources
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo

/** 手势派发能力，由无障碍服务实现；引擎本身不直接依赖 AccessibilityService。 */
interface GestureSink {
    /** 全屏中央上滑，供短剧 / 抖音使用。 */
    fun swipeUpCenter(): Boolean

    /** 点击指定坐标。 */
    fun tap(x: Float, y: Float): Boolean

    /** 以指定坐标为中心向上或向下滑动。 */
    fun swipeAt(x: Float, y: Float, up: Boolean): Boolean
}

/**
 * 四个固定 App 的专属判定引擎。
 *
 * - 短剧 / 漫剧：只认「视频下方」文本里出现的上滑提示，边沿触发一次。
 * - 抖音：只认视频进度条到底（RangeInfo ≥ 97%），读不到就不滑；用户明确要求不做文案 / 定时兜底。
 * - 汽水音乐：由动作循环驱动，按标记点循环执行「延时 → 点击 / 上滑 / 下滑」。
 */
class ProfileEngine(
    private val prefs: Prefs,
    private val sink: GestureSink
) {
    private val handler = Handler(Looper.getMainLooper())
    private var lastSwipeAt = 0L
    private var readyLatched = false
    private var progressLatched = false
    private var lastObservedPackage = ""
    private var loopRunning = false
    private var actionIndex = 0

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!loopRunning) return
            // 开关 / 总开关一旦关掉立即停循环，避免后台继续点。
            if (!prefs.isProfileEnabled(AppProfiles.KEY_QISHUI) || !prefs.masterEnabled) {
                stopActionLoop()
                return
            }
            val actions = ActionModels.decodeActions(prefs.timedActionsJson)
            if (actions.isEmpty()) {
                stopActionLoop()
                return
            }
            val safeIndex = ((actionIndex % actions.size) + actions.size) % actions.size
            val current = actions[safeIndex]
            // 只在汽水音乐位于前台时执行，避免在桌面 / 其它 App 上误触点位。
            if (prefs.foregroundPackage == prefs.getProfilePackage(AppProfiles.KEY_QISHUI)) {
                execute(current)
            }
            actionIndex = safeIndex + 1
            val nextIndex = ((actionIndex % actions.size) + actions.size) % actions.size
            val nextDelay = actions[nextIndex].delaySeconds.coerceIn(1, 3600) * 1000L
            handler.postDelayed(this, nextDelay)
        }
    }

    /** 每次窗口快照到来时调用；包名决定走哪套专属逻辑。 */
    fun onWindowSnapshot(
        packageName: String,
        lowerTexts: List<String>,
        roots: List<AccessibilityNodeInfo>
    ) {
        // 切换 App 时复位边沿闩锁，否则短剧锁存后切到漫剧会漏滑。
        if (packageName != lastObservedPackage) {
            readyLatched = false
            progressLatched = false
            lastObservedPackage = packageName
        }
        val profile = AppProfiles.match(packageName) { prefs.getProfilePackage(it) }
        if (profile == null || !prefs.isProfileEnabled(profile.key)) {
            readyLatched = false
            progressLatched = false
            return
        }
        prefs.lastActiveProfile = profile.name
        if (profile.mode != AppProfiles.MODE_DRAMA_READY) readyLatched = false
        if (profile.mode != AppProfiles.MODE_DOUYIN_PROGRESS) progressLatched = false
        when (profile.mode) {
            AppProfiles.MODE_DRAMA_READY -> handleDramaReady(lowerTexts)
            AppProfiles.MODE_DOUYIN_PROGRESS -> handleProgress(roots)
            AppProfiles.MODE_TIMED_ACTIONS -> Unit // 动作循环不依赖窗口事件
        }
    }

    private fun handleDramaReady(lowerTexts: List<String>) {
        val hit = lowerTexts.any { text ->
            AppProfiles.DRAMA_READY_PHRASES.any { text.contains(it) }
        }
        if (!hit) {
            readyLatched = false
            return
        }
        if (readyLatched || !canSwipe()) return
        // 无论成败都节流，但手势派发失败时不置闩锁，允许下一次重试补滑。
        lastSwipeAt = System.currentTimeMillis()
        if (sink.swipeUpCenter()) {
            readyLatched = true
            prefs.lastScrollReason = "短剧/漫剧：检测到「上滑继续观看短剧」"
        } else {
            prefs.lastScrollReason = "短剧/漫剧：手势派发失败，等待重试"
        }
    }

    private fun handleProgress(roots: List<AccessibilityNodeInfo>) {
        val atEnd = roots.any { progressAtEnd(it, 0, IntArray(1)) }
        if (!atEnd) {
            progressLatched = false
            return
        }
        if (progressLatched || !canSwipe()) return
        lastSwipeAt = System.currentTimeMillis()
        if (sink.swipeUpCenter()) {
            progressLatched = true
            prefs.lastScrollReason = "抖音：视频进度条到底"
        } else {
            prefs.lastScrollReason = "抖音：手势派发失败，等待重试"
        }
    }

    private fun canSwipe(): Boolean =
        System.currentTimeMillis() - lastSwipeAt >= COOLDOWN_MS

    /**
     * 遍历节点树找走到末尾的「视频进度条」。
     * 必须同时满足：可见、横向细长且横跨屏幕大部分宽度、类名是进度类控件，
     * 否则音量 / 亮度 / 评分等被拉满的 RangeInfo 会误触发导致正片被划走。
     */
    private fun progressAtEnd(node: AccessibilityNodeInfo?, depth: Int, visited: IntArray): Boolean {
        if (node == null || depth > 12 || visited[0] >= 300) return false
        visited[0]++
        val range = node.rangeInfo
        if (range != null && range.max > 0f &&
            range.current >= range.max * 0.97f && isVideoProgressBar(node)
        ) return true
        for (i in 0 until node.childCount) {
            if (progressAtEnd(node.getChild(i), depth + 1, visited)) return true
        }
        return false
    }

    private fun isVideoProgressBar(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser) return false
        val b = Rect()
        node.getBoundsInScreen(b)
        if (b.isEmpty) return false
        val dm = Resources.getSystem().displayMetrics
        if (b.width() < dm.widthPixels * 0.45f) return false
        if (b.height() > dm.heightPixels * 0.06f) return false
        val cls = node.className?.toString().orEmpty()
        if (cls.isNotEmpty()) {
            val ok = cls.contains("SeekBar", ignoreCase = true) ||
                cls.contains("ProgressBar", ignoreCase = true) ||
                cls.contains("Slider", ignoreCase = true) ||
                cls.contains("Range", ignoreCase = true)
            if (!ok) return false
        }
        return true
    }

    /** 启动汽水音乐动作循环；第一条动作前先等它自己的延时。 */
    fun startActionLoop() {
        if (!prefs.isProfileEnabled(AppProfiles.KEY_QISHUI)) return
        val actions = ActionModels.decodeActions(prefs.timedActionsJson)
        if (actions.isEmpty() || loopRunning) return
        loopRunning = true
        actionIndex = 0
        handler.removeCallbacks(loopRunnable)
        handler.postDelayed(loopRunnable, actions[0].delaySeconds.coerceIn(1, 3600) * 1000L)
        prefs.lastScrollReason = "汽水音乐：动作循环已启动"
    }

    fun stopActionLoop() {
        loopRunning = false
        handler.removeCallbacks(loopRunnable)
        prefs.lastScrollReason = "汽水音乐：动作循环已停止"
    }

    fun isActionLoopRunning(): Boolean = loopRunning

    private fun execute(action: TimedAction) {
        val marker = ActionModels.decodeMarkers(prefs.markersJson)
            .firstOrNull { it.name == action.markerName } ?: return
        when (action.type) {
            ActionModels.ACTION_CLICK -> sink.tap(marker.x.toFloat(), marker.y.toFloat())
            ActionModels.ACTION_SWIPE_UP ->
                sink.swipeAt(marker.x.toFloat(), marker.y.toFloat(), true)
            ActionModels.ACTION_SWIPE_DOWN ->
                sink.swipeAt(marker.x.toFloat(), marker.y.toFloat(), false)
        }
        prefs.lastScrollReason =
            "汽水音乐：${ActionModels.typeLabel(action.type)} @ ${marker.name}"
    }

    companion object {
        private const val COOLDOWN_MS = 1500L
    }
}
