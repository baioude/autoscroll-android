package com.autoscroll.app

import android.content.Context
import android.graphics.Bitmap
import java.io.DataInputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 一次视觉检测的结果。
 *
 * @param hit         是否达到命中阈值（本类只做单帧判定，连续命中 / 冷却由上层状态机负责）
 * @param score       ZNCC 最优得分，范围约 -1..1
 * @param x           命中窗口左上角 x（降采样图坐标）
 * @param y           命中窗口左上角 y（降采样图坐标）
 * @param reason      给首屏诊断卡看的中文说明
 * @param nearlyBlack 原始灰度图是否近乎全黑（FLAG_SECURE / 截屏失败 / 息屏的候选信号）
 * @param released    是否跌破释放阈值，供上层滞回状态机解锁
 * @param scale       命中的模板尺度；-1 表示没有真实命中窗口（黑帧 / 异常 / 门控全拒）
 */
data class DetectionResult(
    val hit: Boolean,
    val score: Float,
    val x: Int,
    val y: Int,
    val reason: String,
    val nearlyBlack: Boolean = false,
    val released: Boolean = false,
    val scale: Float = -1f
)

/**
 * 可插拔的视觉检测器接口。
 *
 * 当前实现 [ZnccTemplateDetector]：上下文增强模板 + 暗背景门控 + 零均值归一化
 * 互相关（ZNCC）多尺度匹配。模板由离线标定管线生成并打包在 assets 里，
 * 运行时不做任何模板缩放，避免与标定管线产生分布偏差。
 *
 * 预留深度学习接入点：只需另写一个实现本接口的类（TFLite / NCNN /
 * ONNX Runtime Mobile），在 [AutoScrollAccessibilityService] 里替换构造即可。
 */
interface VisualDetector {
    val isReady: Boolean
    val templateInfo: String

    /** 运行时可调阈值，供真机标定；释放阈值由它派生。 */
    var hitThreshold: Float

    /** 输入一张软件位图（ARGB_8888），返回检测结果。必须在后台线程调用。 */
    fun detect(screen: Bitmap): DetectionResult

    fun close()
}

/**
 * 上下文增强模板 + 暗背景门控 + ZNCC 多尺度匹配。
 *
 * 关键设计（由独立算法原型 5 组正样本 + 32 组负样本验证，并由独立 QA 复刻复核）：
 * - 模板离线生成：增强图 572×112 单步缩放到 76×15 / 95×19 / 114×22，
 *   打包成 assets/visual_templates.bin。运行时不再缩放模板。
 * - 屏幕降采样用【确定性面积平均】，而非 Bitmap.createScaledBitmap 的 Skia 口径。
 *   两端管线一致时实测：正样本 0.7355~0.8790、负样本最高 0.6038、gap +0.1317，
 *   阈值 0.66 下 5/5 命中且 0/7 误触。
 * - 暗背景门控：候选窗口上下邻带平均灰度 > 25 则跳过，既提升区分度又跳过多数窗口。
 * - ΣI / ΣI² 用 Long 积分图，ZNCC 分母 O(1)，只在门控通过的窗口做点积。
 */
class ZnccTemplateDetector private constructor(
    private val templates: List<Template>,
    threshold: Float = DEFAULT_THRESHOLD
) : VisualDetector {

    private class Template(
        val w: Int,
        val h: Int,
        val px: IntArray,
        val sT: Double,
        val varT: Double,
        val n: Int,
        val scale: Float
    )

    private class Gray(val w: Int, val h: Int, val px: IntArray)

    private class Integral(val w: Int, val h: Int) {
        val sum = LongArray((w + 1) * (h + 1))
        val sum2 = LongArray((w + 1) * (h + 1))

        fun build(g: Gray) {
            val stride = w + 1
            for (y in 0 until h) {
                var rowSum = 0L
                var rowSum2 = 0L
                val dst = (y + 1) * stride
                val src = y * w
                val prev = y * stride
                for (x in 0 until w) {
                    val v = g.px[src + x].toLong()
                    rowSum += v
                    rowSum2 += v * v
                    sum[dst + x + 1] = sum[prev + x + 1] + rowSum
                    sum2[dst + x + 1] = sum2[prev + x + 1] + rowSum2
                }
            }
        }

        fun rect(arr: LongArray, x0: Int, y0: Int, x1: Int, y1: Int): Double {
            val stride = w + 1
            return (arr[y1 * stride + x1] - arr[y0 * stride + x1] -
                arr[y1 * stride + x0] + arr[y0 * stride + x0]).toDouble()
        }
    }

    @Volatile
    override var hitThreshold: Float = threshold.coerceIn(0.40f, 0.95f)

    private val releaseThreshold: Float
        get() = (hitThreshold - HYSTERESIS).coerceAtLeast(0.05f)

    override val isReady: Boolean = templates.isNotEmpty()

    override val templateInfo: String =
        if (isReady) {
            "上下文增强 ZNCC ｜ ${templates.joinToString("/") { "${it.w}×${it.h}" }} ｜ " +
                "暗背景门控 ｜ 默认阈值 ${(hitThreshold * 100).roundToInt()}%"
        } else {
            "模板未加载，检测未启用"
        }

    override fun detect(screen: Bitmap): DetectionResult {
        if (!isReady) return DetectionResult(false, 0f, 0, 0, "模板未就绪")
        return try {
            val targetW = SCREEN_WIDTH
            val targetH = (screen.height.toLong() * targetW / screen.width).toInt().coerceAtLeast(1)
            val gray = downsampleGray(screen, targetW, targetH)
            val g = Gray(targetW, targetH, gray)

            // 全黑自检在原始灰度上做且带 max<40：提示条有白字(255)，不会被误判。
            var dark = 0
            var total = 0L
            var max = 0
            for (v in gray) {
                total += v
                if (v > max) max = v
                if (v < 12) dark++
            }
            val mean = total.toDouble() / gray.size
            if (dark.toFloat() / gray.size > 0.97f && mean < 8.0 && max < 40) {
                return DetectionResult(
                    false, 0f, 0, 0,
                    "截图近乎全黑（可能 FLAG_SECURE 防截屏 / 息屏）",
                    nearlyBlack = true
                )
            }

            val ii = Integral(g.w, g.h).apply { build(g) }
            val yStart = (g.h * LOWER_START_RATIO).toInt()
            var best = 0f
            var bestX = 0
            var bestY = 0
            var bestScale = -1f
            var searched = false

            for (t in templates) {
                if (t.w > g.w || t.h > g.h) continue
                val maxY = g.h - t.h
                val maxX = g.w - t.w
                var y = yStart
                while (y <= maxY) {
                    var x = 0
                    while (x <= maxX) {
                        if (meanContext(ii, x, y, t.w, t.h, g.h) <= CTX_GATE_T) {
                            val s = zncc(g, t, x, y, ii)
                            searched = true
                            if (s > best) {
                                best = s
                                bestX = x
                                bestY = y
                                bestScale = t.scale
                            }
                        }
                        x += SEARCH_STEP
                    }
                    y += SEARCH_STEP
                }
            }

            val hit = best >= hitThreshold
            val pct = (best * 100).roundToInt()
            DetectionResult(
                hit = hit,
                score = best,
                x = bestX,
                y = bestY,
                reason = if (hit) "命中提示条图像（相似度 ${pct}%）"
                else "未命中（最高相似度 ${pct}%）",
                released = best < releaseThreshold,
                scale = if (searched) bestScale else -1f
            )
        } catch (e: Throwable) {
            DetectionResult(false, 0f, 0, 0, "截图处理失败：${e.javaClass.simpleName}")
        }
    }

    /**
     * 确定性面积平均降采样 + 整数 BT.601 灰度化，返回 180×H 的灰度数组。
     *
     * 不用 Bitmap.createScaledBitmap：其 Skia 滤波口径随版本/缩放比变化，
     * 与离线标定模板的分布不一致会被独立 QA 抓成「正样本 0/5 命中」。
     * 本实现逐目标像素取源矩形整数覆盖后求平均，整数缩放比时即纯块平均。
     * 只需一次全图像素读取 + 一个 LongArray(w) 行累加器，无全尺寸积分图。
     */
    private fun downsampleGray(src: Bitmap, w: Int, h: Int): IntArray {
        val sw = src.width
        val sh = src.height
        val argb = IntArray(sw * sh)
        src.getPixels(argb, 0, sw, 0, 0, sw, sh)
        val gray = IntArray(sw * sh)
        for (i in argb.indices) {
            val c = argb[i]
            gray[i] = (((c shr 16) and 0xFF) * 77 +
                ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
        }

        val xs0 = IntArray(w)
        val xs1 = IntArray(w)
        for (x in 0 until w) {
            xs0[x] = floor(x.toDouble() * sw / w).toInt().coerceIn(0, sw - 1)
            xs1[x] = ceil((x + 1).toDouble() * sw / w).toInt().coerceIn(xs0[x] + 1, sw)
        }
        val colCount = IntArray(w) { xs1[it] - xs0[it] }

        val out = IntArray(w * h)
        for (y in 0 until h) {
            val y0 = floor(y.toDouble() * sh / h).toInt().coerceIn(0, sh - 1)
            val y1 = ceil((y + 1).toDouble() * sh / h).toInt().coerceIn(y0 + 1, sh)
            val acc = LongArray(w)
            for (sy in y0 until y1) {
                val base = sy * sw
                for (x in 0 until w) {
                    var s = 0L
                    var sx = xs0[x]
                    while (sx < xs1[x]) {
                        s += gray[base + sx]
                        sx++
                    }
                    acc[x] += s
                }
            }
            val rowCount = y1 - y0
            val dst = y * w
            for (x in 0 until w) {
                out[dst + x] = (acc[x].toDouble() / (rowCount * colCount[x])).roundToInt()
                    .coerceIn(0, 255)
            }
        }
        return out
    }

    /** 候选窗口上下各 h/2 高、与窗口同宽的环带平均灰度；越界部分裁掉。 */
    private fun meanContext(ii: Integral, x: Int, y: Int, w: Int, h: Int, imgH: Int): Double {
        val band = (h / 2).coerceAtLeast(1)
        val topY0 = (y - band).coerceAtLeast(0)
        val botY1 = (y + h + band).coerceAtMost(imgH)
        var sum = 0.0
        var count = 0
        if (topY0 < y) {
            sum += ii.rect(ii.sum, x, topY0, x + w, y)
            count += w * (y - topY0)
        }
        if (botY1 > y + h) {
            sum += ii.rect(ii.sum, x, y + h, x + w, botY1)
            count += w * (botY1 - y - h)
        }
        return if (count == 0) 0.0 else sum / count
    }

    private fun zncc(g: Gray, t: Template, ox: Int, oy: Int, ii: Integral): Float {
        val n = t.n
        val si = ii.rect(ii.sum, ox, oy, ox + t.w, oy + t.h)
        val si2 = ii.rect(ii.sum2, ox, oy, ox + t.w, oy + t.h)
        val varI = (si2 - si * si / n).coerceAtLeast(0.0)
        if (varI <= 1e-6 || t.varT <= 1e-6) return 0f

        var dot = 0.0
        var ty = 0
        while (ty < t.h) {
            val srcRow = (oy + ty) * g.w + ox
            val tplRow = ty * t.w
            var tx = 0
            while (tx < t.w) {
                dot += t.px[tplRow + tx] * g.px[srcRow + tx]
                tx++
            }
            ty++
        }
        val num = dot - t.sT * si / n
        val den = sqrt(t.varT * varI)
        if (den <= 1e-6) return 0f
        return (num / den).toFloat().coerceIn(-1f, 1f)
    }

    override fun close() {}

    companion object {
        private const val SCREEN_WIDTH = 180
        private const val CTX_GATE_T = 25.0
        private const val LOWER_START_RATIO = 0.50f
        private const val SEARCH_STEP = 2

        /**
         * 由「离线 BILINEAR 模板 + 确定性面积平均屏幕降采样」管线标定：
         * 正样本最低 0.7355、负样本最高 0.6038，中点 0.6697，取 0.66 留均衡余量。
         * 界面可调，真机可按实测相似度现场校准。
         */
        const val DEFAULT_THRESHOLD = 0.66f
        const val HYSTERESIS = 0.08f

        /** 从 assets 读取离线生成的三尺度模板（VTD1 二进制）。 */
        fun fromAssets(context: Context, assetName: String = "visual_templates.bin"): VisualDetector? {
            return try {
                DataInputStream(context.assets.open(assetName).buffered()).use { input ->
                    val magic = ByteArray(4).also { input.readFully(it) }
                    if (String(magic, Charsets.US_ASCII) != "VTD1") return null
                    val count = input.readUnsignedByte()
                    if (count !in 1..8) return null
                    val list = ArrayList<Template>(count)
                    repeat(count) {
                        val w = input.readUnsignedShort()
                        val h = input.readUnsignedShort()
                        val scale = input.readFloat()
                        val px = IntArray(w * h)
                        val raw = ByteArray(w * h)
                        input.readFully(raw)
                        var sT = 0.0
                        var sT2 = 0.0
                        for (i in raw.indices) {
                            val v = raw[i].toInt() and 0xFF
                            px[i] = v
                            sT += v
                            sT2 += v.toDouble() * v
                        }
                        val n = w * h
                        val varT = (sT2 - sT * sT / n).coerceAtLeast(0.0)
                        if (varT > 1e-6) list.add(Template(w, h, px, sT, varT, n, scale))
                    }
                    if (list.isEmpty()) null else ZnccTemplateDetector(list)
                }
            } catch (e: Throwable) {
                null
            }
        }
    }
}
