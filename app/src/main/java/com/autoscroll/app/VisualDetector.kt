package com.autoscroll.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
 * @param nearlyBlack 原始灰度图是否近乎全黑（FLAG_SECURE / 截屏失败 / 息屏的候选信号，
 *                    需由上层连续多帧确认，不能单帧就判定）
 * @param released    是否跌破释放阈值（命中阈值 − 滞回量），供上层滞回状态机解锁。
 *                    阈值只在本类一处定义，真机标定时不会与状态机分裂。
 * @param scale       命中的模板尺度；-1 表示没有真实命中窗口（黑帧 / 异常 / 门控全拒），
 *                    真机标定时必须先过滤掉负值，避免污染统计。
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
 * 当前交付实现是 [ZnccTemplateDetector]：以用户提供的「上滑继续观看短剧」
 * 提示条图片为模板，对屏幕截图做「上下文增强模板 + 暗背景门控 + 零均值归一化
 * 互相关（ZNCC）」多尺度匹配。方案由独立算法原型用 5 组正样本 + 32 组负样本
 * 验证（正样本最低 0.784，负样本最高 0.655，分离间隔 +0.130）。
 *
 * 该方案不需要训练数据、不联网、APK 体积几乎不增加，且全程可解释。
 *
 * 预留深度学习接入点：若后续积累了不同机型 / 光照 / 文案变体的真机样本，
 * 只需另写一个实现本接口的类（TFLite / NCNN / ONNX Runtime Mobile），
 * 在 [AutoScrollAccessibilityService] 里替换构造即可，判定与手势链路无需改动。
 * 详见原型 ALGO_SPEC.md §9 的接口设计。
 */
interface VisualDetector {
    val isReady: Boolean
    val templateInfo: String

    /**
     * 命中阈值，可在运行时由界面调节，供真机标定使用。
     * 释放阈值由它派生，因此改这一处即可，不会与状态机分裂。
     */
    var hitThreshold: Float

    /** 输入一张软件位图（ARGB_8888），返回检测结果。必须在后台线程调用。 */
    fun detect(screen: Bitmap): DetectionResult

    fun close()
}

/**
 * 上下文增强模板 + 暗背景门控 + ZNCC 多尺度匹配。
 *
 * 为什么必须「上下文增强」：紧裁剪的内容块（只有箭头 + 白字）单独做 ZNCC 时，
 * 任何亮条 / 其它白字都能拿高分（原型实测正负样本分离间隔为负）。真正强的判别
 * 特征是「这行字位于一整条纯黑横幅中间」。因此运行时给模板四周补零黑边
 * （左右各 20%、上下各 50%），把黑横幅上下文一起编码进模板。
 *
 * 为什么加「暗背景门控」：对每个候选窗口，先用积分图 O(1) 求上下邻带的平均
 * 灰度，若 > 25 说明周围不是黑横幅，直接跳过该窗口的 Σ(T·I) 点积。原型实测
 * 正样本邻带 10.9~15.6、视频画面 / 其它白字 31.0~38.0，门控既提升区分度
 * 又能跳过绝大多数窗口，典型帧耗时降到 10~40ms。
 *
 * 为什么用「全灰度 ZNCC」而不是高通：本提示条就是小面积亮字 + 大黑底，
 * 高通后只剩约 150 个非零像素，与「其它白字」无法区分（原型实测 gap 为负）。
 * 保留原始灰度的黑横幅结构才有判别力。
 *
 * 性能：屏幕统一等比降到 180 宽；模板按 1080→180 的同比例缩小并预生成 3 个尺度；
 * 只在下半区搜索、步长 2；ΣI / ΣI² 用 Long 积分图，单帧峰值约 20M 乘加，
 * 门控后典型帧 10~40ms，每 1.8s 一次无负担。
 */
class ZnccTemplateDetector(
    template: Bitmap,
    threshold: Float = DEFAULT_THRESHOLD
) : VisualDetector {

    /** 运行时可调，界面改写后立即作用于下一帧；限定在合理区间防止误设。 */
    @Volatile
    override var hitThreshold: Float = threshold.coerceIn(0.40f, 0.95f)

    private val releaseThreshold: Float
        get() = (hitThreshold - HYSTERESIS).coerceAtLeast(0.05f)

    private class Gray(val w: Int, val h: Int, val px: IntArray)

    private class Template(
        val w: Int,
        val h: Int,
        val px: IntArray,
        val sT: Double,
        val varT: Double,
        val n: Int,
        val scale: Float
    )

    /** 两张 Long 积分图：ΣI 与 ΣI²（ΣI² 全图可达 4.68e9，必须 Long）。 */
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

    private var templates: List<Template> = emptyList()

    override var isReady: Boolean = false
        private set
    override var templateInfo: String = "模板未加载"
        private set

    init {
        try {
            templates = buildTemplates(toGray(template))
            isReady = templates.isNotEmpty()
            templateInfo = if (isReady) {
                "上下文增强 ZNCC ｜ ${templates.joinToString("/") { "${it.w}×${it.h}" }} ｜ " +
                    "暗背景门控 ｜ 默认阈值 ${(hitThreshold * 100).roundToInt()}%"
            } else {
                "模板有效像素过少，检测未启用"
            }
        } catch (e: Throwable) {
            templateInfo = "模板加载失败：${e.javaClass.simpleName}"
        }
    }

    override fun detect(screen: Bitmap): DetectionResult {
        if (!isReady) return DetectionResult(false, 0f, 0, 0, "模板未就绪：$templateInfo")
        var small: Bitmap? = null
        return try {
            val targetW = SCREEN_WIDTH
            val targetH = (screen.height.toLong() * targetW / screen.width).toInt().coerceAtLeast(1)
            small = Bitmap.createScaledBitmap(screen, targetW, targetH, true)
            val argb = IntArray(targetW * targetH)
            small.getPixels(argb, 0, targetW, 0, 0, targetW, targetH)
            val gray = IntArray(targetW * targetH)
            var dark = 0
            var total = 0L
            var max = 0
            for (i in argb.indices) {
                val c = argb[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val v = (r * 77 + g * 150 + b * 29) shr 8
                gray[i] = v
                total += v
                if (v > max) max = v
                if (v < 12) dark++
            }
            val g = Gray(targetW, targetH, gray)

            // 全黑自检在【原始灰度】上做，且必须带 max<40：提示条有白色文字（255），
            // 绝不会被误判；高通后再判会把提示条本身当成截屏失败（原型 5/5 漏检）。
            val mean = total.toDouble() / gray.size
            val nearlyBlack = dark.toFloat() / gray.size > 0.97f && mean < 8.0 && max < 40
            if (nearlyBlack) {
                return DetectionResult(
                    false, 0f, 0, 0,
                    "截图近乎全黑（可能 FLAG_SECURE 防截屏 / 息屏）", true
                )
            }

            val integ = Integral(g.w, g.h).apply { build(g) }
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
                        // 门控前置：上下邻带不够黑就跳过，省掉最贵的点积。
                        if (meanContext(integ, x, y, t.w, t.h, g.h) <= CTX_GATE_T) {
                            val s = zncc(g, t, x, y, integ)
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
        } finally {
            small?.recycle()
        }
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

    override fun close() {
        templates = emptyList()
        isReady = false
    }

    companion object {
        /** 屏幕统一等比降采样到 180 宽；模板按 1080→180 的同比例生成。 */
        private const val SCREEN_WIDTH = 180
        private const val TEMPLATE_SCALE = 1.0 / 6.0

        /** 上下文增强：左右各补 20%、上下各补 50% 的零黑边。 */
        private const val PAD_X_RATIO = 0.20f
        private const val PAD_Y_RATIO = 0.50f

        /** 三个匹配尺度，对应增强模板 76×15 / 95×19 / 114×22。 */
        private val SCALES = listOf(0.8f, 1.0f, 1.2f)

        /** 暗背景门控：邻带平均灰度上限。 */
        private const val CTX_GATE_T = 25.0

        /** 只在下半区搜索（提示条在视频下方）；上半区标题 / 状态栏跳过。 */
        private const val LOWER_START_RATIO = 0.50f
        private const val SEARCH_STEP = 2

        /** 由原型 32 组样本标定：正样本最低 0.784，负样本最高 0.655。 */
        const val DEFAULT_THRESHOLD = 0.72f

        /** 滞回量：释放阈值 = 命中阈值 − 0.08，避免分数在阈值附近抖动导致状态翻转。 */
        const val HYSTERESIS = 0.08f

        /** 从 assets 读取 408×56 的裁剪模板 PNG。 */
        fun fromAssets(context: Context, assetName: String = "visual_template.png"): VisualDetector? {
            return try {
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                val bmp = context.assets.open(assetName)
                    .use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
                val det = ZnccTemplateDetector(bmp)
                bmp.recycle()
                det
            } catch (e: Throwable) {
                null
            }
        }

        private fun toGray(src: Bitmap): Gray {
            val w = src.width
            val h = src.height
            val argb = IntArray(w * h)
            src.getPixels(argb, 0, w, 0, 0, w, h)
            val px = IntArray(w * h)
            for (i in argb.indices) {
                val c = argb[i]
                px[i] = (((c shr 16) and 0xFF) * 77 +
                    ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
            }
            return Gray(w, h, px)
        }

        /** 内容块 → 补零黑边 → 按 1/6 缩小 → 3 个尺度。 */
        private fun buildTemplates(base: Gray): List<Template> {
            val padX = (base.w * PAD_X_RATIO).roundToInt()
            val padY = (base.h * PAD_Y_RATIO).roundToInt()
            val ew = base.w + padX * 2
            val eh = base.h + padY * 2
            val enhanced = IntArray(ew * eh)
            for (y in 0 until base.h) {
                System.arraycopy(base.px, y * base.w, enhanced, (y + padY) * ew + padX, base.w)
            }
            val base1 = resize(Gray(ew, eh, enhanced),
                (ew * TEMPLATE_SCALE).roundToInt().coerceAtLeast(8),
                (eh * TEMPLATE_SCALE).roundToInt().coerceAtLeast(2))
            return SCALES.mapNotNull { s ->
                val w = (base1.w * s).roundToInt().coerceAtLeast(8)
                val h = (base1.h * s).roundToInt().coerceAtLeast(2)
                makeTemplate(resize(base1, w, h), s)
            }
        }

        private fun resize(src: Gray, w: Int, h: Int): Gray {
            val out = IntArray(w * h)
            for (y in 0 until h) {
                val sy = ((y + 0.5f) * src.h / h - 0.5f).coerceIn(0f, (src.h - 1).toFloat())
                val y0 = sy.toInt()
                val y1 = (y0 + 1).coerceAtMost(src.h - 1)
                val fy = sy - y0
                for (x in 0 until w) {
                    val sx = ((x + 0.5f) * src.w / w - 0.5f).coerceIn(0f, (src.w - 1).toFloat())
                    val x0 = sx.toInt()
                    val x1 = (x0 + 1).coerceAtMost(src.w - 1)
                    val fx = sx - x0
                    val a = src.px[y0 * src.w + x0] * (1f - fx) + src.px[y0 * src.w + x1] * fx
                    val b = src.px[y1 * src.w + x0] * (1f - fx) + src.px[y1 * src.w + x1] * fx
                    out[y * w + x] = (a * (1f - fy) + b * fy).roundToInt().coerceIn(0, 255)
                }
            }
            return Gray(w, h, out)
        }

        private fun makeTemplate(g: Gray, scale: Float): Template? {
            val n = g.w * g.h
            var sT = 0.0
            var sT2 = 0.0
            for (v in g.px) {
                sT += v
                sT2 += v.toDouble() * v
            }
            val varT = (sT2 - sT * sT / n).coerceAtLeast(0.0)
            if (varT <= 1e-6) return null
            return Template(g.w, g.h, g.px, sT, varT, n, scale)
        }
    }
}
