package com.autoscroll.app

/**
 * 会员套餐的**展示口径**，供首页入口、商品 / 服务页、支付确认页共用。
 *
 * 这里只是文案与档位映射，不参与创建订单、不参与支付结果判定；
 * 实际下单仍由 MainActivity.startPayment() 走服务端 /order/create，
 * 到账一律以服务端异步通知与 /order/status 查单为准。
 * code 与服务端 /plans 的 W / M / Y 保持一致。
 */
data class MemberPlan(
    val code: String,
    val name: String,
    val days: Int,
    val priceYuan: String,
    val amountFen: Int,
    val benefits: String
)

/** 三档套餐与经营内容的唯一数据源，避免多页面各写一份造成口径不一致。 */
object MemberPlans {

    const val SERVICE_NAME = "自动滑动助手会员服务"

    const val SERVICE_DESC =
        "短剧 / 短视频播完自动切换的会员订阅服务：按天购买会员时长，" +
            "付费开通后在本 App 内使用自动切换等功能，属于虚拟会员服务商品。"

    const val PAYMENT_METHOD = "支付宝（APP 支付）"

    const val COMMON_BENEFITS =
        "短剧 / 漫剧播完自动切换、汽水音乐动作序列、定时兜底、" +
            "实时识别诊断、后台保活设置引导。"

    val ALL: List<MemberPlan> = listOf(
        MemberPlan(
            code = "W",
            name = "周卡",
            days = 7,
            priceYuan = "2.8",
            amountFen = 280,
            benefits = "7 天会员有效期；含 $COMMON_BENEFITS"
        ),
        MemberPlan(
            code = "M",
            name = "月卡",
            days = 30,
            priceYuan = "5.8",
            amountFen = 580,
            benefits = "30 天会员有效期；含 $COMMON_BENEFITS"
        ),
        MemberPlan(
            code = "Y",
            name = "年卡",
            days = 365,
            priceYuan = "18.8",
            amountFen = 1880,
            benefits = "365 天会员有效期；含 $COMMON_BENEFITS"
        )
    )

    /** 按档位码取套餐；找不到返回 null，调用方负责给出明确提示，不静默降级。 */
    fun byCode(code: String): MemberPlan? = ALL.firstOrNull { it.code == code }

    /** 统一的「名称 · 天数 · 价格」短标签。 */
    fun priceLine(plan: MemberPlan): String =
        "${plan.name} · ${plan.days} 天 · ${plan.priceYuan} 元"

    /** 价格汇总文案，首页入口与商品页共用。 */
    fun priceSummary(): String =
        "套餐价格：周卡 7 天 2.8 元 / 月卡 30 天 5.8 元 / 年卡 365 天 18.8 元"
}
