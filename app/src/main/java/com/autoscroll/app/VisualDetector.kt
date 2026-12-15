package com.autoscroll.app

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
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
 * @param orientation 本帧方向（竖屏 / 横屏），供首屏诊断
 * @param roi         本帧生效的 ROI 归一化区间描述
 * @param templateSet 本帧生效的模板集（A/短剧 或 B/剧集）
 * @param gatePassed  门控通过的候选窗口数
 * @param gateTotal   ROI 内枚举的候选窗口总数
 */
data class DetectionResult(
    val hit: Boolean,
    val score: Float,
    val x: Int,
    val y: Int,
    val reason: String,
    val nearlyBlack: Boolean = false,
    val released: Boolean = false,
    val scale: Float = -1f,
    val orientation: String = "",
    val roi: String = "",
    val templateSet: String = "",
    val gatePassed: Int = 0,
    val gateTotal: Int = 0
)

/**
 * 方向自适应 ROI 规格（方案 B 锁定值）。
 *
 * 两套规格共用 **整图按 screenWidth=180 宽归一化** 的确定性降采样管线，
 * 只切换 ROI 区间、暗背景门控阈值、模板资产与搜索步长；
 * 绝不按 ROI 局部裁剪后再归一化。
 */
data class RoiSpec(
    val screenWidth: Int,
    val yStartRatio: Float, val yEndRatio: Float,
    val xStartRatio: Float, val xEndRatio: Float,
    val ctxGateT: Double,
    val templateAsset: String,
    val searchStep: Int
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

    /**
     * 按方向单独设置命中阈值，供「每个 App × 竖屏/横屏」分别标定。
     * 单套检测器没有方向概念，默认退化为设置 [hitThreshold]；
     * [OrientationVisualDetector] 覆写为只作用于对应模板集。
     *
     * @param orientation Prefs.ORIENTATION_PORTRAIT 或 Prefs.ORIENTATION_LANDSCAPE
     */
    fun setThresholdForOrientation(orientation: String, threshold: Float) {
        hitThreshold = threshold
    }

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
        // 方向判定用 takeScreenshot 原始位图的宽高（未旋转）；两方向都是 180 宽整图归一化。
        val spec = specFor(screen)
        val orientation = if (spec === LANDSCAPE_SPEC) "横屏" else "竖屏"
        val roi = String.format(
            "y %.2f~%.2f, x %.2f~%.2f",
            spec.yStartRatio, spec.yEndRatio, spec.xStartRatio, spec.xEndRatio
        )
        val templateSet = if (spec === LANDSCAPE_SPEC) "B/剧集" else "A/短剧"
        if (!isReady) return DetectionResult(
            false, 0f, 0, 0, "模板未就绪",
            orientation = orientation, roi = roi, templateSet = templateSet
        )
        return try {
            val targetW = spec.screenWidth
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
                    nearlyBlack = true,
                    orientation = orientation, roi = roi, templateSet = templateSet
                )
            }

            val ii = Integral(g.w, g.h).apply { build(g) }
            val yStart = (g.h * spec.yStartRatio).toInt()
            val yEnd = (g.h * spec.yEndRatio).toInt()
            val xStart = (g.w * spec.xStartRatio).toInt()
            val xEnd = (g.w * spec.xEndRatio).toInt()
            var best = 0f
            var bestX = 0
            var bestY = 0
            var bestScale = -1f
            var searched = false
            var gateTotal = 0
            var gatePassed = 0

            for (t in templates) {
                if (t.w > g.w || t.h > g.h) continue
                // ROI 约束必须同时作用于 x/y 的上界：横屏提示条只在右上角。
                val maxY = minOf(g.h - t.h, yEnd - t.h)
                val maxX = minOf(g.w - t.w, xEnd - t.w)
                var y = yStart
                while (y <= maxY) {
                    var x = xStart
                    while (x <= maxX) {
                        gateTotal++
                        if (meanContext(ii, x, y, t.w, t.h, g.h) <= spec.ctxGateT) {
                            gatePassed++
                            val s = zncc(g, t, x, y, ii)
                            searched = true
                            if (s > best) {
                                best = s
                                bestX = x
                                bestY = y
                                bestScale = t.scale
                            }
                        }
                        x += spec.searchStep
                    }
                    y += spec.searchStep
                }
            }

            val hit = best >= hitThreshold
            val pct = (best * 100).roundToInt()
            // 门控全拒 / ROI 内无候选窗口必须给出不同 reason，否则排障时只能看到「相似度 0%」。
            val reason = when {
                hit -> "命中提示条图像（相似度 ${pct}%）"
                gateTotal == 0 -> "ROI 内无候选窗口（模板比 ROI 大）"
                gatePassed == 0 -> "门控全拒 0/$gateTotal（ctx=${spec.ctxGateT.toInt()}）"
                else -> "未命中（最高相似度 ${pct}%）"
            }
            DetectionResult(
                hit = hit,
                score = best,
                x = bestX,
                y = bestY,
                reason = reason,
                released = best < releaseThreshold,
                scale = if (searched) bestScale else -1f,
                orientation = orientation,
                roi = roi,
                templateSet = templateSet,
                gatePassed = gatePassed,
                gateTotal = gateTotal
            )
        } catch (e: Throwable) {
            DetectionResult(
                false, 0f, 0, 0, "截图处理失败：${e.javaClass.simpleName}",
                orientation = orientation, roi = roi, templateSet = templateSet
            )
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
        /** 竖屏：提示条在底部 y .85~1.00，暗背景门控 25，A 套「短剧」模板，step=2。 */
        val PORTRAIT_SPEC = RoiSpec(
            screenWidth = 180,
            yStartRatio = 0.85f, yEndRatio = 1.00f,
            xStartRatio = 0.00f, xEndRatio = 1.00f,
            ctxGateT = 25.0,
            templateAsset = "visual_templates.bin",
            searchStep = 2
        )

        /** 横屏：提示条在右上角 x .55~.90 / y .00~.20，半透明底板需门控 70，B 套「剧集」模板，step=1。 */
        val LANDSCAPE_SPEC = RoiSpec(
            screenWidth = 180,
            yStartRatio = 0.00f, yEndRatio = 0.20f,
            xStartRatio = 0.55f, xEndRatio = 0.90f,
            ctxGateT = 70.0,
            templateAsset = "visual_templates_landscape.bin",
            searchStep = 1
        )

        /** 方向判定：takeScreenshot 位图是原始方向，未旋转。 */
        fun specFor(screen: Bitmap): RoiSpec =
            if (screen.width > screen.height) LANDSCAPE_SPEC else PORTRAIT_SPEC

        /**
         * 由「离线 BILINEAR 模板 + 确定性面积平均屏幕降采样」管线标定（方案 B 最终版）：
         * 9 正 / 14 负，正最低 0.7809、负最高 0.6647、中点 0.7228，取 0.72；
         * 实测 9/9 命中、0/14 误触，gap +0.1161。界面可调，真机可按实测相似度校准。
         */
        const val DEFAULT_THRESHOLD = 0.72f
        const val HYSTERESIS = 0.08f

        /** 从 assets 读取离线生成的三尺度模板（VTD1 二进制）；assetName 必须由 RoiSpec 指定。 */
        fun fromAssets(context: Context, assetName: String): VisualDetector? {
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
                Log.w("VisualDetector", "VTD1 模板加载失败：$assetName / ${e.javaClass.simpleName}")
                null
            }
        }
    }
}

/**
 * 方向自适应检测器（方案 B）：两套 VTD1 模板集按 screen.width > screen.height 懒加载并分别缓存。
 *
 * 竖屏用 A 套「短剧」+ PORTRAIT_SPEC，横屏用 B 套「剧集」+ LANDSCAPE_SPEC；
 * ROI / 门控 / 步长 / 诊断字段由 [ZnccTemplateDetector.detect] 依据同一 [specFor] 结果计算，
 * 因此模板集与规格永远成对切换，不会出现「A 套已加载但横屏在用 B 套」的假就绪。
 */
class OrientationVisualDetector(context: Context) : VisualDetector {
    private val appContext = context.applicationContext
    private val detectors = HashMap<String, VisualDetector?>()

    @Volatile
    private var currentSpec: RoiSpec = ZnccTemplateDetector.PORTRAIT_SPEC

    /** 按模板资产（即方向）分别缓存待应用阈值；懒加载时用对应值初始化。 */
    private val pendingByAsset = HashMap<String, Float>()

    private fun pendingFor(spec: RoiSpec): Float = synchronized(detectors) {
        pendingByAsset[spec.templateAsset] ?: ZnccTemplateDetector.DEFAULT_THRESHOLD
    }

    private fun detectorFor(spec: RoiSpec): VisualDetector? = synchronized(detectors) {
        detectors.getOrPut(spec.templateAsset) {
            ZnccTemplateDetector.fromAssets(appContext, spec.templateAsset)?.also {
                it.hitThreshold = pendingByAsset[spec.templateAsset]
                    ?: ZnccTemplateDetector.DEFAULT_THRESHOLD
            }
        }
    }

    override val isReady: Boolean
        get() = detectorFor(currentSpec)?.isReady == true

    override val templateInfo: String
        get() = detectorFor(currentSpec)?.templateInfo ?: "模板未加载，检测未启用"

    /**
     * 兼容旧调用的全局 setter：会广播给两套检测器，因此「按 (App, 方向) 标定」的
     * 链路一律走 [setThresholdForOrientation]，不使用本 setter。
     */
    override var hitThreshold: Float
        get() = pendingFor(currentSpec)
        set(value) {
            val v = value.coerceIn(0.40f, 0.95f)
            synchronized(detectors) {
                pendingByAsset[ZnccTemplateDetector.PORTRAIT_SPEC.templateAsset] = v
                pendingByAsset[ZnccTemplateDetector.LANDSCAPE_SPEC.templateAsset] = v
                detectors.values.forEach { it?.hitThreshold = v }
            }
        }

    /**
     * 只设置指定方向对应模板集的阈值，做到竖屏 / 横屏各配各的值。
     * 值同时写入懒加载缓存，因此「界面先保存、方向检测器后加载」也不会丢配置。
     * detector 仍是唯一判定点：最终仍落到具体 ZnccTemplateDetector.hitThreshold。
     */
    override fun setThresholdForOrientation(orientation: String, threshold: Float) {
        val spec = if (orientation == Prefs.ORIENTATION_LANDSCAPE) {
            ZnccTemplateDetector.LANDSCAPE_SPEC
        } else {
            ZnccTemplateDetector.PORTRAIT_SPEC
        }
        val value = threshold.coerceIn(0.40f, 0.95f)
        synchronized(detectors) {
            pendingByAsset[spec.templateAsset] = value
            detectors[spec.templateAsset]?.hitThreshold = value
        }
    }

    override fun detect(screen: Bitmap): DetectionResult {
        val spec = ZnccTemplateDetector.specFor(screen)
        currentSpec = spec
        val det = detectorFor(spec)
        if (det == null) {
            val landscape = spec === ZnccTemplateDetector.LANDSCAPE_SPEC
            return DetectionResult(
                false, 0f, 0, 0, "模板未就绪（${spec.templateAsset} 加载失败）",
                orientation = if (landscape) "横屏" else "竖屏",
                roi = String.format(
                    "y %.2f~%.2f, x %.2f~%.2f",
                    spec.yStartRatio, spec.yEndRatio, spec.xStartRatio, spec.xEndRatio
                ),
                templateSet = if (landscape) "B/剧集" else "A/短剧"
            )
        }
        return det.detect(screen)
    }

    override fun close() {
        synchronized(detectors) {
            detectors.values.forEach { it?.close() }
            detectors.clear()
        }
    }
}
