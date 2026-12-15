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
 * 四个固定 App 的「对应行为」引擎。
 *
 * 重要：包名只用于界面显示，不再作为拦截门禁。
 * 1.5.0 / 1.5.1 把 AppProfiles.match(packageName) 精确匹配当硬门禁，
 * 真机上窗口列表常被桌面 / 系统窗口抢占、内置包名也可能与渠道包不一致，
 * 一旦匹配失败整个引擎直接 return，一次都不滑（真机反馈「还是没有用」）。
 * 现在改为行为驱动：四个卡片开关分别控制「短剧上滑文案」「视频进度条到底」
 * 「动作循环」「定时兜底」是否启用，与当前包名无关。
 */
class ProfileEngine(
    private val prefs: Prefs,
    private val sink: GestureSink
) {
    private val handler = Handler(Looper.getMainLooper())
    private var lastSwipeAt = 0L
    private var readyLatched = false
    private var progressLatched = false
    private var loopRunning = false
    private var actionIndex = 0
    private var fallbackRunning = false
    private var visualLatched = false

    /**
     * 图像识别链路当前是否可用（Android 11+ 且截屏未被 FLAG_SECURE 拦截）。
     * 由无障碍服务在每次截屏后更新；不可用时自动退回文字判定，避免「一次都不滑」。
     */
    @Volatile
    var visualPipelineAvailable: Boolean = false
        private set

    fun setVisualPipelineAvailable(value: Boolean) {
        visualPipelineAvailable = value
    }

    /** 一次快照里各行为的判定片段，最后合并成一行写入诊断，避免相互覆盖。 */
    private val judgeParts = ArrayList<String>()

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!loopRunning) return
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
            // 不再要求前台包名精确等于内置汽水音乐包名（渠道包/窗口抢占都会让它失配），
            // 只要当前是「真实 App 界面」就执行；桌面 / 系统 / 本 App 界面跳过。
            val fg = prefs.foregroundPackage
            val blocked = fg.isEmpty() || fg == "android" ||
                fg.startsWith("com.android.systemui") || fg.contains("launcher") ||
                fg.contains("inputmethod") || fg == "com.autoscroll.app"
            if (!blocked) execute(current)
            actionIndex = safeIndex + 1
            val nextIndex = ((actionIndex % actions.size) + actions.size) % actions.size
            val nextDelay = actions[nextIndex].delaySeconds.coerceIn(1, 3600) * 1000L
            handler.postDelayed(this, nextDelay)
        }
    }

    /** 定时兜底：短剧用自绘文字导致无障碍读不到时，用户手动开启的保底路径，默认关闭。 */
    private val fallbackRunnable = object : Runnable {
        override fun run() {
            if (!fallbackRunning) return
            if (prefs.masterEnabled && !prefs.paused) {
                val ok = sink.swipeUpCenter()
                prefs.lastGestureOk = ok
                prefs.lastScrollReason = if (ok) "定时兜底：已上滑" else "定时兜底：手势派发失败"
            }
            handler.postDelayed(this, prefs.timedFallbackSeconds.coerceIn(3, 3600) * 1000L)
        }
    }

    /** 每次窗口快照到来时调用；开关决定执行哪些行为，包名只作显示。 */
    fun onWindowSnapshot(
        packageName: String,
        lowerTexts: List<String>,
        roots: List<AccessibilityNodeInfo>
    ) {
        val matched = AppProfiles.match(packageName) { prefs.getProfilePackage(it) }
        prefs.lastActiveProfile = matched?.name ?: "按行为识别（包名未匹配）"

        val dramaEnabled = prefs.isProfileEnabled(AppProfiles.KEY_HONGGUO_DRAMA) ||
            prefs.isProfileEnabled(AppProfiles.KEY_HONGGUO_COMIC)
        // 抖音标注为「待开发，敬请期待」：即使历史版本曾开启过，也不再执行进度条判定，
        // 与首屏占位展示保持一致。功能开发完成时去掉 AppProfiles 里的 comingSoon 即可恢复。
        val douyinEnabled = !AppProfiles.isComingSoon(AppProfiles.KEY_DOUYIN) &&
            prefs.isProfileEnabled(AppProfiles.KEY_DOUYIN)

        judgeParts.clear()
        // 1.6.0-test：短剧 / 漫剧改为「看提示条图像」，不再以下半区文字为主判定。
        // 只有两种情况才回退到文字判定：截屏链路不可用（低版本 / FLAG_SECURE），
        // 或用户在「兼容模式」里主动打开。这样既满足「不再检测文字」，又不会
        // 在截屏被系统拦截时彻底失效。
        val textJudge = prefs.visualTextFallbackEnabled || !visualPipelineAvailable
        if (dramaEnabled && textJudge) {
            handleDramaReady(lowerTexts)
        } else if (dramaEnabled) {
            readyLatched = false
            judgeParts.add("短剧：由图像识别判定（文字判定已关闭）")
        } else {
            readyLatched = false
            judgeParts.add("短剧：已关闭")
        }
        // 抖音走的是控件 RangeInfo（进度条），不是文字检测，按用户要求保留「只用进度条」。
        if (douyinEnabled) {
            handleProgress(roots)
        } else {
            progressLatched = false
            judgeParts.add(
                if (AppProfiles.isComingSoon(AppProfiles.KEY_DOUYIN)) "抖音：待开发，敬请期待"
                else "抖音：已关闭"
            )
        }
        // 合并写入，只在内容变化时落盘（无障碍事件很频繁）。
        val joined = judgeParts.joinToString(" ｜ ")
        if (prefs.lastJudgeText != joined) prefs.lastJudgeText = joined
    }

    /**
     * 图像识别命中提示条时由无障碍服务回调。
     * 边沿闩锁 + 冷却双保险：同一条提示只滑一次，不连滑、不打断正片。
     */
    fun onVisualHit(score: Float): Boolean {
        if (!canSwipe() || visualLatched) return false
        lastSwipeAt = System.currentTimeMillis()
        val ok = sink.swipeUpCenter()
        prefs.lastGestureOk = ok
        prefs.lastScrollReason = if (ok) {
            "短剧/漫剧：图像命中「上滑继续观看短剧」（相似度 ${(score * 100).toInt()}%）"
        } else {
            "短剧/漫剧：图像命中但手势派发失败，等待重试"
        }
        if (ok) visualLatched = true
        return ok
    }

    /** 未命中时复位闩锁，下一条新提示才能再次触发上滑。 */
    fun onVisualMiss() {
        visualLatched = false
    }

    private fun handleDramaReady(lowerTexts: List<String>) {
        val hit = lowerTexts.any { text ->
            AppProfiles.DRAMA_READY_PHRASES.any { text.contains(it) }
        }
        if (!hit) {
            readyLatched = false
            judgeParts.add("短剧：下半区 ${lowerTexts.size} 条文字，未命中上滑提示")
            return
        }
        judgeParts.add("短剧：命中「上滑继续观看短剧」")
        if (readyLatched || !canSwipe()) return
        // 无论成败都节流，但派发失败时不置闩锁，允许下一次重试补滑。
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
            judgeParts.add("抖音：未发现走到末尾的视频进度条")
            return
        }
        judgeParts.add("抖音：视频进度条到底")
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

    /** 找走到末尾的「视频进度条」：可见、横向细长、进度类控件，排除音量/亮度滑杆。 */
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

    /** 定时兜底由用户手动开启 / 关闭；开启状态持久化，服务重启后自动恢复。 */
    fun startFallback() {
        if (fallbackRunning) return
        fallbackRunning = true
        handler.removeCallbacks(fallbackRunnable)
        handler.postDelayed(fallbackRunnable, prefs.timedFallbackSeconds.coerceIn(3, 3600) * 1000L)
        prefs.lastScrollReason = "定时兜底：已开启"
    }

    fun stopFallback() {
        fallbackRunning = false
        handler.removeCallbacks(fallbackRunnable)
        prefs.lastScrollReason = "定时兜底：已关闭"
    }

    fun isFallbackRunning(): Boolean = fallbackRunning

    private fun execute(action: TimedAction) {
        val marker = ActionModels.decodeMarkers(prefs.markersJson)
            .firstOrNull { it.name == action.markerName }
        if (marker == null) {
            // 找不到点不静默失败：写进首屏「最近一次自动滑动的原因」提示重新取点。
            prefs.lastScrollReason = "汽水音乐：找不到标记点「${action.markerName}」，请重新取点"
            return
        }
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
