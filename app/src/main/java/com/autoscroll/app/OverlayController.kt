package com.autoscroll.app

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs

/**
 * 悬浮控制按钮。
 * 单击切换暂停/继续，拖动可改变位置。需要用户手动授予系统悬浮窗权限。
 */
object OverlayController {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var prefs: Prefs? = null

    /** 悬浮按钮当前是否显示。 */
    fun isShowing(): Boolean = overlayView != null

    /**
     * 显示悬浮按钮。
     * 若未授予悬浮窗权限，则跳转到系统授权页面，授权后需再次点击。
     */
    fun show(context: Context) {
        val appContext = context.applicationContext
        prefs = Prefs(appContext)

        if (!Settings.canDrawOverlays(appContext)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${appContext.packageName}")
            )
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
            return
        }
        if (overlayView != null) return

        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val params = buildLayoutParams()
        val button = TextView(appContext).apply {
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xCC2E5A88.toInt())
            gravity = Gravity.CENTER
            setPadding(18, 12, 18, 12)
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        button.setOnTouchListener { view, event ->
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
                    if (!moved) {
                        currentPrefs()?.let { it.paused = !it.paused }
                        updateButtonText()
                    }
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(button, params)
        } catch (e: Exception) {
            // 权限被系统回收等异常情况下直接退出，避免崩溃
            return
        }

        windowManager = wm
        overlayView = button
        layoutParams = params
        updateButtonText()
    }

    /** 隐藏悬浮按钮。 */
    fun hide(context: Context) {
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
    }

    /** 显示或隐藏悬浮按钮。 */
    fun toggle(context: Context) {
        if (isShowing()) hide(context) else show(context)
    }

    /** 刷新按钮文字，使暂停状态与通知栏保持一致。 */
    private fun updateButtonText() {
        val view = overlayView as? TextView ?: return
        val paused = currentPrefs()?.paused ?: false
        view.text = if (paused) "已暂停\n点击继续" else "运行中\n点击暂停"
    }

    private fun currentPrefs(): Prefs? = prefs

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
