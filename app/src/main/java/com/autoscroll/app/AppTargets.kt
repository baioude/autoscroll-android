package com.autoscroll.app

/**
 * 一个预置或自定义的目标应用。
 *
 * @param name 界面上显示的简短名称
 * @param packageName Android 包名，作为唯一标识
 * @param defaultIntervalSeconds 定时模式下的默认间隔秒数
 * @param note 需要用户注意的说明文字
 */
data class TargetApp(
    val name: String,
    val packageName: String,
    val defaultIntervalSeconds: Int,
    val note: String = ""
)

/**
 * 单个目标应用的个性化配置。
 *
 * @param mode 取值见 [AppTargets.MODE_FOLLOW] / [MODE_TIMED] / [MODE_SMART] / [MODE_DRAMA]
 */
data class TargetConfig(
    val packageName: String,
    val enabled: Boolean = false,
    val intervalSeconds: Int = 15,
    val mode: String = AppTargets.MODE_FOLLOW
)

/** 预置应用清单与全局常量。 */
object AppTargets {
    /** 跟随全局模式单选框的选择。 */
    const val MODE_FOLLOW = "follow"

    /** 定时滑动模式：按固定秒数上滑，适合普通短视频。 */
    const val MODE_TIMED = "timed"

    /** 智能识别模式：命中播放结束关键词时上滑一次。 */
    const val MODE_SMART = "smart"

    /**
     * 短剧广告模式：按「正片播放 → 广告倒计时 → 广告结束可上滑」三态精确控制。
     * 只有在广告播完、界面出现「上滑继续看下一集」时才上滑，正片与广告期间绝不滑动。
     */
    const val MODE_DRAMA = "drama"

    /**
     * 定时 / 智能模式使用的广告关键词。
     * 注意：「免广告」是短剧界面的常驻按钮，不能当作广告信号，
     * 判定前会先按 [DEFAULT_EXCLUDE_KEYWORDS] 剔除这类干扰词。
     */
    const val DEFAULT_AD_KEYWORDS = "广告,推广,剩余,秒,跳过广告,跳过,赞助,立即购买"

    /** 智能模式使用的播放结束关键词。 */
    const val DEFAULT_END_KEYWORDS = "重播,重新播放,再看一遍,再看一集,下一集,继续观看"

    /**
     * 短剧广告模式：可上滑关键词。
     * 命中即表示「广告已播完，可以上滑看下一集 / 继续看短剧」，这是三态中唯一允许滑动的信号。
     * 同时覆盖「下一集」与「短剧」两类文案：部分广告流程不播倒计时，直接给出
     * 「上滑继续观看短剧」，此时应立即上滑，不要求先经历「秒后」等待态。
     * 全部包含「上滑 / 上划 / 滑动」等动作词，避免与「7 秒后可继续看下一集」混淆。
     * 若目标 App 文案不同，请在界面上按实际文字修改。
     */
    const val DEFAULT_READY_KEYWORDS =
        "上滑继续看下一集,上滑继续看,上滑看下一集,上滑看下集,上滑继续," +
            "上划继续看下一集,上划看下一集,滑动看下一集,上滑解锁,上滑播放下一集," +
            "上滑继续观看短剧,上滑继续看短剧,上滑观看短剧,上滑看短剧,上滑继续观看," +
            "继续观看短剧,继续看短剧,上滑解锁下一集,上滑继续下一集,上滑观看下一集"

    /**
     * 短剧广告模式：倒计时 / 广告进行中关键词。
     * 命中即表示「正片即将结束或广告尚未播完」，此时绝不滑动，否则广告白看。
     * 刻意不使用裸「广告」二字，因为「免广告」按钮在正片、广告中、广告结束三个界面都存在。
     * 也不含「观看广告 / 看完广告」：那是正片与广告结束页都常驻的入口按钮，不是倒计时；
     * 若把它算作等待态，会压住「上滑继续观看短剧」导致永不滑动。
     */
    const val DEFAULT_AD_WAIT_KEYWORDS =
        "秒后,秒后进入广告,秒后可继续,秒后可继续看,广告剩余,广告倒计时," +
            "广告播放中,广告结束后"

    /**
     * 从窗口文本中剔除的常驻干扰词。
     * 短剧界面顶部常驻「免广告 >」按钮，若把它当成广告信号，
     * 会导致「上滑继续看下一集」出现时仍被判定为广告态而永不滑动。
     */
    const val DEFAULT_EXCLUDE_KEYWORDS =
        "免广告,开通会员免广告,会员免广告,去广告,关闭广告,跳过广告,广告关闭"

    /** 广告等待态超时兜底秒数：超时仍未出现可上滑提示时补滑一次，防止卡死。 */
    const val DEFAULT_AD_WAIT_TIMEOUT_SECONDS = 180

    /**
     * 预置包名清单。
     * 红果免费短剧中国版包名为 com.phoenix.read；若渠道版本不同请在界面添加自定义包名。
     * 抖音内看免费短剧、以及红果短剧 App，都适用「短剧广告」模式。
     */
    val PRESET_TARGETS: List<TargetApp> = listOf(
        TargetApp("抖音", "com.ss.android.ugc.aweme", 15, "抖音内看免费短剧时请用「短剧广告」模式"),
        TargetApp("红果免费短剧", "com.phoenix.read", 20, "中国版包名；若无效请添加自定义包名"),
        TargetApp("快手", "com.smile.gifmaker", 15),
        TargetApp("微信视频号", "com.tencent.mm", 15, "视频号位于微信内，需在视频号页面使用"),
        TargetApp("哔哩哔哩", "tv.danmaku.bili", 20),
        TargetApp("番茄小说(非短剧)", "com.dragon.read", 20, "这是小说阅读App，不是红果短剧；仅供自定义参考")
    )
}
