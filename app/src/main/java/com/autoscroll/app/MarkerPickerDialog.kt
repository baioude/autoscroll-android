package com.autoscroll.app

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast

/**
 * 「屏幕取点」界面。
 *
 * 全屏半透明覆盖层，用户点哪里就记录哪里的屏幕绝对像素坐标，
 * 输入名称后存为 [MarkerPoint]。坐标随后交给无障碍服务的
 * GestureSink.tap / swipeAt 在真实桌面上派发手势，因此取点时
 * 无需保持目标 App 在前台，也不会申请额外的悬浮窗权限。
 */
class MarkerPickerDialog(
    private val activity: Activity,
    existing: List<MarkerPoint>,
    private val onPicked: (MarkerPoint) -> Unit
) {
    private val existingPoints: List<MarkerPoint> = existing.toList()

    fun show() {
        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        val overlay = OverlayView(activity, existingPoints, dialog) { x, y ->
            askName(dialog, x, y)
        }
        dialog.setContentView(overlay)
        dialog.setCancelable(true)
        dialog.window?.apply {
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
            addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        }
        dialog.show()
    }

    private fun askName(dialog: Dialog, x: Int, y: Int) {
        val metrics = activity.resources.displayMetrics
        val px = (x.toFloat() / metrics.widthPixels * 100).toInt()
        val py = (y.toFloat() / metrics.heightPixels * 100).toInt()
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "例如：点赞按钮 / 下一首"
            setSingleLine(true)
        }
        AlertDialog.Builder(activity)
            .setTitle("标记这个位置")
            .setMessage("坐标：$x, $y（屏幕约 $px% 宽、$py% 高）\n给这个点起个名字，方便后面选它执行动作。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(activity, "名字不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                onPicked(MarkerPoint(name, x, y))
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private class OverlayView(
        ctx: Activity,
        private val points: List<MarkerPoint>,
        private val dialog: Dialog,
        private val onPick: (Int, Int) -> Unit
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
        private var touchX = -1f
        private var touchY = -1f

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
            canvas.drawText("屏幕取点：点一下要操作的位置", 24f, 70f, hintPaint)
            canvas.drawText("网格每格 10%，坐标按屏幕绝对像素记录；已有点：${points.size} 个", 24f, 120f, textPaint)
            canvas.drawText("点完后输入名称保存，返回即可添加动作", 24f, 168f, textPaint)
            for (p in points) {
                canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), 14f, dotPaint)
                canvas.drawText(p.name, p.x.toFloat() + 20f, p.y.toFloat() - 18f, textPaint)
            }
            if (touchX >= 0f) {
                canvas.drawCircle(touchX, touchY, 20f, dotPaint)
                canvas.drawLine(touchX - 40f, touchY, touchX + 40f, touchY, dotPaint)
                canvas.drawLine(touchX, touchY - 40f, touchX, touchY + 40f, dotPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) {
                touchX = event.rawX
                touchY = event.rawY
                invalidate()
                onPick(event.rawX.toInt(), event.rawY.toInt())
                return true
            }
            return true
        }
    }
}
