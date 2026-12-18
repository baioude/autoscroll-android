package com.autoscroll.app

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 屏幕截图 + 图像识别的调度器与判定状态机。
 *
 * 用固定间隔的独立循环驱动，而不是挂在无障碍事件上：短剧把提示条画成图片 /
 * 自绘文字时往往不会发 TYPE_WINDOW_CONTENT_CHANGED，只靠事件会漏检。
 *
 * 线程模型：takeScreenshot 的回调与像素计算都在单线程后台 Executor 上完成，
 * 只在需要派发手势、更新引擎状态时切回主线程 Handler。
 *
 * 状态机（原型 ALGO_SPEC.md §5）：连续 2 次命中才滑、释放阈值 0.64 滞回、
 * 滑动后 7 秒冷却期完全跳过取帧，防止同一提示条连滑或打断正片。
 */
class VisualScanController(
    private val service: AccessibilityService,
    private val prefs: Prefs,
    private val detector: VisualDetector?,
    private val mainHandler: Handler,
    private val onHit: (Float) -> Boolean,
    private val onMiss: () -> Unit,
    private val onPipelineChanged: (Boolean) -> Unit,
    /** 每帧复核的上游准入（授权态等）；默认放行以兼容其它调用点。 */
    private val scanAllowed: () -> Boolean = { true }
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val capturing = AtomicBoolean(false)
    @Volatile
    private var running = false

    /** 只读的循环运行态，供服务侧心跳判断是否已停摆；不提供任何绕过门禁的启动入口。 */
    val isRunning: Boolean
        get() = running

    /**
     * 最近一次 loop tick 的单调时刻，供自身 watchdog 判断调度链是否断掉。
     * start() 先写入起点，避免 START_DELAY 窗口被误判为停滞。
     */
    @Volatile
    private var lastLoopTick = 0L

    /** 当前在飞的那一帧的超时兜底 Runnable，stop()/shutdown() 统一清理。 */
    @Volatile
    private var pendingCaptureTimeout: Runnable? = null

    /**
     * 最近一次真正完成一帧识别的单调时刻。只用于「循环在跑但长期无进展」的诊断判定，
     * 不参与任何门禁、不写 prefs、不影响 capturing / 帧归属隔离。
     */
    @Volatile
    private var lastProgressElapsed = 0L

    /**
     * 只读：循环在跑时距最近一次完成识别已过去的毫秒数（单调时钟）。
     * 不读 lastVisualAtMillis，因此不受系统时间回拨与失败帧 applyStatus 刷新的影响。
     */
    fun stalledMillis(): Long =
        if (running) SystemClock.elapsedRealtime() - lastProgressElapsed else 0L

    // 用单调时钟，避免用户改系统时间 / NTP 校时导致节流停摆或突发连拍。
    private var lastScanElapsed = 0L
    private var lastSwipeElapsed = 0L
    private var consecutiveHits = 0
    private var latched = false
    private var blackFrameStreak = 0
    private var lowScoreStreak = 0
    // 必须与 ProfileEngine.visualPipelineAvailable 的初值 false 一致：
    // 否则首帧正常帧会被 postPipeline 的「值未变化就跳过」短路，
    // 引擎永远收不到 onPipelineChanged(true)，旧的文字判定默认仍在跑。
    private var pipelineOk = false
    private var screenOn = true

    /** 由界面开关控制；关闭时循环空转，不截屏。 */
    @Volatile
    var enabled: Boolean = true
    val isSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && detector?.isReady == true

    /** 给主界面显示的检测实现说明。 */
    val detectorInfo: String
        get() = detector?.templateInfo ?: "模板未加载"

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                lastLoopTick = SystemClock.elapsedRealtime()
                if (shouldScan()) performScan()
            } catch (e: Throwable) {
                // 单帧异常不能打断调度链；诊断只写文案，绝不写 lastVisualAtMillis。
                setStatusIfChanged("识别循环单帧异常：${e.javaClass.simpleName}")
            } finally {
                // 无论 shouldScan / performScan 是否抛异常，都把下一条 tick 接上。
                // running 可能在帧处理中被 stop() 改掉，此时不再投递。
                if (running) mainHandler.postDelayed(this, SCAN_INTERVAL_MS)
            }
        }
    }

    /**
     * 循环自身看门狗：约每 10s 自检一次，发现调度链断掉就重投 loop。
     * 严格去重 —— 先 removeCallbacks(loop) 再只 postDelayed 一次，绝不出现双 loop
     * 同时调度（双 loop 会让截屏频率翻倍并破坏 7 秒冷却语义）。
     */
    private val watchdog = object : Runnable {
        override fun run() {
            try {
                if (running && SystemClock.elapsedRealtime() - lastLoopTick > WATCHDOG_STALL_MS) {
                    setStatusIfChanged("识别循环调度链停滞，看门狗已重投")
                    mainHandler.removeCallbacks(loop)
                    mainHandler.postDelayed(loop, 0L)
                }
                // 最后一层兜底：stop() 撤掉本帧超时 Runnable 后，若 takeScreenshot 回调
                // 也被 ROM 丢失，capturing 会永久为 true、running 仍为 true、lastLoopTick
                // 每 tick 都新，外部三层自愈全部短路。用单调时钟 lastScanElapsed 判定，
                // 超过 CAPTURE_TIMEOUT_MS 仍未复位就强制放下一帧进来（不写 lastVisualAtMillis）。
                if (running && capturing.get() &&
                    SystemClock.elapsedRealtime() - lastScanElapsed > CAPTURE_TIMEOUT_MS
                ) {
                    if (capturing.compareAndSet(true, false)) {
                        setStatusIfChanged("截屏回调超时未返回，看门狗已复位等待下一帧")
                        pendingCaptureTimeout?.let { mainHandler.removeCallbacks(it) }
                        pendingCaptureTimeout = null
                    }
                }
            } finally {
                if (running) mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    /** 只在文案变化时落盘；绝不写 lastVisualAtMillis，避免污染 ⑥ 行 vAgo 语义。 */
    private fun setStatusIfChanged(text: String) {
        if (prefs.lastVisualStatus != text) prefs.lastVisualStatus = text
    }

    fun start() {
        if (running) return
        running = true
        mainHandler.removeCallbacks(loop)
        mainHandler.removeCallbacks(watchdog)
        pendingCaptureTimeout?.let { mainHandler.removeCallbacks(it) }
        pendingCaptureTimeout = null
        // 只在 running==false 时进入，此时不应存在合法的在飞帧；无条件复位，
        // 避免 stop() 撤掉超时兜底又丢失回调后带着 capturing=true 重新起步。
        capturing.set(false)
        lastLoopTick = SystemClock.elapsedRealtime()
        lastProgressElapsed = lastLoopTick
        mainHandler.postDelayed(loop, START_DELAY_MS)
        mainHandler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
        setStatusIfChanged("识别循环已启动")
    }

    fun stop() {
        running = false
        mainHandler.removeCallbacks(loop)
        mainHandler.removeCallbacks(watchdog)
        pendingCaptureTimeout?.let { mainHandler.removeCallbacks(it) }
        pendingCaptureTimeout = null
        // 停循环时不允许有合法的在飞帧：撤掉超时兜底后若该帧回调被 ROM 丢失，
        // capturing 会永久为 true，重启后每帧 CAS 都失败。迟到回调由归属判断丢弃。
        capturing.set(false)
        // 服务重启 / 息屏后不残留旧的状态机，避免下一条提示一直被 latched 挡住。
        consecutiveHits = 0
        latched = false
        blackFrameStreak = 0
        lowScoreStreak = 0
        setStatusIfChanged("识别循环已停止")
    }

    /** 当前方向：与 ZnccTemplateDetector.specFor 共用的「宽 > 高」口径。 */
    private fun currentOrientation(): String {
        val metrics = service.resources.displayMetrics
        return Prefs.orientationOfScreen(metrics.widthPixels, metrics.heightPixels)
    }

    /**
     * 按 (当前生效 App, 指定方向) 读取阈值，只写给该方向的检测器。
     * 不再读写全局 visualThresholdPermille；detector 仍是唯一判定点。
     */
    private fun applyThresholdFor(orientation: String) {
        val det = detector ?: return
        val key = prefs.activeDramaThresholdKey()
        val permille = prefs.getProfileThreshold(key, orientation)
        det.setThresholdForOrientation(orientation, permille / 1000f)
    }

    /** 界面改动阈值后立即作用于下一帧；按当前 (App, 方向) 重新应用。 */
    fun applyThreshold() {
        applyThresholdFor(currentOrientation())
    }

    /**
     * 真实屏幕方向（权威）：resources.configuration.orientation 为语义权威，
     * displayMetrics 宽高关系作为 ORIENTATION_UNDEFINED / SQUARE 时的几何兜底。
     * 本 App 未在 Manifest 声明 screenOrientation，Service 的应用 Context 配置会随系统旋转刷新。
     */
    private fun isRealLandscape(): Boolean {
        val res = service.resources
        return when (res.configuration.orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> true
            Configuration.ORIENTATION_PORTRAIT -> false
            else -> res.displayMetrics.widthPixels > res.displayMetrics.heightPixels
        }
    }

    /** Display.getRotation()：画面相对自然方向已旋转的角度，只用于确定纠偏角度的符号。 */
    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = try {
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
    } catch (e: Throwable) {
        Surface.ROTATION_0
    }

    /**
     * 把截屏位图纠偏到真实方向所需的角度；0f 表示无需旋转。
     *
     * 只在「位图宽高关系 != 真实屏幕方向」时纠偏（±90° 交换宽高），保证最小不变量：
     * 交给 [ZnccTemplateDetector.specFor] 的位图宽高关系 == 真实屏幕方向。
     * takeScreenshot 已返回当前方向位图的设备恒返回 0f，行为完全不变（无回归面）。
     *
     * 符号依据 Display.getRotation() 的官方定义：返回「画面相对自然方向已旋转的角度」。
     * 未按当前旋转生成的 OEM 缓冲区里画面已按该角度偏转，纠偏需反向旋转：
     * ROTATION_90（画面已 +90°）→ -90°，ROTATION_270（画面已 -90°）→ +90°。
     * 0/180 或取不到时用 +90° 兜底：±90° 同样交换宽高，先保证不变量成立。
     */
    private fun alignmentDegrees(bitmapWidth: Int, bitmapHeight: Int): Float {
        // 方形缓冲区旋转后仍是方形，无法纠正宽高关系，直接跳过以免白做一次大位图拷贝。
        if (bitmapWidth == bitmapHeight) return 0f
        val bitmapLandscape = bitmapWidth > bitmapHeight
        if (bitmapLandscape == isRealLandscape()) return 0f
        return when (displayRotation()) {
            Surface.ROTATION_90 -> -90f
            Surface.ROTATION_270 -> 90f
            else -> 90f
        }
    }

    /**
     * 需要纠偏时返回旋转后的新 Bitmap；无需纠偏返回 null。
     * 仅 ±90°，filter=false 使旋转成为纯像素置换，不改变标定管线的像素分布。
     * 只在 takeScreenshot 的 executor 回调线程调用，不做主线程重活。
     */
    private fun alignBitmapToRealOrientation(src: Bitmap): Bitmap? {
        val degrees = alignmentDegrees(src.width, src.height)
        if (degrees == 0f) return null
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, false)
        return if (rotated === src) null else rotated
    }

    fun setScreenOn(on: Boolean) {
        screenOn = on
        if (!on) blackFrameStreak = 0
    }

    /** 界面「立即识别一次」：延迟执行，给用户时间切回短剧画面；结果写入诊断卡。 */
    fun requestOnce(delayMillis: Long = ONCE_DELAY_MS): Boolean {
        // 全局取点网格显示时不发起截屏，避免全屏网格污染识别帧与 ⑥ 行诊断。
        if (prefs.pickModeActive) {
            prefs.lastVisualStatus = "屏幕取点网格显示中，暂不截屏"
            prefs.lastVisualAtMillis = System.currentTimeMillis()
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            prefs.lastVisualStatus = "系统版本低于 Android 11，不支持截屏"
            prefs.lastVisualAtMillis = System.currentTimeMillis()
            return false
        }
        if (detector == null || !detector.isReady) {
            prefs.lastVisualStatus = "图像模板未就绪"
            prefs.lastVisualAtMillis = System.currentTimeMillis()
            return false
        }
        mainHandler.postDelayed({ performScan(force = true) }, delayMillis)
        return true
    }

    private fun shouldScan(): Boolean {
        // 只在文案变化时写诊断，避免 1.8s 一次的高频 SharedPreferences 落盘；
        // 绝不写 lastVisualAtMillis，⑥ 行的 vAgo 仍只代表「最近一次完成识别」。
        // 下面 8 个分支的门禁条件本身与改动前完全一致，只新增可读文案。
        // 授权到期是时间推导出来的（不抛事件），每帧复核一次，避免循环空转截屏。
        if (!scanAllowed()) {
            setStatusIfChanged("循环在跑但授权门禁拒绝")
            return false
        }
        // 设点模式下不取帧：网格会被合成进截屏，污染 ZNCC / ctxGateT 暗背景门控。
        if (prefs.pickModeActive) {
            setStatusIfChanged("取点网格显示中，暂不截屏")
            return false
        }
        if (!isSupported || !enabled || !screenOn) {
            setStatusIfChanged("截屏能力/开关/息屏未就绪")
            return false
        }
        if (!prefs.visualDetectEnabled || !prefs.masterEnabled || prefs.paused) {
            setStatusIfChanged("总开关关 / 暂停 / 图像识别开关关")
            return false
        }
        val dramaOn = prefs.isProfileEnabled(AppProfiles.KEY_HONGGUO_DRAMA) ||
            prefs.isProfileEnabled(AppProfiles.KEY_HONGGUO_COMIC)
        if (!dramaOn) {
            setStatusIfChanged("短剧组未启用")
            return false
        }
        if (!isRealForeground(prefs.foregroundPackage)) {
            setStatusIfChanged("前台包名非真实 App")
            return false
        }
        // 滑动后冷却期完全跳过取帧：省电，也避免滑后立即又命中残留帧。
        if (SystemClock.elapsedRealtime() - lastSwipeElapsed < SWIPE_COOLDOWN_MS) {
            setStatusIfChanged("滑动冷却中")
            return false
        }
        if (SystemClock.elapsedRealtime() - lastScanElapsed < SCAN_INTERVAL_MS) {
            setStatusIfChanged("扫描间隔未到")
            return false
        }
        return true
    }

    /**
     * 只排除桌面 / 系统 / 输入法 / 本 App 自身；不做包名精确匹配。
     * 1.5.0 的教训：渠道包名与窗口抢占会让精确匹配必然失配，进而一次都不工作。
     */
    private fun isRealForeground(pkg: String): Boolean {
        if (pkg.isEmpty() || pkg == service.packageName) return false
        if (pkg == "android" || pkg.startsWith("com.android.systemui")) return false
        if (pkg.startsWith("com.android.inputmethod") || pkg.contains("inputmethod")) return false
        if (pkg.contains("launcher")) return false
        return true
    }

    private fun performScan(force: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            applyStatus("系统版本低于 Android 11，不支持截屏", pipelineOk = false)
            return
        }
        val det = detector
        if (det == null || !det.isReady) {
            applyStatus("图像模板未就绪", pipelineOk = false)
            return
        }
        // 并发保护对所有路径生效（含界面手动自检）：同一时刻只允许一帧在飞。
        if (!capturing.compareAndSet(false, true)) return
        lastScanElapsed = SystemClock.elapsedRealtime()
        // 每帧按当前 (App, 方向) 重新同步界面阈值，用户改完立刻生效，无需重启服务。
        // 不使用全局 visualThresholdPermille，也不广播同一个值给两套检测器。
        applyThresholdFor(currentOrientation())
        // takeScreenshot 的回调在某些 ROM 上可能永远不来回（服务被中断 / 系统截屏卡死），
        // 会让 capturing 永久为 true、running 却仍为 true、后续每帧都在上面的 CAS 直接 return。
        // 每帧独立一个兜底 Runnable，只复位自己这一帧，不与相邻帧互相误伤。
        val captureTimeout = object : Runnable {
            override fun run() {
                // 归属判断必须先于任何复位动作：只处理仍属于当前帧的超时，
                // 绝不能复位下一帧的 capturing / 清掉下一帧的槽位。
                if (pendingCaptureTimeout !== this) return
                // 只有确实还卡在「未回调」时才复位；三条既有复位路径已处理时为 no-op。
                if (capturing.compareAndSet(true, false)) {
                    // 只写文案，绝不写 lastVisualAtMillis，免得 ⑥ 行 vAgo 假显示「0 秒前」
                    // 并把心跳停滞判据再压后 ≥5.4s。
                    setStatusIfChanged("截屏回调超时未返回，已复位等待下一帧")
                }
                mainHandler.removeCallbacks(this)
                if (pendingCaptureTimeout === this) pendingCaptureTimeout = null
            }
        }
        pendingCaptureTimeout = captureTimeout
        mainHandler.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
        captureFrame(det, captureTimeout)
    }

    /**
     * 截帧完成（成功 / 失败 / 发起异常）的统一复位：与 5s 超时兜底幂等。
     * 运行在 takeScreenshot 的 executor 线程或主线程，Handler.removeCallbacks 均线程安全。
     */
    private fun finishCapture(captureTimeout: Runnable) {
        // 归属判断必须先于任何复位动作：帧 A 的迟到回调不得清掉帧 B 的 capturing
        // （否则 C 与 B 同时在飞），也不得移除 B 的超时 Runnable / 清空 B 的槽位。
        if (pendingCaptureTimeout !== captureTimeout) return
        capturing.set(false)
        mainHandler.removeCallbacks(captureTimeout)
        pendingCaptureTimeout = null
    }

    /**
     * API 30+ 截屏入口。ScreenshotResult / HardwareBuffer 只出现在这个带注解的
     * 方法体（含其中的匿名回调）内，minSdk 24 的低版本不会加载这些类。
     */
    @TargetApi(Build.VERSION_CODES.R)
    @SuppressLint("NewApi")
    private fun captureFrame(det: VisualDetector, captureTimeout: Runnable) {
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        // 迟到帧（超时已复位 / stop() 后 / 下一帧已在飞）不得参与判定：
                        // 它拿的是陈旧画面，可能据此派发手势；只回收缓冲区后直接返回。
                        if (pendingCaptureTimeout !== captureTimeout) {
                            try {
                                result.hardwareBuffer.close()
                            } catch (ignored: Throwable) {
                            }
                            return
                        }
                        var hwBmp: Bitmap? = null
                        var swBmp: Bitmap? = null
                        var alignedBmp: Bitmap? = null
                        try {
                            val buffer: HardwareBuffer = result.hardwareBuffer
                            hwBmp = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                            val source: Bitmap? = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                            swBmp = source
                            val res = if (source != null) {
                                // 以真实屏幕方向为权威：位图宽高关系不符时旋到一致（仅 ±90°），
                                // 让 specFor 在不动的前提下自然选中正确的 spec / 模板集 / ROI。
                                alignedBmp = alignBitmapToRealOrientation(source)
                                val frame: Bitmap = alignedBmp ?: source
                                applyThresholdFor(
                                    Prefs.orientationOfScreen(frame.width, frame.height)
                                )
                                det.detect(frame)
                            } else {
                                DetectionResult(false, 0f, 0, 0, "截屏位图转换失败")
                            }
                            onFrame(res)
                        } catch (e: Throwable) {
                            applyStatus("截屏处理异常：${e.javaClass.simpleName}", pipelineOk = false)
                        } finally {
                            hwBmp?.recycle()
                            swBmp?.recycle()
                            alignedBmp?.recycle()
                            try {
                                result.hardwareBuffer.close()
                            } catch (ignored: Throwable) {
                            }
                            finishCapture(captureTimeout)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        finishCapture(captureTimeout)
                        when (errorCode) {
                            ERR_SECURE_WINDOW -> {
                                blackFrameStreak = BLACK_FRAMES_TO_DEGRADE
                                applyStatus(
                                    "当前页面启用了防截屏保护（FLAG_SECURE），已切回文字判定 / 定时兜底",
                                    pipelineOk = false
                                )
                            }
                            ERR_NO_ACCESS -> applyStatus(
                                "无障碍服务缺少截屏能力：请关闭再重新开启无障碍服务",
                                pipelineOk = false
                            )
                            ERR_INTERVAL_SHORT ->
                                lastScanElapsed = SystemClock.elapsedRealtime()
                            else -> applyStatus("截屏失败（错误码 $errorCode）", pipelineOk = false)
                        }
                    }
                }
            )
        } catch (e: Throwable) {
            finishCapture(captureTimeout)
            applyStatus("无法发起截屏：${e.javaClass.simpleName}", pipelineOk = false)
        }
    }

    /** 单帧结果 → 诊断 + 状态机。运行在后台 Executor 线程。 */
    private fun onFrame(res: DetectionResult) {
        lastProgressElapsed = SystemClock.elapsedRealtime()
        prefs.lastVisualScorePermille = (res.score * 1000).toInt().coerceIn(0, 1000)
        prefs.lastVisualHit = res.hit
        prefs.lastVisualAtMillis = System.currentTimeMillis()
        prefs.visualScanCount = prefs.visualScanCount + 1
        prefs.lastVisualScale = res.scale
        // 方向自适应 ROI 诊断：横屏排障时能一眼看出方向 / ROI / 模板集 / 门控是否对上。
        prefs.lastVisualOrientation = res.orientation
        prefs.lastVisualRoi = res.roi
        prefs.lastVisualTemplateSet = res.templateSet
        prefs.lastVisualGatePassed = res.gatePassed
        prefs.lastVisualGateTotal = res.gateTotal

        if (res.nearlyBlack) {
            blackFrameStreak++
            if (blackFrameStreak >= BLACK_FRAMES_TO_DEGRADE) {
                prefs.lastVisualStatus =
                    "截图连续全黑：可能防截屏 / 息屏，已切回文字判定 / 定时兜底"
                postPipeline(false)
            } else {
                prefs.lastVisualStatus = "截图近乎全黑（${blackFrameStreak}/3 帧确认中）"
            }
            return
        }
        blackFrameStreak = 0
        // 门控全拒 / ROI 内无候选窗口时 scale=-1，旧逻辑只显示「相似度 0%」，
        // 现在把 reason 与方向 / ROI / 模板集直接摆到 ⑥ 行，避免诊断静默。
        val gateRejected = res.scale < 0f && res.gatePassed == 0
        prefs.lastVisualStatus = if (gateRejected) {
            "${res.reason}｜门控/ROI 拒绝，请检查方向与模板集：" +
                "${res.orientation.ifEmpty { "?" }} / ${res.templateSet.ifEmpty { "?" }} / ${res.roi.ifEmpty { "?" }}"
        } else res.reason
        postPipeline(true)

        // 可观测信号：画面里有黑横幅候选窗口（scale>=0 表示门控通过），分数却长期
        // 落在阈值下方 —— 真机上阈值偏高时会「永不滑动且无任何异常」。
        // 这时直接给出可执行的调阈值建议，而不是让用户以为功能坏了。
        if (gateRejected) {
            lowScoreStreak = 0
        } else if (!res.hit && res.scale >= 0f && res.score >= LOW_SCORE_HINT) {
            lowScoreStreak++
            if (lowScoreStreak >= LOW_SCORE_FRAMES) {
                val suggest = ((res.score - 0.05f) * 100).toInt().coerceIn(40, 95)
                prefs.lastVisualStatus =
                    "疑似提示条但相似度不足（${(res.score * 100).toInt()}% < " +
                        "阈值 ${(detector?.hitThreshold?.times(100))?.toInt()}%）：建议把灵敏度调到 $suggest%"
            }
        } else {
            lowScoreStreak = 0
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastSwipeElapsed < SWIPE_COOLDOWN_MS) return

        // detector 是唯一判定点：阈值只从 VisualDetector 一处读取，避免真机标定时
        // 出现「界面调了阈值但状态机没跟着变」的阈值来源分裂。
        if (res.hit) {
            consecutiveHits++
            if (consecutiveHits >= CONSECUTIVE_HITS && !latched) {
                consecutiveHits = 0
                val score = res.score
                // 手势派发仍在主线程完成，用 CountDownLatch 把 Boolean 结果同步回
                // executor 线程；据实写真状态，失败时立刻复位以便下一帧重试。
                val ok = dispatchHit(score)
                if (ok) {
                    latched = true
                    lastSwipeElapsed = now
                    prefs.lastVisualStatus = "连续 ${CONSECUTIVE_HITS} 次命中，已触发上滑（相似度 ${(score * 100).toInt()}%）"
                } else {
                    latched = false
                    consecutiveHits = 0
                    lastSwipeElapsed = 0
                    prefs.lastVisualStatus =
                        "连续 ${CONSECUTIVE_HITS} 次命中但手势派发失败，等待重试（相似度 ${(score * 100).toInt()}%）"
                }
            } else {
                prefs.lastVisualStatus = "命中 ${consecutiveHits}/2 次，等待确认（相似度 ${(res.score * 100).toInt()}%）"
            }
        } else if (res.released) {
            // 滞回：分数跌破由 detector 派生的释放阈值才解锁，避免阈值附近抖动。
            // 释放线不在此处硬编码，真机标定改 detector 阈值时不会分裂。
            consecutiveHits = 0
            latched = false
            mainHandler.post { onMiss() }
        } else {
            prefs.lastVisualStatus = "未达命中阈值（相似度 ${(res.score * 100).toInt()}%）"
        }
    }

    /** 主线程派发手势，并把 onHit 的成败同步回本 executor 线程（超时按失败处理）。 */
    private fun dispatchHit(score: Float): Boolean {
        val result = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                result.set(onHit(score))
            } finally {
                latch.countDown()
            }
        }
        return try {
            if (latch.await(HIT_CALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) result.get()
            else false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun postPipeline(ok: Boolean) {
        if (pipelineOk == ok) return
        pipelineOk = ok
        mainHandler.post { onPipelineChanged(ok) }
    }

    private fun applyStatus(status: String, pipelineOk: Boolean) {
        prefs.lastVisualAtMillis = System.currentTimeMillis()
        prefs.lastVisualStatus = status
        postPipeline(pipelineOk)
    }

    fun shutdown() {
        stop()
        // stop() 已复位 capturing 并清理 loop / watchdog / 当前帧超时兜底，
        // 这里再显式清一次保证幂等。
        capturing.set(false)
        mainHandler.removeCallbacks(watchdog)
        pendingCaptureTimeout?.let { mainHandler.removeCallbacks(it) }
        pendingCaptureTimeout = null
        executor.shutdownNow()
        detector?.close()
    }

    companion object {
        const val SCAN_INTERVAL_MS = 1800L
        private const val START_DELAY_MS = 1200L
        const val ONCE_DELAY_MS = 3000L

        /** 自身看门狗自检周期与停滞阈值；阈值取 3 倍扫描间隔以上，避开正常抖动。 */
        private const val WATCHDOG_INTERVAL_MS = 10_000L
        private const val WATCHDOG_STALL_MS = 3L * SCAN_INTERVAL_MS
        /** takeScreenshot 无任何回调时的 capturing 复位超时。 */
        private const val CAPTURE_TIMEOUT_MS = 5_000L

        private const val CONSECUTIVE_HITS = 2
        /** 上滑冷却的唯一真值来源；服务侧 trySwipe 的跨引擎仲裁与它对齐。 */
        const val SWIPE_COOLDOWN_MS = 7000L
        private const val BLACK_FRAMES_TO_DEGRADE = 3
        private const val LOW_SCORE_HINT = 0.45f
        private const val LOW_SCORE_FRAMES = 2
        private const val HIT_CALLBACK_TIMEOUT_MS = 2000L

        // 用字面量，避免低版本引用 API 34 才有的常量。
        private const val ERR_INTERVAL_SHORT = 3
        private const val ERR_NO_ACCESS = 2
        private const val ERR_SECURE_WINDOW = 6
    }
}
