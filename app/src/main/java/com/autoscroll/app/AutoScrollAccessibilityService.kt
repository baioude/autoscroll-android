package com.autoscroll.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 无障碍服务核心。
 *
 * 免费功能测试版走 [ProfileEngine]：只认四个固定 App 的专属行为，
 * 完全停用旧的 [ScrollEngine]（关键词 / 三态 / 定时兜底），避免两套逻辑
 * 同时判定造成重复上滑或在正片播放中打断。
 *
 * 正式付费版会同时存在三套滑动源（ScrollEngine / ProfileEngine 文字回退 /
 * 图像链路），因此所有上滑统一经过 [trySwipe] 做 7 秒跨引擎仲裁，
 * 沿用「避免重复上滑或打断正片」的同一约束。
 *
 * 文本采集刻意遍历所有应用窗口并排除本 App 自身窗口：本 App 有常驻悬浮按钮，
 * 它是最上层可交互窗口，若直接用 rootInActiveWindow，拿到的会是本 App 的窗口树，
 * 目标 App 的「上滑继续观看短剧」反而读不到。
 */
class AutoScrollAccessibilityService : AccessibilityService(), GestureSink {

    private lateinit var prefs: Prefs
    private lateinit var licenseManager: LicenseManager
    private lateinit var engine: ScrollEngine
    private var profileEngine: ProfileEngine? = null
    private var visualScanController: VisualScanController? = null
    private val handler = Handler(Looper.getMainLooper())
    private var screenReceiver: BroadcastReceiver? = null

    /**
     * onInterrupt 的延迟自愈：vivo 等 ROM 中断后只回调 onInterrupt，未必再回调
     * onServiceConnected，单向 stop() 会让识别循环永久停摆。延迟重启仍走完整授权门禁。
     */
    private val restartScanRunnable = Runnable { startVisualScanIfAllowed() }

    /**
     * 时间驱动的自主自愈：服务存活期间每 5s 巡检一次，完全不依赖无障碍事件、
     * onInterrupt / onServiceConnected / ACTION_SCREEN_ON 等 ROM 回调，也不依赖墙钟。
     *
     * 根因：识别循环 stop() 后，控制器自身 watchdog 被 removeCallbacks 且只在
     * running==true 时续投，onInterrupt 的 1.5s 重启是一次性且可被 ACTION_SCREEN_OFF
     * 取消，事件心跳在短剧画面无事件时静默 —— 全仓没有任何「时间驱动」的重启入口，
     * 只有用户回 App 触发 onResume() 才能恢复。这里补上唯一缺的那个维度。
     */
    private val ensureScanRunnable = object : Runnable {
        override fun run() {
            try {
                ensureScanIfNeeded()
            } finally {
                if (visualScanController != null) handler.postDelayed(this, ENSURE_INTERVAL_MS)
            }
        }
    }

    /** 与 VisualScanController.setScreenOn 同步的本地镜像，只用于自愈路径的门禁。 */
    private var screenOn = true

    /** 心跳限流基准（单调时钟），短剧播放时事件密集，每 10s 最多检查一次。 */
    private var lastHeartbeatElapsed = 0L

    /** 服务侧授权复核基准（单调时钟），与 MainActivity 的 30min verify / 60s resume 节流互补。 */
    private var lastLicenseRefreshElapsed = 0L

    /** 绑定授权用的稳定设备 ID，服务侧 verify 与界面用的是同一个值。 */
    private var deviceId: String = ""

    /**
     * 正式版跨引擎上滑仲裁：ScrollEngine / ProfileEngine（文字回退）/ VisualScanController
     * 三套来源共用同一条单调时钟时间线，避免各自 1.5s/7s 冷却互不可见造成重复上滑。
     * 只在 !FREE_TEST_BUILD 生效，且只作用于「上滑」，tap / swipeAt 不经过这里。
     */
    @Volatile
    private var lastUpSwipeAtMs = -VisualScanController.SWIPE_COOLDOWN_MS
    private val upSwipeArbiter = Any()

    /**
     * 最近一次「上滑」手势对象，仅用于手势执行层的结果回调令牌。
     * GestureResultCallback 是异步的，用 GestureDescription 对象身份区分「这一次」，
     * 保证迟到的旧回调不会误清新派发占用的 7 秒仲裁时间线。
     */
    @Volatile
    private var pendingUpSwipeGesture: GestureDescription? = null

    /** 一次事件采集到的窗口快照：已排除本 App 自身窗口。 */
    private data class WindowSnapshot(
        val texts: List<String>,
        val lowerTexts: List<String>,
        val roots: List<AccessibilityNodeInfo>,
        val topAppPackage: String
    )

    override fun onCreate() {
        super.onCreate()
        markConnected(true)
        activeInstance = this
        prefs = Prefs(this)
        licenseManager = LicenseManager(prefs)
        deviceId = DeviceId.resolve(applicationContext, prefs).id
        // 首个保活 verify 固定在服务起来 10 分钟后，避开 MainActivity.onCreate 的 syncLicense。
        lastLicenseRefreshElapsed = SystemClock.elapsedRealtime()
        engine = ScrollEngine(prefs, ::performSwipe, { licenseManager.isLicensed })
        // 免费版绝不把旧引擎挂到静态引用上：否则 MainActivity 的
        // onLicenseChanged 会经它启动 ticker，与专属引擎重复滑动。
        if (!ServerConfig.FREE_TEST_BUILD) activeEngine = engine
        stopCallback = {
            engine.stop()
            profileEngine?.stopActionLoop()
        }

        // 1.7.0-test 的「截屏 → 图像识别 → 上滑」链路两个分支共用，不再按
        // FREE_TEST_BUILD 装载：否则切到正式付费版会整套丢失图像检测能力。
        val pe = ProfileEngine(prefs, this)
        profileEngine = pe
        activeProfileEngine = pe
        // 按方向懒加载两套提示条模板。
        val detector: VisualDetector = OrientationVisualDetector(this)
        val controller = VisualScanController(
            this, prefs, detector, handler,
            onHit = { score ->
                // 正式版授权门禁：未授权只保留截屏识别与诊断，绝不派发手势。
                // 只靠 start()/stop() 拦不住：界面「立即识别一次」走 requestOnce()，
                // 它绕过 running 直接取帧；onHit 是全部命中路径的唯一汇合点，
                // 在这里返回 false 才能覆盖自动循环与手动自检两条路径，且
                // VisualScanController 仍按失败复位，不改变手势失败重试语义。
                if (!ServerConfig.FREE_TEST_BUILD && !licenseManager.isLicensed) false
                else pe.onVisualHit(score)
            },
            onMiss = { pe.onVisualMiss() },
            onPipelineChanged = { ok -> pe.setVisualPipelineAvailable(ok) },
            // isLicensed 是按服务端时间推导的 getter，会在无事件的情况下自行翻 false；
            // 每帧复核一次，消除「授权已失效但循环仍在截屏空转」的窗口。
            scanAllowed = { ServerConfig.FREE_TEST_BUILD || licenseManager.isLicensed }
        )
        visualScanController = controller
        activeVisualScanController = controller

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> onScreenState(false)
                    Intent.ACTION_SCREEN_ON -> onScreenState(true)
                }
            }
        }
        registerReceiver(screenReceiver, filter)

        ForegroundController.ensureStarted(this)
        // 自检手势是不经仲裁的直接上滑入口，只给免费测试版；正式版保持 null。
        if (ServerConfig.FREE_TEST_BUILD) testSwipeAction = { dispatchSwipeGesture() }
        if (ServerConfig.FREE_TEST_BUILD) {
            // 已配置过汽水音乐动作序列时，服务一起来就恢复循环（重复调用无副作用）。
            profileEngine?.startActionLoop()
            // 用户开启过定时兜底时，服务重启后自动恢复。
            if (prefs.timedFallbackEnabled) profileEngine?.startFallback()
        } else {
            engine.start()
        }
        // 唯一的时间驱动自愈入口：先去重再投，服务存活期间恒定每 5s 一次。
        handler.removeCallbacks(ensureScanRunnable)
        handler.postDelayed(ensureScanRunnable, ENSURE_INTERVAL_MS)
    }

    /**
     * 正式版只有已授权才启动识别循环；免费测试版 isLicensed 恒为 true。
     * 新增的自愈路径（onInterrupt 延迟重启 / 事件心跳 / 主界面 onResume 兜底）全部汇聚
     * 到这里，因此额外加一道息屏门禁，保证息屏 / 未授权时绝不硬启动；
     * 既有 setScreenOn() / stop() 语义不变。
     */
    private fun startVisualScanIfAllowed() {
        if ((ServerConfig.FREE_TEST_BUILD || licenseManager.isLicensed) && screenOn) {
            visualScanController?.start()
        } else {
            visualScanController?.stop()
        }
    }

    private fun onScreenState(on: Boolean) {
        screenOn = on
        visualScanController?.setScreenOn(on)
        if (on) {
            if (ServerConfig.FREE_TEST_BUILD) profileEngine?.startActionLoop()
            startVisualScanIfAllowed()
        } else {
            // 息屏时撤掉尚未执行的 onInterrupt 延迟自愈，避免亮屏前把循环拉起来。
            handler.removeCallbacks(restartScanRunnable)
            profileEngine?.stopActionLoop()
            visualScanController?.stop()
        }
        if (!ServerConfig.FREE_TEST_BUILD) engine.onScreenStateChanged(on)
    }

    /**
     * 限流心跳恢复：无障碍事件密集（notificationTimeout=100）时每 10s 最多检查一次。
     * 只在识别循环已停摆且门禁满足时重启；事件本身停报时心跳无效，所以必须与
     * onInterrupt 延迟自愈、控制器自身 watchdog 并用。
     */
    private fun maybeRecoverVisualScan() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastHeartbeatElapsed < HEARTBEAT_INTERVAL_MS) return
        lastHeartbeatElapsed = now
        val controller = visualScanController ?: return
        if (controller.isRunning) return
        if (!screenOn || !prefs.masterEnabled || prefs.paused) return
        if (!ServerConfig.FREE_TEST_BUILD && !licenseManager.isLicensed) return
        if (System.currentTimeMillis() - prefs.lastVisualAtMillis <= SCAN_STALL_THRESHOLD_MS) return
        startVisualScanIfAllowed()
    }

    /**
     * 时间驱动巡检的门禁：与事件心跳互补，但既不依赖无障碍事件，也不读
     * lastVisualAtMillis（不受系统时间回拨、手动自检与失败状态写入的影响）。
     * 只在循环确实停摆且授权 / 息屏 / 开关门禁全满足时汇聚到
     * startVisualScanIfAllowed()，不绕过任何授权门禁，也不放宽 shouldScan() 的 8 个条件。
     */
    private fun ensureScanIfNeeded() {
        val controller = visualScanController ?: return
        // ① 服务端权威保活：不依赖 MainActivity 生命周期与无障碍事件。
        // isLicensed 是缓存推导的 getter，offlineGraceUntil 只在 applyServerLicense 刷新；
        // 界面退到后台后 30min verify / 60s resume 节流都不再可靠，缓存一过期
        // shouldScan() 每帧的首个门禁 scanAllowed() 就持续拒绝（RC2 根因）。
        if (!ServerConfig.FREE_TEST_BUILD) requestLicenseRefresh(force = false)
        // ② 循环确实停摆时按原门禁重启（时间驱动，不依赖 ROM 回调）。
        if (!controller.isRunning) {
            if (screenOn && prefs.masterEnabled && !prefs.paused &&
                (ServerConfig.FREE_TEST_BUILD || licenseManager.isLicensed)
            ) {
                startVisualScanIfAllowed()
            }
            // 循环停摆且授权缓存已失效时，② 的门禁不会启动、③ 又不可达，
            // 只剩 ① 的 10min 保活；补一次服务端权威复核（沿用 30s gap），
            // 让下一个 5s 巡检就能按原门禁把循环拉起来。
            if (!ServerConfig.FREE_TEST_BUILD && !licenseManager.isLicensed) {
                requestLicenseRefresh(force = true)
            }
            return
        }
        // ③ running==true 但长期没有任何一帧完成识别：单调时钟判定，
        // 不读 lastVisualAtMillis（不受墙钟回拨 / 失败帧 applyStatus 刷新影响），
        // 也不依赖无障碍事件。此时不重启、不放宽任何门禁，只做一次服务端权威复核，
        // 让过期缓存重新由服务端刷新；若门禁是用户主动暂停/息屏，则直接跳过。
        if (ServerConfig.FREE_TEST_BUILD) return
        if (!screenOn || !prefs.masterEnabled || prefs.paused) return
        if (controller.stalledMillis() <= PROGRESS_STALL_MS) return
        // 只在「授权缓存本身已失效」时复核：其它门禁（防截屏 / 取点网格 / 冷却等）
        // 造成的无进展不是授权问题，不做无效网络请求，也不改任何门禁语义。
        if (licenseManager.isLicensed) return
        requestLicenseRefresh(force = true)
    }

    /**
     * 服务端权威的授权缓存保活：只调用既有 LicenseManager.refresh()，不新增任何放行口径。
     * 回调刻意忽略 —— 绝不经过 MainActivity.handleLicenseState()，避免瞬时网络失败把
     * prefs.masterEnabled 写死 false（正式版只有界面手动拨开关能复位）。
     *
     * 不会造成过期授权无限续期：每次都必须拿到服务端 verify 成功才会由
     * applyServerLicense 重算 graceUntil = min(now + 宽限小时, now + (expireAt - serverTime))；
     * 离线时缓存原样不动，isLocallyAllowed 仍用 /1000L 推算 estimatedServerNow 并
     * 同时要求 expireAt > estimatedServerNow 且 now <= offlineGraceUntil。
     * 也就是说只续「服务端认可的短期离线宽限」，绝不越过服务端到期时间。
     */
    private fun requestLicenseRefresh(force: Boolean) {
        if (ServerConfig.FREE_TEST_BUILD) return
        val now = SystemClock.elapsedRealtime()
        val gap = if (force) LICENSE_STALL_REFRESH_GAP_MS else LICENSE_KEEPALIVE_INTERVAL_MS
        if (now - lastLicenseRefreshElapsed < gap) return
        lastLicenseRefreshElapsed = now
        licenseManager.refresh(deviceId) { }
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
        if (ServerConfig.FREE_TEST_BUILD) {
            profileEngine?.startActionLoop()
            if (prefs.timedFallbackEnabled) profileEngine?.startFallback()
        }
        // 截屏能力只在服务真正连接后可用，故在此启动识别循环（正式版按授权门禁）。
        startVisualScanIfAllowed()
        // 悬浮窗权限已授予时自动恢复汽水音乐循环面板；服务内无权限直接跳过，
        // 绝不从 Service 弹出系统设置页。
        OverlayController.showIfPermitted(applicationContext)
        if (!ServerConfig.FREE_TEST_BUILD) {
            if (licenseManager.isLicensed) engine.start() else engine.stop()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val snapshot = collectWindowSnapshot()
        var observed = snapshot.topAppPackage
        // 窗口列表暂不可用时，退回窗口状态事件里的包名；桌面 / 系统界面事件一律忽略。
        if (observed.isEmpty() &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            val pkg = event.packageName?.toString().orEmpty()
            // 免费版不再要求命中四个内置包名：渠道包名不同 / 窗口被抢占都会让
            // 精确匹配失败，进而整个引擎不工作。只要是真实 App 界面就接受。
            if (isRealAppPackage(pkg)) observed = pkg
        }
        if (observed.isNotEmpty() && observed != prefs.foregroundPackage) {
            prefs.foregroundPackage = observed
            if (!ServerConfig.FREE_TEST_BUILD) engine.onForegroundChanged(observed)
        }
        // 两个分支共用诊断字段 + 窗口快照分发，实时识别卡的 ①–⑤ 行才能一直有数据。
        prefs.lastEventAtMillis = System.currentTimeMillis()
        prefs.lastEventPackage = observed
        prefs.lastEventTextCount = snapshot.texts.size
        prefs.lastEventSample = snapshot.texts.joinToString(" | ").take(80)
        prefs.lastEventWindowCount = snapshot.roots.size
        prefs.lastLowerTextCount = snapshot.lowerTexts.size
        prefs.lastLowerSample = snapshot.lowerTexts.joinToString(" | ").take(120)
        profileEngine?.onWindowSnapshot(observed, snapshot.lowerTexts, snapshot.roots)
        if (!ServerConfig.FREE_TEST_BUILD) {
            engine.onAccessibilityEvent(event, snapshot.texts, snapshot.roots, observed)
        }
        maybeRecoverVisualScan()
    }

    /**
     * 桌面 / 系统界面 / 输入法的窗口状态事件不代表用户正在看的视频 App。
     * 用它们更新前台会反复清空识别状态与计时基准。
     */
    private fun isRealAppPackage(pkg: String): Boolean {
        if (pkg.isEmpty() || pkg == packageName) return false
        if (pkg == "android" || pkg.startsWith("com.android.systemui")) return false
        if (pkg.startsWith("com.android.inputmethod") || pkg.contains("inputmethod")) return false
        if (pkg.contains("launcher")) return false
        return true
    }

    /** 四个固定 App 的包名集合；仅用于事件兜底时的快速判定。 */
    private fun isProfileOwnPackage(pkg: String): Boolean =
        AppProfiles.ALL.any { prefs.getProfilePackage(it.key) == pkg }

    /**
     * 遍历所有应用窗口收集文本，而不是只读 rootInActiveWindow。
     * 排除本 App 自身窗口（悬浮按钮 / 设置界面），避免自干扰。
     * 同时收集「屏幕下半部分」的文本，供短剧 / 漫剧只认视频下方的上滑提示。
     */
    private fun collectWindowSnapshot(): WindowSnapshot {
        val texts = ArrayList<String>()
        val lowerTexts = ArrayList<String>()
        val roots = ArrayList<AccessibilityNodeInfo>()
        val candidates = ArrayList<String>()
        try {
            val list = windows
            if (list != null) {
                for (w in list) {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val root = w.root ?: continue
                    val pkg = root.packageName?.toString().orEmpty()
                    // 桌面 / 系统 / 输入法窗口会排在最前并抢占 topAppPackage，
                    // 必须过滤掉，否则包名精确匹配必然失败。
                    if (!isRealAppPackage(pkg)) continue
                    candidates.add(pkg)
                    roots.add(root)
                    engine.collectTextsInto(root, texts)
                    collectLowerTextsInto(root, lowerTexts)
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
                    if (isRealAppPackage(pkg)) {
                        candidates.add(pkg)
                        roots.add(fallback)
                        engine.collectTextsInto(fallback, texts)
                        collectLowerTextsInto(fallback, lowerTexts)
                    }
                }
            } catch (e: Exception) {
                // 兜底也失败时保持空快照，引擎不会误滑。
            }
        }
        // 优先取命中四个固定 App 的包名，否则取第一个真实 App 包名。
        val topApp = candidates.firstOrNull { isProfileOwnPackage(it) }
            ?: candidates.firstOrNull().orEmpty()
        return WindowSnapshot(texts, lowerTexts, roots, topApp)
    }

    /** 只收集节点顶部位于屏幕下半区的文本，避免顶部标题 / 常驻按钮误触发。 */
    private fun collectLowerTextsInto(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        collectLowerTextsInternal(node, 0, IntArray(1), out)
    }

    private fun collectLowerTextsInternal(
        node: AccessibilityNodeInfo?,
        depth: Int,
        visited: IntArray,
        out: MutableList<String>
    ) {
        if (node == null || depth > 14 || visited[0] >= 800 || out.size >= 200) return
        visited[0]++
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val threshold = (resources.displayMetrics.heightPixels * AppProfiles.LOWER_AREA_RATIO).toInt()
        if (!bounds.isEmpty && bounds.top >= threshold) {
            val t = node.text?.toString().orEmpty()
            if (t.isNotEmpty()) out.add(t)
            val d = node.contentDescription?.toString().orEmpty()
            if (d.isNotEmpty() && d != t) out.add(d)
        }
        for (i in 0 until node.childCount) {
            collectLowerTextsInternal(node.getChild(i), depth + 1, visited, out)
        }
    }

    override fun onInterrupt() {
        engine.stop()
        profileEngine?.stopActionLoop()
        visualScanController?.stop()
        // 单向 stop() 是「每过几分钟失效」的根因：vivo 中断后不一定回调
        // onServiceConnected。延迟 1.5s 自行拉起，且仍经 startVisualScanIfAllowed
        // 的授权 / 息屏门禁；removeCallbacks 去重，多次中断只留一次重启。
        handler.removeCallbacks(restartScanRunnable)
        handler.postDelayed(restartScanRunnable, INTERRUPT_RESTART_DELAY_MS)
    }

    override fun onDestroy() {
        handler.removeCallbacks(restartScanRunnable)
        handler.removeCallbacks(ensureScanRunnable)
        engine.stop()
        profileEngine?.stopActionLoop()
        visualScanController?.shutdown()
        visualScanController = null
        activeVisualScanController = null
        OverlayController.hide(applicationContext)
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
        activeProfileEngine = null
        stopCallback = null
        testSwipeAction = null
        profileEngine = null
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    /* ---------------- GestureSink：四个固定 App 的手势能力 ---------------- */

    /** 派发前的统一门禁：总开关、暂停态、授权态都必须满足。 */
    private fun gestureAllowed(): Boolean =
        licenseManager.isLicensed && prefs.masterEnabled && !prefs.paused

    /**
     * 所有业务「上滑」的唯一出口（GestureSink.swipeUpCenter 与 ScrollEngine 的
     * ::performSwipe）。正式版用 synchronized + 单调时钟做跨引擎仲裁，与
     * VisualScanController.SWIPE_COOLDOWN_MS 对齐；被拒返回 false，让上游按既有
     * 失败复位语义重试。免费测试版直接放行，行为完全不变。
     */
    private fun trySwipe(source: String): Boolean {
        if (!gestureAllowed()) return false
        if (ServerConfig.FREE_TEST_BUILD) return dispatchSwipeGesture()
        return synchronized(upSwipeArbiter) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpSwipeAtMs < VisualScanController.SWIPE_COOLDOWN_MS) {
                Log.d("AutoScrollArbiter", "$source 上滑被仲裁拒绝（7 秒冷却内）")
                false
            } else {
                // 只有真正派发成功才占用时间线；失败时不占用，允许下一帧重试。
                // 若系统随后回调 onCancelled，dispatchPath 会释放本次占用的时间线
                // （用 GestureDescription 令牌限定为最近一次上滑），避免「排队成功、
                // 实际未执行」却死锁 7 秒。
                val ok = dispatchSwipeGesture()
                if (ok) lastUpSwipeAtMs = now
                ok
            }
        }
    }

    override fun swipeUpCenter(): Boolean = trySwipe("ProfileEngine/图像链路")

    override fun tap(x: Float, y: Float): Boolean {
        if (!gestureAllowed()) return false
        // StrokeDescription 需要有效轨迹；1 像素位移 + 60ms 会被系统识别为点击。
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        return dispatchPath(path, TAP_DURATION_MS)
    }

    override fun swipeAt(x: Float, y: Float, up: Boolean): Boolean {
        if (!gestureAllowed()) return false
        val height = resources.displayMetrics.heightPixels.toFloat()
        val span = height * 0.16f
        val fromY = (if (up) y + span else y - span).coerceIn(8f, height - 8f)
        val toY = (if (up) y - span else y + span).coerceIn(8f, height - 8f)
        val path = Path().apply {
            moveTo(x, fromY)
            lineTo(x, toY)
        }
        return dispatchPath(path, GESTURE_DURATION_MS)
    }

    /**
     * 派发手势并记录「真实」结果。
     *
     * dispatchGesture() 返回 true 只表示系统接受并排队，不表示手势作用到目标窗口；
     * 真正结果由 GestureResultCallback 异步给出。以前两个回调都是空的，于是
     * onCancelled 静默发生，上层却按 true 记成「已执行」并占用 7 秒仲裁时间线。
     * 这里把 已派发 / 已完成 / 被取消 / 派发被拒 四态落进 Prefs，并在上滑被取消时
     * 释放该时间线，让下一帧可以重试。
     *
     * @param releaseArbiterOnCancel 仅「上滑」传 true；tap / swipeAt 本就不占用该时间线。
     */
    private fun dispatchPath(
        path: Path,
        duration: Long,
        releaseArbiterOnCancel: Boolean = false
    ): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        if (releaseArbiterOnCancel) pendingUpSwipeGesture = gesture
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                super.onCompleted(gestureDescription)
                recordGestureResult(GESTURE_STATE_COMPLETED, gesture)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                super.onCancelled(gestureDescription)
                // 先释放再落盘：recordGestureResult 会清掉 pendingUpSwipeGesture 令牌。
                if (releaseArbiterOnCancel) releaseUpSwipeArbiter(gesture)
                recordGestureResult(GESTURE_STATE_CANCELLED, gesture)
            }
        }, handler)
        // lastGestureOk 是「派发返回值」，保持全量写不动（ProfileEngine 也写它）。
        // 下面三项四态诊断只针对上滑：tap / swipeAt 也走 dispatchPath，不能污染归因。
        prefs.lastGestureOk = ok
        if (releaseArbiterOnCancel) {
            prefs.lastGestureAtMillis = System.currentTimeMillis()
            prefs.lastGestureState = if (ok) GESTURE_STATE_DISPATCHED else GESTURE_STATE_REJECTED
            prefs.lastGesturePath = describeGesturePath(path)
        }
        if (!ok && releaseArbiterOnCancel && pendingUpSwipeGesture === gesture) {
            // 系统直接拒收，不会有回调；trySwipe 也不会写 lastUpSwipeAtMs，时间线本就空闲。
            pendingUpSwipeGesture = null
        }
        return ok
    }

    /** GestureResultCallback 的唯一落盘入口：把「排队成功」与「真正完成」区分开。 */
    private fun recordGestureResult(state: String, gesture: GestureDescription) {
        // 只认「最近一次上滑」：tap / swipeAt 的回调与迟到的旧回调一律不落盘，
        // 否则四态、时间与完成/取消计数都会被非上滑手势覆盖。
        if (pendingUpSwipeGesture !== gesture) return
        prefs.lastGestureState = state
        prefs.lastGestureAtMillis = System.currentTimeMillis()
        if (state == GESTURE_STATE_COMPLETED) {
            prefs.gestureCompletedCount = prefs.gestureCompletedCount + 1
        } else {
            prefs.gestureCancelledCount = prefs.gestureCancelledCount + 1
        }
        if (pendingUpSwipeGesture === gesture) pendingUpSwipeGesture = null
    }

    /**
     * 上滑被系统取消时释放跨引擎仲裁时间线。
     * 回调走 handler（主线程）异步到达时，trySwipe 早已按 dispatchGesture 的 true
     * 写入 lastUpSwipeAtMs；这里只对「最近一次上滑」回退，避免旧回调误清新时间线。
     */
    private fun releaseUpSwipeArbiter(gesture: GestureDescription) {
        if (ServerConfig.FREE_TEST_BUILD) return
        synchronized(upSwipeArbiter) {
            if (pendingUpSwipeGesture === gesture) {
                lastUpSwipeAtMs = -VisualScanController.SWIPE_COOLDOWN_MS
                Log.d("AutoScrollArbiter", "上滑手势被系统取消，释放 7 秒仲裁时间线，允许下一帧重试")
            }
        }
    }

    /** 记录本次手势的屏幕起止坐标，供核对轨迹是否被本 App 悬浮窗覆盖。 */
    private fun describeGesturePath(path: Path): String {
        return try {
            val measure = PathMeasure(path, false)
            val start = FloatArray(2)
            val end = FloatArray(2)
            measure.getPosTan(0f, start, null)
            measure.getPosTan(measure.length, end, null)
            "(${start[0].toInt()},${start[1].toInt()})->(${end[0].toInt()},${end[1].toInt()})"
        } catch (e: Exception) {
            "-"
        }
    }

    /** ScrollEngine 的 swipeAction 实现：统一走 [trySwipe] 仲裁。 */
    private fun performSwipe(): Boolean = trySwipe("ScrollEngine")

    /**
     * 只负责构造并派发上滑手势，不含业务门禁与仲裁。
     * 仅供正式版关闭的免费测试版「立即滑动一次」自检与 trySwipe 内部使用。
     */
    private fun dispatchSwipeGesture(): Boolean {
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()
        val path = Path().apply {
            moveTo(width / 2f, height * 0.75f)
            lineTo(width / 2f, height * 0.25f)
        }
        return dispatchPath(path, GESTURE_DURATION_MS, releaseArbiterOnCancel = true)
    }

    companion object {
        private const val GESTURE_DURATION_MS = 300L
        private const val TAP_DURATION_MS = 60L

        /** 手势执行层状态字面量：与 Prefs 默认值、界面 ④ 行文案保持一致。 */
        private const val GESTURE_STATE_DISPATCHED = "已派发"
        private const val GESTURE_STATE_COMPLETED = "已完成"
        private const val GESTURE_STATE_CANCELLED = "被取消"
        private const val GESTURE_STATE_REJECTED = "派发被拒"

        /** onInterrupt 后延迟自愈的等待时间：给系统重建无障碍连接留出窗口。 */
        private const val INTERRUPT_RESTART_DELAY_MS = 1500L
        /** 事件心跳的检查周期，短剧播放事件密集时限流到每 10s 最多一次。 */
        private const val HEARTBEAT_INTERVAL_MS = 10_000L
        /** 时间驱动自愈的巡检周期：stop() 后 ≤5s + START_DELAY 1.2s 内自动恢复。 */
        private const val ENSURE_INTERVAL_MS = 5000L
        /** 服务侧授权保活周期；与界面 30min verify 互补，且完全不依赖界面存活。 */
        private const val LICENSE_KEEPALIVE_INTERVAL_MS = 10L * 60L * 1000L
        /** 判定「循环在跑但无识别结果」的停滞阈值，取 7s 上滑冷却 + 若干扫描间隔以上。 */
        private const val PROGRESS_STALL_MS = 15_000L
        /** 停滞时强制复核授权的最小间隔，弱网下也不频繁打服务端。 */
        private const val LICENSE_STALL_REFRESH_GAP_MS = 30_000L
        /** 认定识别循环停滞的阈值，取 3 倍扫描间隔以上。 */
        private const val SCAN_STALL_THRESHOLD_MS = 3L * VisualScanController.SCAN_INTERVAL_MS

        /** 当前存活的服务实例，仅供主界面 onResume 的兜底重启入口使用。 */
        @Volatile
        private var activeInstance: AutoScrollAccessibilityService? = null

        /**
         * 主界面 onResume 的兜底：不依赖 60s 同步节流，也不等待网络授权回调，
         * 直接复用 startVisualScanIfAllowed() 的授权 / 息屏门禁重启识别循环。
         * 服务未启动时静默忽略；绝不使用 requestOnce()（它只是单帧，不重启循环）。
         */
        fun ensureScanRunning() {
            val svc = activeInstance ?: return
            svc.handler.removeCallbacks(svc.restartScanRunnable)
            svc.handler.post { svc.startVisualScanIfAllowed() }
        }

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

        /** 四个固定 App 的专属引擎，供界面启停汽水音乐动作循环。 */
        @Volatile
        private var activeProfileEngine: ProfileEngine? = null

        /** 图像识别调度器，供界面查询实现信息与发起一次自检。 */
        @Volatile
        private var activeVisualScanController: VisualScanController? = null

        /** 系统是否具备无障碍截屏能力（Android 11 / API 30 起）。 */
        fun isVisualSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

        /** 首屏展示的检测实现说明；服务未启动时给出可读占位文案。 */
        fun visualTemplateInfo(): String =
            activeVisualScanController?.detectorInfo ?: "服务启动后加载模板（408×56 提示条）"

        /** 首屏「立即识别一次」按钮：手动发起一帧截屏识别。 */
        fun requestVisualScan(): Boolean =
            activeVisualScanController?.requestOnce() ?: false

        /** 界面调整阈值后按当前 (App, 方向) 重新应用给对应检测器。 */
        fun applyVisualThreshold() {
            activeVisualScanController?.applyThreshold()
        }

        fun startActionLoop(): Boolean {
            val pe = activeProfileEngine ?: return false
            pe.startActionLoop()
            return pe.isActionLoopRunning()
        }

        fun stopActionLoop() {
            activeProfileEngine?.stopActionLoop()
        }

        fun isActionLoopRunning(): Boolean = activeProfileEngine?.isActionLoopRunning() ?: false

        fun startTimedFallback(): Boolean {
            activeProfileEngine?.startFallback() ?: return false
            return true
        }

        fun stopTimedFallback() {
            activeProfileEngine?.stopFallback()
        }

        fun isTimedFallbackRunning(): Boolean =
            activeProfileEngine?.isFallbackRunning() ?: false

        /**
         * 授权失效时由 MainActivity 主动调用的停止回调。
         * 服务未启动时为空，赋值与清空均与引擎生命周期一致。
         */
        @Volatile
        var stopCallback: (() -> Unit)? = null

        /** 免费测试版「立即滑动一次」自检入口；服务未真正连接时为 null。 */
        @Volatile
        var testSwipeAction: (() -> Boolean)? = null

        /** 正式版不暴露任何无门禁手势入口。 */
        fun requestTestSwipe(): Boolean =
            if (ServerConfig.FREE_TEST_BUILD) (testSwipeAction?.invoke() ?: false) else false

        /** 授权状态变化时由 MainActivity 调用；服务未启动时静默忽略。 */
        fun onLicenseChanged(licensed: Boolean) {
            if (ServerConfig.FREE_TEST_BUILD) {
                if (licensed) activeProfileEngine?.startActionLoop()
                else activeProfileEngine?.stopActionLoop()
            } else {
                activeEngine?.onLicenseChanged(licensed)
                // 授权失效立刻停识别循环，授权恢复立即重启（onHit 内还有第二道门禁）。
                if (licensed) activeVisualScanController?.start()
                else activeVisualScanController?.stop()
            }
        }
    }
}
