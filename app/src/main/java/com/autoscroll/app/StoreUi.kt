package com.autoscroll.app

import android.app.Activity
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 会员服务两个独立页面共用的传统 View 构建工具。
 *
 * 与 MainActivity 的 card()/sectionLabel()/matchWrap()/dp() 风格保持一致：
 * 纯代码构建、无布局 XML、无 AndroidX / Compose，只用平台自带 View 与 R.color。
 */
internal object StoreUi {

    fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    fun matchWrap(activity: Activity): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(activity, 8) }

    fun card(activity: Activity): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        setBackgroundColor(activity.resources.getColor(R.color.card_background, activity.theme))
        setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
    }

    fun sectionLabel(activity: Activity, text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 16f
        setTextColor(activity.resources.getColor(R.color.primary, activity.theme))
    }

    fun body(activity: Activity, text: String, size: Float = 13f): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = size
            setTextColor(activity.resources.getColor(R.color.text_primary, activity.theme))
        }

    fun primaryButton(activity: Activity, text: String): Button = Button(activity).apply {
        this.text = text
        textSize = 15f
        setBackgroundColor(activity.resources.getColor(R.color.primary, activity.theme))
        setTextColor(0xFFFFFFFF.toInt())
    }

    /**
     * 搭好「ScrollView + 垂直 LinearLayout + 居中标题 / 副标题」并返回内容根容器。
     * ScrollView 只是长屏兜底；页面内容按一屏可读的密度排布，便于完整截图。
     */
    fun scaffold(activity: Activity, title: String, subtitle: String): LinearLayout {
        val scroll = ScrollView(activity).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(activity.resources.getColor(R.color.window_background, activity.theme))
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(activity, 16), dp(activity, 16), dp(activity, 16), dp(activity, 24))
        }
        scroll.addView(root)
        activity.setContentView(scroll)

        root.addView(
            sectionLabel(activity, title).apply {
                textSize = 20f
                gravity = Gravity.CENTER
            },
            matchWrap(activity)
        )
        root.addView(
            body(activity, subtitle, 12f).apply { gravity = Gravity.CENTER },
            matchWrap(activity)
        )
        return root
    }
}
