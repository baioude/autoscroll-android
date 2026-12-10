package com.autoscroll.app

import org.json.JSONArray
import org.json.JSONObject

/** 用户在屏幕上取的一个标记点。 */
data class MarkerPoint(val name: String, val x: Int, val y: Int)

/**
 * 动作序列里的一条。delaySeconds 是「执行本条动作之前要等待的秒数」。
 * 例如：等 5 秒 → 点击点位1；再等 8 秒 → 在点位2 向上滑。
 */
data class TimedAction(val delaySeconds: Int, val type: String, val markerName: String)

object ActionModels {
    const val ACTION_CLICK = "click"
    const val ACTION_SWIPE_UP = "swipe_up"
    const val ACTION_SWIPE_DOWN = "swipe_down"

    val TYPE_LABELS: List<String> = listOf("点击", "向上滑动", "向下滑动")

    fun typeAt(index: Int): String = when (index) {
        0 -> ACTION_CLICK
        1 -> ACTION_SWIPE_UP
        else -> ACTION_SWIPE_DOWN
    }

    fun typeLabel(type: String): String = when (type) {
        ACTION_CLICK -> "点击"
        ACTION_SWIPE_UP -> "向上滑动"
        ACTION_SWIPE_DOWN -> "向下滑动"
        else -> type
    }

    fun encodeMarkers(list: List<MarkerPoint>): String {
        val arr = JSONArray()
        for (m in list) {
            arr.put(JSONObject().put("n", m.name).put("x", m.x).put("y", m.y))
        }
        return arr.toString()
    }

    fun decodeMarkers(raw: String): MutableList<MarkerPoint> {
        val out = ArrayList<MarkerPoint>()
        if (raw.isEmpty()) return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(MarkerPoint(o.optString("n", ""), o.optInt("x", 0), o.optInt("y", 0)))
            }
        } catch (e: Exception) {
            // 配置损坏时按空处理，不让界面崩溃
        }
        return out
    }

    fun encodeActions(list: List<TimedAction>): String {
        val arr = JSONArray()
        for (a in list) {
            arr.put(JSONObject().put("d", a.delaySeconds).put("t", a.type).put("m", a.markerName))
        }
        return arr.toString()
    }

    fun decodeActions(raw: String): MutableList<TimedAction> {
        val out = ArrayList<TimedAction>()
        if (raw.isEmpty()) return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    TimedAction(
                        o.optInt("d", 5),
                        o.optString("t", ACTION_CLICK),
                        o.optString("m", "")
                    )
                )
            }
        } catch (e: Exception) {
            // 配置损坏时按空处理
        }
        return out
    }
}
