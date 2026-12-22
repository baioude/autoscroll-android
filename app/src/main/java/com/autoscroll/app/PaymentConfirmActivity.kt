package com.autoscroll.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.Toast

/**
 * 支付页 / 订单确认页（支付宝开放平台「APP 支付」审核截图第 3 张）。
 *
 * 独立 Activity，由商品页的「立即购买」经 Intent 传入 plan / 金额 / 天数后打开。
 * 本页稳定停留，只有点「确认支付」才会通过 startActivity 回调 MainActivity，
 * 由 MainActivity 复用既有 startPayment() -> startAlipayAppPay() 链路创建订单并
 * 唤起支付宝；本页不复制任何下单、唤起、验签或结果判定代码。
 */
class PaymentConfirmActivity : Activity() {

    companion object {
        const val EXTRA_PLAN = "com.autoscroll.app.store.plan"
        const val EXTRA_AMOUNT_YUAN = "com.autoscroll.app.store.amount_yuan"
        const val EXTRA_DAYS = "com.autoscroll.app.store.days"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ApiClient.init(this)

        val source: Intent? = intent
        val plan = MemberPlans.byCode(source?.getStringExtra(EXTRA_PLAN).orEmpty())
        if (plan == null) {
            // 非法档位码不再静默降级到周卡：给出明确提示并关闭本页，
            // 与 MemberPlans.byCode「找不到返回 null，调用方负责给出明确提示」一致。
            Toast.makeText(this, "套餐信息无效，请返回商品页重新选择", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val amountYuan = source?.getStringExtra(EXTRA_AMOUNT_YUAN).orEmpty()
            .ifEmpty { plan.priceYuan }
        val days = source?.getIntExtra(EXTRA_DAYS, plan.days) ?: plan.days

        val root = StoreUi.scaffold(
            this,
            "确认订单 · 支付宝支付",
            "${MemberPlans.SERVICE_NAME} ｜ 支付方式：${MemberPlans.PAYMENT_METHOD}"
        )
        addOrderCard(root, plan, amountYuan, days)
        addActionCard(root, plan, amountYuan)
    }

    /** 订单信息：套餐、金额、支付方式、订单状态与到账口径。 */
    private fun addOrderCard(
        root: LinearLayout,
        plan: MemberPlan,
        amountYuan: String,
        days: Int
    ) {
        val card = StoreUi.card(this)
        card.addView(StoreUi.sectionLabel(this, "订单信息"), StoreUi.matchWrap(this))
        card.addView(
            StoreUi.body(this, "所购套餐：${plan.name}（${days} 天会员服务）", 16f),
            StoreUi.matchWrap(this)
        )
        card.addView(
            StoreUi.body(this, "金额：$amountYuan 元", 18f),
            StoreUi.matchWrap(this)
        )
        card.addView(
            StoreUi.body(this, "支付方式：${MemberPlans.PAYMENT_METHOD}", 15f),
            StoreUi.matchWrap(this)
        )
        card.addView(
            StoreUi.body(this, "服务内容：${MemberPlans.SERVICE_DESC}", 12f),
            StoreUi.matchWrap(this)
        )
        card.addView(
            StoreUi.body(
                this,
                "订单状态：尚未创建订单。点击「确认支付」后由服务端创建订单并唤起支付宝 App 完成付款。",
                12f
            ),
            StoreUi.matchWrap(this)
        )
        card.addView(
            StoreUi.body(
                this,
                "到账口径：支付宝客户端返回状态只作提示，是否发货一律以服务端" +
                    " /api/pay/alipay/notify 异步通知与 /order/status 查单为准。",
                11f
            ),
            StoreUi.matchWrap(this)
        )
        val ready = ApiClient.isConfigured()
        card.addView(
            StoreUi.body(
                this,
                if (ready) "授权服务状态：已开通，可创建订单" else "授权服务状态：暂不可用，请检查网络或稍后重试",
                12f
            ),
            StoreUi.matchWrap(this)
        )
        root.addView(card, StoreUi.matchWrap(this))
    }

    /** 确认支付按钮：唯一会离开本页的入口，便于稳定截图。 */
    private fun addActionCard(root: LinearLayout, plan: MemberPlan, amountYuan: String) {
        val card = StoreUi.card(this)
        card.addView(StoreUi.sectionLabel(this, "确认并支付"), StoreUi.matchWrap(this))
        card.addView(
            StoreUi.body(
                this,
                "确认无误后点击下方按钮，本 App 会唤起支付宝完成 $amountYuan 元付款；" +
                    "不点击则本页保持不变。",
                12f
            ),
            StoreUi.matchWrap(this)
        )

        val confirmButton = StoreUi.primaryButton(this, "确认支付 · $amountYuan 元")
        confirmButton.textSize = 17f
        confirmButton.setOnClickListener {
            // 只把「用户已确认」这一事件回调给 MainActivity，由它复用既有的
            // 下单与唤起支付宝链路（MainActivity.startPayment 是唯一入口）。
            // CLEAR_TOP + SINGLE_TOP 让既有 MainActivity 实例在 onNewIntent 中接单，
            // 同时清掉本页与商品页，避免栈里残留可回退的支付页。
            val relay = Intent(this@PaymentConfirmActivity, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_PAYMENT_PLAN, plan.code)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(relay)
        }
        card.addView(confirmButton, StoreUi.matchWrap(this))

        val backButton = StoreUi.primaryButton(this, "返回选择套餐")
        backButton.setOnClickListener { finish() }
        card.addView(backButton, StoreUi.matchWrap(this))
        root.addView(card, StoreUi.matchWrap(this))
    }
}
