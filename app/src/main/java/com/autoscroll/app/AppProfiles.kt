package com.autoscroll.app

/**
 * 四个固定目标 App 的专属预设。
 *
 * 设计目标：用户不必配置关键词 / 模式 / 目标 App 启用保存，装上开无障碍即可用。
 * 包名来自官方应用商店分发页与多来源交叉核对（2026-12）：
 * - 红果免费短剧 com.phoenix.read
 * - 红果免费漫剧 com.kylin.read（原「咸柠免费短剧」升级而来）
 * - 抖音 com.ss.android.ugc.aweme
 * - 汽水音乐 com.luna.music
 */
object AppProfiles {
    const val MODE_DRAMA_READY = "drama_ready"
    const val MODE_DOUYIN_PROGRESS = "douyin_progress"
    const val MODE_TIMED_ACTIONS = "timed_actions"

    const val KEY_HONGGUO_DRAMA = "hongguo_drama"
    const val KEY_HONGGUO_COMIC = "hongguo_comic"
    const val KEY_DOUYIN = "douyin"
    const val KEY_QISHUI = "qishui"

    data class Profile(
        val key: String,
        val name: String,
        val mode: String,
        val defaultPackage: String,
        val hint: String,
        /** 该功能尚未开发：首屏只展示「待开发，敬请期待」，且不启用任何自动滑动逻辑。 */
        val comingSoon: Boolean = false
    )

    val ALL: List<Profile> = listOf(
        Profile(
            KEY_HONGGUO_DRAMA, "红果免费短剧", MODE_DRAMA_READY, "com.phoenix.read",
            "出现「上滑继续观看短剧」提示条时自动向上滑动（本版用截屏图像识别，不读文字）"
        ),
        Profile(
            KEY_HONGGUO_COMIC, "红果免费漫剧", MODE_DRAMA_READY, "com.kylin.read",
            "与短剧相同：出现上滑提示条时自动向上滑动（截屏图像识别）"
        ),
        Profile(
            KEY_DOUYIN, "抖音", MODE_DOUYIN_PROGRESS, "com.ss.android.ugc.aweme",
            "待开发，敬请期待", comingSoon = true
        ),
        Profile(
            KEY_QISHUI, "汽水音乐", MODE_TIMED_ACTIONS, "com.luna.music",
            "按标记点与动作序列循环执行：等若干秒 → 点标记点 / 在标记点向上或向下滑"
        )
    )

    fun byKey(key: String): Profile? = ALL.firstOrNull { it.key == key }

    /** 是否属于「待开发，敬请期待」的功能；UI 与执行链路共用同一口径。 */
    fun isComingSoon(key: String): Boolean =
        ALL.firstOrNull { it.key == key }?.comingSoon ?: false

    fun defaultPackage(key: String): String =
        ALL.firstOrNull { it.key == key }?.defaultPackage ?: ""

    /** 用当前保存的包名反查 profile；未匹配返回 null。 */
    fun match(packageName: String, resolve: (String) -> String): Profile? {
        if (packageName.isEmpty()) return null
        return ALL.firstOrNull { resolve(it.key) == packageName }
    }

    /**
     * 短剧 / 漫剧的可上滑文案。只对「视频下方区域」的文本做判定，
     * 避免顶部标题、常驻按钮、弹幕文字误触发。
     */
    val DRAMA_READY_PHRASES: List<String> = listOf(
        "上滑继续观看短剧", "上滑继续看短剧", "上滑观看短剧", "上滑看短剧",
        "上滑继续观看", "继续观看短剧", "继续看短剧",
        "上滑继续看下一集", "上滑看下一集", "上滑继续", "上滑解锁",
        "上划继续看下一集", "滑动看下一集", "上滑播放下一集"
    )

    /** 文本节点顶部位于屏幕该比例以下，才算「视频下方」。 */
    const val LOWER_AREA_RATIO = 0.50f
}
