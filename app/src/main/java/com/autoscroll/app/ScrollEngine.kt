package com.autoscroll.app

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 滑动决策引擎。
 *
 * 三种模式：
 * - 定时滑动（MODE_TIMED）：每 1 秒轮询，到达目标 App 配置的间隔后上滑；广告态下暂停。
 * - 智能识别（MODE_SMART）：命中播放结束关键词时上滑一次，另有超时兜底。
 * - 短剧广告（MODE_DRAMA，默认）：按「正片 → 广告倒计时 → 广告结束可上滑」三态精确控制。
 *   这是为「红果短剧 / 抖音免费短剧」这类「看完广告解锁下一集」的场景设计的：
 *   1) 正片播放中，或底部提示「1秒后进入广告」、进度条走到最后：不滑动，进入等待态；
 *   2) 广告播放中，底部显示「7 秒后可继续看下一集」：绝不滑动，否则广告白看、下一集解锁不了；
 *   3) 广告播完，底部变成「上滑继续看下一集」：这是唯一允许上滑的时机，边沿触发一次。
 *
 * 所有模式共用 1.5 秒冷却；锁屏、暂停、非目标 App、授权失效时均不滑动。
 *
 * @param swipeAction 实际执行上滑的函数，返回是否成功派发手势
 * @param licenseProvider 授权状态提供者，所有滑动决策都必须经过该门禁；默认放行以兼容其它调用点
 */
class ScrollEngine(
    private val prefs: Prefs,
    private val swipeAction: () -> Boolean,
    private val licenseProvider: () -> Boolean = { true }
) {
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var foregroundPackage = ""
    private var screenOn = true
    private var lastScrollAt = 0L
    private var lastAutoScrollAt = 0L
    private var adDetectedAt = 0L
    /** 智能模式结束信号边沿锁存：同一段常驻文字只触发一次滑动。 */
    private var endSignalLatched = false

    // ---- 短剧广告模式状态 ----
    private var dramaPhase = PHASE_PLAYING
    private var phaseChangedAt = 0L
    /** 进入「广告等待态」且尚未看到可上滑提示的起点，用于超时兜底。 */
    private var adWaitStartedAt = 0L
    /** READY 信号边沿锁存：同一段「上滑继续看下一集」只触发一次滑动。 */
    private var readyLatched = false
    /** READY 常驻但手势可能失败时的有限重试次数，防止连续狂滑。 */
    private var readyRetryCount = 0
    private var lastReadyScrollAt = 0L
    private var lastPhaseLabel = ""

    /** 每秒轮询一次，负责定时模式、智能模式兜底、短剧模式的 READY 复查与广告超时兜底。 */
    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            evaluateTicker()
            // evaluateTicker 可能因授权失效调用 stop()，此时不能再续期定时器。
            if (running) handler.postDelayed(this, TICK_MS)
        }
    }

    /** 启动轮询。重复调用无副作用。 */
    fun start() {
        // 无授权时禁止启动，避免无障碍服务恢复绑定后绕过闸门。
        if (!licenseProvider()) return
        if (running) return
        running = true
        lastAutoScrollAt = System.currentTimeMillis()
        phaseChangedAt = lastAutoScrollAt
        adWaitStartedAt = 0L
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, TICK_MS)
    }

    /** 停止轮询，例如锁屏或无障碍服务中断时。 */
    fun stop() {
        running = false
        handler.removeCallbacks(ticker)
    }

    /**
     * 授权状态变化时由界面通知引擎，立即停机或在满足条件时恢复。
     * 即使没有收到通知，evaluateTicker / onAccessibilityEvent / doScroll 也会自行复核授权。
     */
    fun onLicenseChanged(licensed: Boolean) {
        if (!licensed) {
            stop()
        } else if (prefs.masterEnabled && screenOn) {
            start()
        }
    }

    /** 屏幕亮灭变化处理。 */
    fun onScreenStateChanged(on: Boolean) {
        screenOn = on
        if (!on) {
            stop()
        } else if (prefs.masterEnabled && licenseProvider()) {
            start()
        }
    }

    /** 前台包名变化时重置计时与三态，避免切回后台期间累计出立即滑动。 */
    fun onForegroundChanged(packageName: String) {
        if (foregroundPackage == packageName) return
        foregroundPackage = packageName
        lastAutoScrollAt = System.currentTimeMillis()
        phaseChangedAt = lastAutoScrollAt
        adDetectedAt = 0L
        endSignalLatched = false
        dramaPhase = PHASE_PLAYING
        adWaitStartedAt = 0L
        readyLatched = false
        readyRetryCount = 0
        lastPhaseLabel = ""
        prefs.dramaPhaseLabel = "等待识别"
        prefs.lastScrollReason = "无"
    }

    /**
     * 无障碍事件回调入口。按当前目标实际使用的模式分流到不同判定逻辑。
     */
    fun onAccessibilityEvent(
        event: AccessibilityEvent,
        texts: List<String>,
        roots: List<AccessibilityNodeInfo>,
        observedPackage: String
    ) {
        // 授权门禁放在最前面：一旦失效立即停机，后台不再处理任何无障碍事件。
        if (!licenseProvider()) {
            stop()
            return
        }
        // event 参数保留用于后续扩展基于事件类型的精细化判断。
        if (!running) return
        if (!prefs.masterEnabled || prefs.paused || !screenOn) return
        // 文本已由服务从「排除本 App 后的应用窗口」收集，不再依赖
        // 可能被桌面 / 系统窗口事件污染的前台包名。
        val mode = resolveMode(observedPackage) ?: return
        if (ServerConfig.FREE_TEST_BUILD) {
            prefs.lastEventAtMillis = System.currentTimeMillis()
            prefs.lastEventPackage = observedPackage
            prefs.lastEventTextCount = texts.size
            prefs.lastEventSample = texts.joinToString(" | ").take(80)
            prefs.lastEventWindowCount = roots.size
        }
        when (mode) {
            AppTargets.MODE_DRAMA -> onDramaEvent(texts, roots)
            AppTargets.MODE_SMART -> onSmartEvent(texts)
            AppTargets.MODE_TIMED -> updateAdState(texts)
        }
    }

    /** 智能模式：广告关键词抑制 + 播放结束关键词触发。文本先剔除「免广告」等常驻干扰词。 */
    private fun onSmartEvent(texts: List<String>) {
        val normalized = normalizeTexts(texts)
        val joined = normalized.joinToString(separator = " ")
        if (joined.isNotEmpty() && containsAdSignal(joined, parseKeywords(prefs.adKeywords))) {
            adDetectedAt = System.currentTimeMillis()
        }
        if (isAdActive()) return
        val endNow = isEndState(normalized, prefs.endKeywords)
        if (!endNow) {
            endSignalLatched = false
            return
        }
        if (endSignalLatched || !canScroll()) return
        if (System.currentTimeMillis() - lastAutoScrollAt < MIN_SMART_DWELL_MS) return
        if (doScroll("智能识别：播放结束关键词")) endSignalLatched = true
    }

    /** 定时模式：只刷新广告态，由 ticker 决定是否到点滑动。 */
    private fun updateAdState(texts: List<String>) {
        val joined = normalizeTexts(texts).joinToString(separator = " ")
        if (joined.isEmpty()) return
        if (containsAdSignal(joined, parseKeywords(prefs.adKeywords))) {
            adDetectedAt = System.currentTimeMillis()
        }
    }

    /**
     * 短剧广告模式核心：三态判定，优先级为「可上滑 > 倒计时 > 进度条到底 > 正片」。
     *
     * 关键取舍：
     * - 可上滑提示优先级最高：出现「上滑继续观看短剧」这类明确动作指令，就代表广告
     *   已经结束、可以翻下一集，无论此前是否经历过倒计时态。部分广告流程不播倒计时，
     *   直接给出可上滑提示；若让倒计时优先，会被残留的「秒后」「观看广告」文字压住而永不滑动。
     * - 判定前剔除「免广告」等常驻按钮文字，否则「广告」二字在三个界面都存在，会误判。
     * - 「7 秒后可继续看下一集」不含动作词，不会被当成可上滑信号，仍正确进入等待态。
     * - 正片播放期间 ticker 不做超时兜底滑动，避免打断剧情。
     */
    private fun onDramaEvent(texts: List<String>, roots: List<AccessibilityNodeInfo>) {
        val normalized = normalizeTexts(texts)
        val joined = normalized.joinToString(separator = " ")
        val countdownHit = joined.isNotEmpty() &&
            containsAny(joined, parseKeywords(prefs.adWaitKeywords))
        val readyHit = isReadySignal(normalized)
        val progressAtEnd = prefs.progressDetectEnabled &&
            roots.any { isProgressAtEnd(it) }

        val newPhase = when {
            // 唯一允许上滑的时机：「上滑继续看下一集」「上滑继续观看短剧」等明确提示。
            // 不要求先经历倒计时态，兼容「广告播完直接出提示」的流程。
            readyHit -> PHASE_READY
            // 「1秒后进入广告」「7 秒后可继续看下一集」：等待，绝不滑动。
            countdownHit -> PHASE_AD_WAITING
            // 正片底部进度条走到最后，视为即将进入广告，进入等待态。
            progressAtEnd -> PHASE_AD_WAITING
            else -> PHASE_PLAYING
        }
        setDramaPhase(newPhase, progressAtEnd)
        tryScrollForReady("短剧广告：识别到可上滑提示")
    }

    /** 更新三态、维护边沿锁存与界面状态标签。 */
    private fun setDramaPhase(newPhase: Int, progressAtEnd: Boolean) {
        val now = System.currentTimeMillis()
        if (newPhase != dramaPhase) {
            dramaPhase = newPhase
            phaseChangedAt = now
        }
        when (newPhase) {
            PHASE_AD_WAITING -> if (adWaitStartedAt == 0L) adWaitStartedAt = now
            PHASE_READY -> adWaitStartedAt = 0L
            PHASE_PLAYING -> adWaitStartedAt = 0L
            else -> Unit
        }
        if (newPhase != PHASE_READY) {
            readyLatched = false
            readyRetryCount = 0
        }
        val label = when (newPhase) {
            PHASE_AD_WAITING ->
                if (progressAtEnd) "进度条到底 / 广告中：等待可上滑提示（不滑动）"
                else "广告倒计时中：等待播完（不滑动）"
            PHASE_READY -> "可上滑：继续观看 / 下一集"
            else -> "正片播放中（不滑动）"
        }
        if (label != lastPhaseLabel) {
            lastPhaseLabel = label
            prefs.dramaPhaseLabel = label
        }
    }

    /**
     * READY 态的上滑触发：事件回调与 ticker 都会调用，即使界面没有抛内容变化事件也能补上。
     * 采用边沿触发，避免「上滑继续看下一集」常驻时连续狂滑；手势失败时允许有限次重试。
     */
    private fun tryScrollForReady(reason: String) {
        if (dramaPhase != PHASE_READY) return
        if (!prefs.masterEnabled || prefs.paused || !screenOn) return
        if (!licenseProvider()) {
            stop()
            return
        }
        val now = System.currentTimeMillis()
        if (!readyLatched) {
            if (!canScroll()) return
            if (now - lastAutoScrollAt < MIN_DRAMA_DWELL_MS) return
            if (!doScroll(reason)) return
            readyLatched = true
            readyRetryCount = 0
            lastReadyScrollAt = now
            return
        }
        // 提示常驻且手势可能未生效：有限次重试，避免一次失败就永久卡住或多滑好几集。
        if (readyRetryCount < MAX_READY_RETRIES &&
            now - lastReadyScrollAt >= READY_RETRY_MS && canScroll()
        ) {
            if (doScroll("$reason（手势复查重试）")) {
                readyRetryCount++
                lastReadyScrollAt = now
            }
        }
    }

    /** 每秒检查一次是否需要滑动。短剧模式下正片播放期间不做任何兜底滑动。 */
    private fun evaluateTicker() {
        // 授权失效立即停机，避免到期后继续占用无障碍事件与定时器。
        if (!licenseProvider()) {
            stop()
            return
        }
        if (!prefs.masterEnabled || prefs.paused || !screenOn) return
        val packageName = foregroundPackage
        // 免费测试版不依赖前台包名，窗口快照为空时仍保留 READY 复查能力。
        if (packageName.isEmpty() && !ServerConfig.FREE_TEST_BUILD) return
        val config = prefs.getTargetConfig(packageName)
        if (!config.enabled && !ServerConfig.FREE_TEST_BUILD) return
        val mode = resolveMode(packageName) ?: return
        if (!canScroll()) return

        val now = System.currentTimeMillis()
        when (mode) {
            AppTargets.MODE_TIMED -> {
                if (isAdActive()) return
                val interval = config.intervalSeconds.coerceAtLeast(MIN_INTERVAL_SECONDS) * 1000L
                if (now - lastAutoScrollAt >= interval) doScroll("定时滑动到点")
            }
            AppTargets.MODE_SMART -> {
                if (isAdActive()) return
                val maxWait = prefs.smartMaxWaitSeconds.coerceAtLeast(MIN_SMART_WAIT_SECONDS) * 1000L
                if (now - lastAutoScrollAt >= maxWait) doScroll("智能模式兜底超时")
            }
            AppTargets.MODE_DRAMA -> {
                // READY 复查：防止某些机型没抛 windowContentChanged 事件导致漏滑。
                if (dramaPhase == PHASE_READY) {
                    tryScrollForReady("短剧广告：识别到可上滑提示（定时复查）")
                    return
                }
                // 只有「广告等待态」才有超时兜底。默认 180 秒，足以覆盖常见激励广告，
                // 且正片播放中绝不兜底滑动，不会打断剧情。
                val timeout = prefs.adWaitTimeoutSeconds
                    .coerceAtLeast(MIN_AD_WAIT_TIMEOUT_SECONDS) * 1000L
                if (dramaPhase == PHASE_AD_WAITING && adWaitStartedAt > 0L &&
                    now - adWaitStartedAt >= timeout
                ) {
                    if (doScroll("广告等待超时兜底（${timeout / 1000L} 秒未出现可上滑提示）")) {
                        adWaitStartedAt = 0L
                    }
                }
                // 正片播放期间（PHASE_PLAYING）不做任何定时兜底滑动。
                // 曾有按固定间隔定时滑动的兜底逻辑，会在视频 / 正片没播完时强行划走、
                // 严重影响观感，已移除；手势通道由首屏「立即滑动一次」自检验证。
            }
        }
    }

    /**
     * 执行一次滑动并刷新冷却与计时基准；派发前最后复核授权与开关。
     * 消费 swipeAction() 的 Boolean：正式版跨引擎仲裁拒绝 / 手势派发失败时
     * 不写 lastScrollReason、不刷新冷却与计时基准，由调用方保持未闩锁状态并重试。
     */
    private fun doScroll(reason: String): Boolean {
        if (!licenseProvider() || !prefs.masterEnabled || prefs.paused || !screenOn) return false
        if (!swipeAction()) return false
        lastScrollAt = System.currentTimeMillis()
        lastAutoScrollAt = lastScrollAt
        adWaitStartedAt = 0L
        prefs.lastScrollReason = reason
        return true
    }

    /** 冷却时间内忽略一切新的滑动请求。 */
    private fun canScroll(): Boolean {
        return System.currentTimeMillis() - lastScrollAt >= COOLDOWN_MS
    }

    /** 解析目标实际使用的模式：单个目标可覆盖全局选择。 */
    private fun resolveMode(packageName: String): String? {
        if (ServerConfig.FREE_TEST_BUILD) {
            // 文本快照已排除本 App 窗口，无需再用前台包名做门禁；
            // 没有有效应用窗口时 texts 为空，三态自然落到 PLAYING，不会误滑。
            return prefs.currentMode
        }
        if (packageName.isEmpty()) return null
        val config = prefs.getTargetConfig(packageName)
        if (!config.enabled) return null
        return when (config.mode) {
            AppTargets.MODE_TIMED, AppTargets.MODE_SMART, AppTargets.MODE_DRAMA -> config.mode
            else -> prefs.currentMode
        }
    }

    /** 广告态只在最近几秒内有效，防止标志位长期卡住。 */
    private fun isAdActive(): Boolean {
        return System.currentTimeMillis() - adDetectedAt < AD_FRESH_MS
    }

    /** 任一播放结束关键词出现在节点文本中即视为本条结束。 */
    private fun isEndState(texts: List<String>, keywordText: String): Boolean {
        val keywords = parseKeywords(keywordText)
        if (keywords.isEmpty()) return false
        return texts.any { text -> keywords.any { keyword -> text.contains(keyword) } }
    }

    /** 任一关键词命中即为真，供短剧模式的倒计时与可上滑判定使用。 */
    private fun containsAny(text: String, keywords: List<String>): Boolean {
        return keywords.any { text.contains(it) }
    }

    /**
     * 可上滑信号：命中预置短语，或同一条文本内同时出现「上滑」类动作词与「下一集 / 短剧」类目标词。
     * 「7 秒后可继续看下一集」不含动作词，因此不会被误判。
     * 预置短语额外对去空格的整窗串匹配一次，兼容 App 把「上滑」「继续观看短剧」拆成多个节点的情况；
     * 组合判定仍严格按单条文本进行，避免「上滑查看更多」+「继续观看」被拼接误判、提前划走正片。
     */
    private fun isReadySignal(texts: List<String>): Boolean {
        val joined = texts.joinToString(separator = " ")
        val compact = joined.replace(" ", "")
        val phrases = parseKeywords(prefs.readyKeywords)
        if (containsAny(joined, phrases) || containsAny(compact, phrases)) return true
        val actions = parseKeywords("上滑,上划,上拉,向上滑,向上滑动,往上滑,滑动")
        val targets = parseKeywords("下一集,下集,继续看,继续观看,短剧,剧集")
        return texts.any { text ->
            actions.any { text.contains(it) } && targets.any { text.contains(it) }
        }
    }

    /**
     * 剔除「免广告」等常驻干扰词。
     * 逐条文本剔除而不是拼接后剔除，避免跨节点文本被错误拼成新的关键词。
     */
    private fun normalizeTexts(texts: List<String>): List<String> {
        val excludes = parseKeywords(prefs.excludeKeywords)
        if (excludes.isEmpty()) return texts
        return texts.map { text ->
            var normalized = text
            for (word in excludes) {
                normalized = normalized.replace(word, "")
            }
            normalized
        }.filter { it.isNotBlank() }
    }

    /**
     * 读取窗口内可访问的进度条（RangeInfo / ProgressBar / SeekBar），
     * 当进度达到 97% 以上时认为「正片已播完、即将进入广告」。
     * 抖音 / 短剧类 App 多使用自定义 View，不保证暴露进度信息；
     * 此时由「秒后进入广告」等倒计时文案进入等待态，功能不受影响。
     */
    private fun isProgressAtEnd(root: AccessibilityNodeInfo?): Boolean {
        // visited[0] 记录已访问节点数，避免大节点树在高频内容变化事件下拖慢主线程。
        return findProgressAtEnd(root, 0, IntArray(1))
    }

    private fun findProgressAtEnd(
        node: AccessibilityNodeInfo?,
        depth: Int,
        visited: IntArray
    ): Boolean {
        if (node == null || depth > MAX_TREE_DEPTH || visited[0] >= MAX_PROGRESS_NODES) return false
        visited[0]++
        val range = node.rangeInfo
        if (range != null) {
            val max = range.max
            val current = range.current
            if (max > 0f && current >= max * PROGRESS_END_RATIO) return true
        }
        for (i in 0 until node.childCount) {
            if (findProgressAtEnd(node.getChild(i), depth + 1, visited)) return true
        }
        return false
    }

    /** 支持中英文逗号、空格和换行分隔，方便用户在界面上编辑。 */
    private fun parseKeywords(raw: String): List<String> {
        return raw.split(',', '，', '\n', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /**
     * 单字关键词（例如「秒」）按辅助线索处理：需要同一文本中命中至少两个单字词才算广告。
     * 默认配置只有一个单字词「秒」，因此它不会单独触发广告判定。
     */
    private fun containsAdSignal(text: String, keywords: List<String>): Boolean {
        val strong = keywords.filter { it.length >= 2 }
        val weak = keywords.filter { it.length == 1 }
        if (strong.any { text.contains(it) }) return true
        return weak.count { text.contains(it) } >= 2
    }

    /**
     * 收集单个窗口的可见文本与内容描述，供服务遍历多窗口时复用。
     * 限制深度和总数量以保证性能；合并多窗口时上限见 MAX_TEXT_COUNT。
     */
    fun collectTextsInto(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        collectTextsInternal(node, 0, out)
    }

    private fun collectTextsInternal(
        node: AccessibilityNodeInfo?,
        depth: Int,
        out: MutableList<String>
    ) {
        if (node == null || depth > MAX_TREE_DEPTH || out.size >= MAX_TEXT_COUNT) return
        node.text?.toString()?.trim()?.let { if (it.isNotEmpty()) out.add(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            node.contentDescription?.toString()?.trim()?.let { if (it.isNotEmpty()) out.add(it) }
        }
        val count = node.childCount
        for (i in 0 until count) {
            collectTextsInternal(node.getChild(i), depth + 1, out)
        }
    }

    companion object {
        private const val TICK_MS = 1000L
        private const val COOLDOWN_MS = 1500L
        private const val AD_FRESH_MS = 4000L
        private const val MIN_SMART_DWELL_MS = 4000L
        private const val MIN_DRAMA_DWELL_MS = 1000L
        private const val READY_RETRY_MS = 15000L
        private const val MAX_READY_RETRIES = 1
        private const val MIN_INTERVAL_SECONDS = 3
        private const val MIN_SMART_WAIT_SECONDS = 10
        private const val MIN_AD_WAIT_TIMEOUT_SECONDS = 30
        private const val PROGRESS_END_RATIO = 0.97f
        private const val MAX_TREE_DEPTH = 12
        private const val MAX_TEXT_COUNT = 240
        private const val MAX_PROGRESS_NODES = 200

        /** 正片播放中：不滑动。 */
        private const val PHASE_PLAYING = 0
        /** 广告倒计时 / 进度条到底：等待广告播完，不滑动。 */
        private const val PHASE_AD_WAITING = 1
        /** 广告播完、出现「上滑继续看下一集」：唯一允许滑动的状态。 */
        private const val PHASE_READY = 2
    }
}
