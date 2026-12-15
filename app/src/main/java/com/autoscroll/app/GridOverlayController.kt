package com.autoscroll.app

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 全局悬浮「屏幕取点网格」控制器。
 *
 * 目的：把 App 内 [MarkerPickerDialog] 的 10% 网格搬到汽水音乐等任意画面之上，
 * 由左侧蓝色悬浮面板的「＋ 屏幕取点」按钮唤起；网格窗口内直接输名字保存，不跳回 App。
 *
 * 坐标口径与 App 内取点完全一致：触摸落盘 event.rawX / rawY 的**屏幕绝对像素**，
 * 经 [ActionModels.encodeMarkers] 写入 prefs.markersJson。悬浮窗与 Activity / 无障碍服务
 * 同进程、共用 applicationContext 的 autoscroll_prefs，因此无需 IPC，也不改
 * MarkerPoint(name, x, y) 与 markers_json 的 {"n","x","y"} 契约，已有点位不会失效。
 *
 * 约束：窗口只用 TYPE_APPLICATION_OVERLAY（>=O）/ TYPE_PHONE（<O）与
 * FLAG_NOT_FOCUSABLE；不使用 FLAG_NOT_TOUCHABLE（网格需要收触摸）、
 * 不使用 FLAG_SECURE（会让 takeScreenshot 返回 ERR_SECURE_WINDOW=6）。
 * 与需求 A 的互斥保持一致：网格显示时隐藏蓝色面板，任何时刻最多一个悬浮窗。
 * 只管一个方向：显示时记录方向快照，期间方向变化即收起并提示重新取点，已存 x/y 不改写。
 */
object GridOverlayController {

    private const val ORIENTATION_CHECK_MS = 500L
    private val handler = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var prefs: Prefs? = null
    private var gridView: GridView? = null
    private var nameInput: EditText? = null
    private var hintText: TextView? = null
    private var orientationAtShow: Int = Configuration.ORIENTATION_UNDEFINED
    private var pendingX: Int = -1
    private var pendingY: Int = -1
    private var points: List<MarkerPoint> = emptyList()

    /**
     * App 界面存活时由 MainActivity 注册：保存点位后立即重建卡片；
     * 界面不在前台时由 onResume 的 render() 兜底刷新「已标记的点位」列表。
     */
    @Volatile
    var onMarkersChanged: (() -> Unit)? = null

    /** 网格窗口当前是否挂载。 */
    fun isShowing(): Boolean = rootView != null

    /** 蓝色面板「＋ 屏幕取点」按钮的唯一入口：显示 / 收起二合一。 */
    fun toggle(context: Context) {
        if (isShowing()) hide(context) else show(context)
    }

    /** 显示取点网格；失败一律给可见反馈，绝不静默吞异常。 */
    fun show(context: Context) {
        val ctx = context.applicationContext
        val p = Prefs(ctx)
        if (!Settings.canDrawOverlays(ctx)) {
            Toast.makeText(ctx, "请先开启悬浮窗权限，再使用屏幕取点", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${ctx.packageName}")
            )
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                ctx.startActivity(intent)
            } catch (e: Exception) {
                Toast.makeText(
                    ctx,
                    "无法打开悬浮窗权限设置，请到系统设置里手动授权",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        if (isShowing()) {
            refreshPoints()
            return
        }

        appContext = ctx
        prefs = p
        // 与需求 A 的互斥一致：网格显示时收起蓝色面板，任何时刻最多一个悬浮窗。
        OverlayController.hide(ctx)
        // 设点期间停掉两套执行链路；hide 后不自动重启，由用户在面板上自己启动。
        AutoScrollAccessibilityService.stopActionLoop()
        AutoScrollAccessibilityService.stopTimedFallback()
        p.pickModeActive = true
        orientationAtShow = ctx.resources.configuration.orientation
        points = ActionModels.decodeMarkers(p.markersJson)
        pendingX = -1
        pendingY = -1

        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val params = buildLayoutParams()
        val grid = GridView(
            ctx,
            { points },
            { Pair(pendingX, pendingY) },
            { x, y -> onGridPicked(x, y) },
            { orientation -> onConfigurationChanged(orientation) }
        )
        val input = EditText(ctx).apply {
            hint = "输入点位名称，如：点赞按钮"
            textSize = 12f
            setSingleLine(true)
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(0xFFFFFFFF.toInt())
            setTextColor(0xFF222222.toInt())
            setPadding(10, 6, 10, 6)
        }
        val hint = TextView(ctx).apply {
            text = defaultHint()
            textSize = 11f
            setTextColor(0xFFFFFFFF.toInt())
        }
        val save = Button(ctx).apply { text = "保存"; textSize = 12f }
        val cancel = Button(ctx).apply { text = "取消选点"; textSize = 12f }
        val exit = Button(ctx).apply { text = "退出取点"; textSize = 12f }

        val inputRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        inputRow.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(save, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val actionRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(cancel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        actionRow.addView(exit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE62E5A88.toInt())
            setPadding(12, 8, 12, 8)
        }
        panel.addView(hint, fullWidth())
        panel.addView(inputRow, fullWidth())
        panel.addView(actionRow, fullWidth())

        val root = FrameLayout(ctx)
        root.addView(grid, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        root.addView(panel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ))

        save.setOnClickListener { savePoint() }
        cancel.setOnClickListener { clearSelection() }
        exit.setOnClickListener { hide(ctx) }

        try {
            wm.addView(root, params)
        } catch (e: Exception) {
            Toast.makeText(ctx, "悬浮窗显示失败，请检查悬浮窗权限后重试", Toast.LENGTH_LONG).show()
            p.pickModeActive = false
            prefs = null
            appContext = null
            orientationAtShow = Configuration.ORIENTATION_UNDEFINED
            // 恢复面板（showIfPermitted 自带需求 A 的汽水组门禁）。
            OverlayController.showIfPermitted(ctx)
            return
        }

        windowManager = wm
        rootView = root
        layoutParams = params
        gridView = grid
        nameInput = input
        hintText = hint
        handler.removeCallbacks(orientationCheck)
        handler.postDelayed(orientationCheck, ORIENTATION_CHECK_MS)
        Toast.makeText(
            ctx,
            "屏幕取点已开启：点网格选位置，输入名称保存；换方向需重新取点",
            Toast.LENGTH_LONG
        ).show()
    }

    /** 收起网格：清 pickModeActive、不残留视图、恢复蓝色面板，但不自动重启循环。 */
    fun hide(context: Context) {
        val ctx = appContext ?: context.applicationContext
        handler.removeCallbacks(orientationCheck)
        clearSelection()
        val view = rootView
        val wm = windowManager
        if (view != null && wm != null) {
            try {
                wm.removeView(view)
            } catch (e: IllegalArgumentException) {
                // 视图已被系统移除时忽略
            }
        }
        rootView = null
        windowManager = null
        layoutParams = null
        gridView = null
        nameInput = null
        hintText = null
        prefs?.pickModeActive = false
        prefs = null
        points = emptyList()
        orientationAtShow = Configuration.ORIENTATION_UNDEFINED
        // 面板恢复走 showIfPermitted：A 在 OverlayController 加的汽水组门禁不受破坏；
        // 循环 / 定时兜底都不自动重启，避免误触，由用户在面板上自己启动。
        OverlayController.showIfPermitted(ctx)
        appContext = null
    }

    /** 方向变化入口：由网格 View 的 onConfigurationChanged 与周期检查共同调用。 */
    fun onConfigurationChanged(orientation: Int) {
        if (!isShowing()) return
        if (orientationAtShow == Configuration.ORIENTATION_UNDEFINED) return
        if (orientation == orientationAtShow) return
        val ctx = appContext ?: return
        Toast.makeText(ctx, "屏幕方向已变化，请重新取点", Toast.LENGTH_LONG).show()
        // 只隐藏并提示，绝不改写已存 marker 的 x / y。
        hide(ctx)
    }

    private val orientationCheck = object : Runnable {
        override fun run() {
            if (!isShowing()) return
            val ctx = appContext ?: return
            val current = ctx.resources.configuration.orientation
            if (orientationAtShow != Configuration.ORIENTATION_UNDEFINED && current != orientationAtShow) {
                onConfigurationChanged(current)
                return
            }
            handler.postDelayed(this, ORIENTATION_CHECK_MS)
        }
    }

    /** 网格上点一下：记录绝对像素，展开名称输入并唤起软键盘。 */
    private fun onGridPicked(x: Int, y: Int) {
        pendingX = x
        pendingY = y
        hintText?.text = "已选位置：$x, $y（屏幕绝对像素）。输入名称后点「保存」"
        gridView?.invalidate()
        focusNameInput()
    }

    /**
     * FLAG_NOT_FOCUSABLE 窗口里的 EditText 默认拿不到输入法：临时清掉该 flag，
     * 保留 FLAG_NOT_TOUCH_MODAL，输入结束后由 [clearSelection] 恢复。
     * 全程不引入 FLAG_SECURE / FLAG_NOT_TOUCHABLE。
     */
    private fun focusNameInput() {
        val input = nameInput ?: return
        val wm = windowManager ?: return
        val root = rootView ?: return
        val params = layoutParams ?: return
        params.flags = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        try {
            wm.updateViewLayout(root, params)
        } catch (e: IllegalArgumentException) {
            return
        }
        input.isFocusableInTouchMode = true
        input.requestFocus()
        val imm = appContext?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    /** 清空本次选点与输入，隐藏软键盘，恢复 FLAG_NOT_FOCUSABLE。 */
    private fun clearSelection() {
        val input = nameInput
        if (input != null) {
            val imm = appContext?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
            input.setText("")
        }
        pendingX = -1
        pendingY = -1
        hintText?.text = defaultHint()
        gridView?.invalidate()
        val wm = windowManager ?: return
        val root = rootView ?: return
        val params = layoutParams ?: return
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        try {
            wm.updateViewLayout(root, params)
        } catch (e: IllegalArgumentException) {
            // 视图已被系统移除时忽略
        }
    }

    /** 保存点：空名 / 未选点 / 同名点都明确提示，禁止静默失败或覆盖。 */
    private fun savePoint() {
        val ctx = appContext ?: return
        val p = prefs ?: return
        val input = nameInput ?: return
        if (pendingX < 0 || pendingY < 0) {
            Toast.makeText(ctx, "请先在网格上点一下要取的位置", Toast.LENGTH_SHORT).show()
            return
        }
        val name = input.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(ctx, "名字不能为空", Toast.LENGTH_SHORT).show()
            return
        }
        val list = ActionModels.decodeMarkers(p.markersJson)
        if (list.any { it.name == name }) {
            Toast.makeText(ctx, "已存在同名标记点「$name」，请换个名字", Toast.LENGTH_LONG).show()
            return
        }
        list.add(MarkerPoint(name, pendingX, pendingY))
        p.markersJson = ActionModels.encodeMarkers(list)
        points = list.toList()
        Toast.makeText(ctx, "已保存标记点：$name（$pendingX, $pendingY）", Toast.LENGTH_SHORT).show()
        clearSelection()
        refreshPoints()
        handler.post { onMarkersChanged?.invoke() }
    }

    /** 从共享 prefs 重新读点并重绘；返回 App 时列表刷新由 MainActivity.onResume 的 render() 完成。 */
    private fun refreshPoints() {
        val p = prefs ?: return
        points = ActionModels.decodeMarkers(p.markersJson)
        gridView?.invalidate()
    }

    private fun defaultHint(): String = "点网格选位置 → 输入名称 → 保存；坐标为屏幕绝对像素，只管当前方向"

    private fun fullWidth(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )

    /** 构造悬浮窗布局参数，与 OverlayController.buildLayoutParams 相同的窗口类型分支。 */
    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
    }

    /** 10% 网格绘制层，与 MarkerPickerDialog.OverlayView 同口径。 */
    private class GridView(
        ctx: Context,
        private val pointsProvider: () -> List<MarkerPoint>,
        private val pendingProvider: () -> Pair<Int, Int>,
        private val onPick: (Int, Int) -> Unit,
        private val onConfig: (Int) -> Unit
    ) : View(ctx) {

        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(70, 255, 255, 255)
            strokeWidth = 1f
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0xFF, 0x52, 0x52)
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 32f
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0xFF, 0xD5, 0x4F)
            textSize = 36f
        }

        init {
            setBackgroundColor(Color.argb(110, 0, 0, 0))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            for (i in 1 until 10) {
                val gx = w * i / 10f
                val gy = h * i / 10f
                canvas.drawLine(gx, 0f, gx, h, gridPaint)
                canvas.drawLine(0f, gy, w, gy, gridPaint)
            }
            val pts = pointsProvider()
            canvas.drawText("网格每格 10%｜坐标：屏幕绝对像素｜已有点位 ${pts.size} 个", 24f, h - 90f, textPaint)
            canvas.drawText("点一下位置 → 上方输入名称 → 保存", 24f, h - 40f, hintPaint)
            for (p in pts) {
                canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), 14f, dotPaint)
                canvas.drawText(p.name, p.x.toFloat() + 20f, p.y.toFloat() - 18f, textPaint)
            }
            val (px, py) = pendingProvider()
            if (px >= 0) {
                val fx = px.toFloat()
                val fy = py.toFloat()
                canvas.drawCircle(fx, fy, 20f, dotPaint)
                canvas.drawLine(fx - 40f, fy, fx + 40f, fy, dotPaint)
                canvas.drawLine(fx, fy - 40f, fx, fy + 40f, dotPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) {
                onPick(event.rawX.toInt(), event.rawY.toInt())
                return true
            }
            return true
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            onConfig(newConfig.orientation)
        }
    }
}
