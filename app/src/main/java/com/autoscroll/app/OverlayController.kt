package com.autoscroll.app

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * 汽水音乐循环的悬浮小面板。
 *
 * 在原有「单个可拖动 TextView 切暂停」的悬浮窗基础设施上扩展：
 * 「启动循环 / 停止循环」调 [AutoScrollAccessibilityService] 的伴生静态入口、
 * 「暂停 / 继续」沿用 prefs.paused、「收起」调 [hide]，状态行显示循环态与前台包名。
 * 面板不改变动作序列 JSON，也不接入定时兜底 / 全局定时滑动。
 * 需要用户手动授予系统悬浮窗权限；服务内调用一律走 [showIfPermitted]。
 */
object OverlayController {

    private const val STATUS_REFRESH_MS = 1000L
    private const val PANEL_WIDTH_RATIO = 0.45f

    private val handler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var prefs: Prefs? = null
    private var loopButton: Button? = null
    private var pauseButton: Button? = null
    private var statusText: TextView? = null

    /** show() 因无权限跳系统设置页时置位，供 MainActivity.onResume 授权回来后自动显示。 */
    @Volatile
    private var permissionRequestPending = false

    /** 悬浮面板当前是否显示。 */
    fun isShowing(): Boolean = overlayView != null

    /** 记录「已经请求过悬浮窗授权」，供授权页返回后自动显示。 */
    fun markPermissionRequested() {
        permissionRequestPending = true
    }

    /** 取并消费一次「授权页刚回来」标记；未授权时不消费，后续回来仍可生效。 */
    fun consumePermissionRequest(): Boolean {
        if (!permissionRequestPending) return false
        permissionRequestPending = false
        return true
    }

    private val statusRefresh = object : Runnable {
        override fun run() {
            if (!isShowing()) return
            updatePanel()
            handler.postDelayed(this, STATUS_REFRESH_MS)
        }
    }

    /**
     * 显示悬浮面板。
     * 若未授予悬浮窗权限，则跳转到系统授权页面；授权后由 [consumePermissionRequest]
     * 在 MainActivity.onResume 自动补一次 [showIfPermitted]，无需用户再点一次。
     */
    fun show(context: Context) {
        val appContext = context.applicationContext
        // 与需求 B 一致：任何时刻最多一个悬浮窗；要显示蓝色面板就先收起取点网格
        // （hide 内部会经 showIfPermitted 把面板恢复出来，不破坏需求 A 的汽水组门禁）。
        if (GridOverlayController.isShowing()) {
            GridOverlayController.hide(appContext)
            return
        }
        prefs = Prefs(appContext)

        if (!Settings.canDrawOverlays(appContext)) {
            markPermissionRequested()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${appContext.packageName}")
            )
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
            return
        }
        if (overlayView != null) {
            updatePanel()
            return
        }

        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val params = buildLayoutParams()
        // 面板宽度不超过屏宽 45%；默认停靠 (x=24, y=240) 位于竖屏底部 ROI
        // (y .85~1.00) 与横屏右上角 ROI (y .00~.20 / x .55~.90) 之外。
        params.width = (appContext.resources.displayMetrics.widthPixels * PANEL_WIDTH_RATIO).toInt()

        val title = TextView(appContext).apply {
            text = "汽水音乐循环（拖动移动）"
            textSize = 11f
            setTextColor(0xFFFFFFFF.toInt())
        }

        val loop = Button(appContext).apply { textSize = 12f }
        val pause = Button(appContext).apply { textSize = 12f }
        val collapse = Button(appContext).apply {
            text = "收起"
            textSize = 12f
        }
        // 需求 B：唤起 / 收起全局悬浮「屏幕取点网格」，不跳回 App。
        val pick = Button(appContext).apply {
            text = "＋ 屏幕取点"
            textSize = 12f
        }
        val row = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        row.addView(pause, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(collapse, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val status = TextView(appContext).apply {
            textSize = 10f
            setTextColor(0xFFFFFFFF.toInt())
        }

        val panel = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE62E5A88.toInt())
            setPadding(14, 10, 14, 10)
        }
        panel.addView(title, fullWidth())
        panel.addView(loop, fullWidth())
        panel.addView(row, fullWidth())
        panel.addView(pick, fullWidth())
        panel.addView(status, fullWidth())

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        // 拖动监听器挂在面板根布局：点击事件由子按钮各自处理，根布局只在
        // 空白区域收到触摸，保证「暂停 / 继续」等按钮不会被拖动手势吞掉。
        panel.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    try {
                        wm.updateViewLayout(view, params)
                    } catch (e: IllegalArgumentException) {
                        // 视图已被移除时忽略
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val moved = abs(event.rawX - initialTouchX) > 8 ||
                        abs(event.rawY - initialTouchY) > 8
                    if (!moved) updatePanel()
                    true
                }
                else -> false
            }
        }

        loop.setOnClickListener {
            if (AutoScrollAccessibilityService.isActionLoopRunning()) {
                AutoScrollAccessibilityService.stopActionLoop()
            } else {
                val ok = AutoScrollAccessibilityService.startActionLoop()
                if (!ok) {
                    Toast.makeText(
                        appContext,
                        "未能启动循环：请确认无障碍服务已连接，且已配置汽水音乐动作序列",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            updatePanel()
        }
        pause.setOnClickListener {
            currentPrefs()?.let { it.paused = !it.paused }
            updatePanel()
        }
        collapse.setOnClickListener { hide(appContext) }
        pick.setOnClickListener { GridOverlayController.toggle(appContext) }

        try {
            wm.addView(panel, params)
        } catch (e: Exception) {
            // 权限被系统回收等异常情况下直接退出，避免崩溃
            return
        }

        windowManager = wm
        overlayView = panel
        layoutParams = params
        loopButton = loop
        pauseButton = pause
        statusText = status
        updatePanel()
        handler.removeCallbacks(statusRefresh)
        handler.postDelayed(statusRefresh, STATUS_REFRESH_MS)
    }

    /** 服务内调用：无权限时静默跳过，绝不从 Service 启动系统设置页。 */
    fun showIfPermitted(context: Context) {
        val appContext = context.applicationContext
        if (!Settings.canDrawOverlays(appContext)) return
        // 模式互斥：切到短剧组后汽水组已关，服务重连 / 悬浮窗授权页返回时
        // 不得把汽水面板重新挂出来，避免两套悬浮窗同时存在。
        if (!Prefs(appContext).isProfileEnabled(AppProfiles.KEY_QISHUI)) return
        // 取点网格显示中也不得把面板挂到它上面；退出网格时由 hide() 自行恢复。
        if (GridOverlayController.isShowing()) return
        show(context)
    }

    /** 隐藏悬浮面板。 */
    fun hide(context: Context) {
        handler.removeCallbacks(statusRefresh)
        val view = overlayView ?: return
        val wm = windowManager ?: return
        try {
            wm.removeView(view)
        } catch (e: IllegalArgumentException) {
            // 视图已被系统移除时忽略
        }
        overlayView = null
        windowManager = null
        layoutParams = null
        loopButton = null
        pauseButton = null
        statusText = null
    }

    /** 显示或隐藏悬浮面板。 */
    fun toggle(context: Context) {
        if (isShowing()) hide(context) else show(context)
    }

    /** 刷新按钮文字与状态行，使面板与通知栏 / 循环状态保持一致。 */
    private fun updatePanel() {
        updateButtonText()
        updateStatusText()
    }

    /** 刷新「启动循环 / 停止循环」与「暂停 / 继续」两个按钮的文案。 */
    private fun updateButtonText() {
        loopButton?.text = if (AutoScrollAccessibilityService.isActionLoopRunning()) {
            "停止循环"
        } else {
            "启动循环"
        }
        pauseButton?.text = if (currentPrefs()?.paused == true) "继续" else "暂停"
    }

    /**
     * 状态行：循环是否运行、暂停态、当前前台包名；未启用汽水音乐或没有动作序列时
     * 明确提示去 App 里配置，避免点「启动循环」后静默失败。
     */
    private fun updateStatusText() {
        val view = statusText ?: return
        val p = currentPrefs() ?: return
        val running = AutoScrollAccessibilityService.isActionLoopRunning()
        val fg = p.foregroundPackage.ifEmpty { "-" }
        val configured = p.isProfileEnabled(AppProfiles.KEY_QISHUI) && p.timedActionsJson.isNotBlank()
        val hint = if (configured) "" else "\n请先在自动滑动助手里配置汽水音乐动作序列"
        val markerCount = ActionModels.decodeMarkers(p.markersJson).size
        view.text = "循环：${if (running) "运行中" else "已停止"} ｜ " +
            "暂停：${if (p.paused) "是" else "否"} ｜ 前台：$fg ｜ 已保存标记点：$markerCount 个$hint"
    }

    private fun currentPrefs(): Prefs? = prefs

    private fun fullWidth(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )

    /** 构造悬浮窗布局参数，兼容 Android 8.0 前后的窗口类型。 */
    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 240
        }
    }
}
