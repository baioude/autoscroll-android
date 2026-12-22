package com.autoscroll.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout

/**
 * 商品 / 服务页（支付宝开放平台「APP 支付」审核截图第 2 张）。
 *
 * 独立 Activity，从首页「会员服务」入口 startActivity 进入；本页只负责把
 * 服务名称、经营内容、三档套餐明细、每档权益、支付方式与价格一次性讲清楚，
 * 不创建订单、不判定支付结果。点「立即购买」把 plan / 金额 / 天数经 Intent
 * 传给 PaymentConfirmActivity，由后者确认后再回调 MainActivity 的既有下单链路。
 */
class MemberStoreActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 与 MainActivity 一致：确保 ApiClient 有应用上下文，页面才能显示服务状态。
        ApiClient.init(this)
        val root = StoreUi.scaffold(
            this,
            "会员服务 · 套餐与价格",
            "${MemberPlans.SERVICE_NAME} ｜ 支付方式：${MemberPlans.PAYMENT_METHOD}"
        )
        addServiceCard(root)
        addBenefitsCard(root)
        addPlansCard(root)
        addNoticeCard(root)
    }

    /** 服务名称与经营内容：让审核方一眼看出「卖什么、怎么付」。 */
    private fun addServiceCard(root: LinearLayout) {
        val card = StoreUi.card(this)
        card.addView(StoreUi.sectionLabel(this, "服务名称与经营内容"), StoreUi.matchWrap(this))
        card.addView(
            StoreUi.body(this, "服务名称：${MemberPlans.SERVICE_NAME}", 15f),
            StoreUi.matchWrap(this)
        )
        card.addView(
            StoreUi.body(this, "经营内容：${MemberPlans.SERVICE_DESC}", 13f),
            StoreUi.matchWrap(this)
        )
        card.addView(
            StoreUi.body(
                this,
                "售卖形式：本 App 内按天数购买会员时长（虚拟商品），付款成功后由服务端确认并开通会员权益。",
                12f
            ),
            StoreUi.matchWrap(this)
        )
        card.addView(
            StoreUi.body(this, "支付方式：${MemberPlans.PAYMENT_METHOD}", 14f),
            StoreUi.matchWrap(this)
        )
        root.addView(card, StoreUi.matchWrap(this))
    }

    /** 三档通用的会员权益概述。 */
    private fun addBenefitsCard(root: LinearLayout) {
        val card = StoreUi.card(this)
        card.addView(StoreUi.sectionLabel(this, "会员权益（三档通用）"), StoreUi.matchWrap(this))
        card.addView(
            StoreUi.body(this, MemberPlans.COMMON_BENEFITS, 12f),
            StoreUi.matchWrap(this)
        )
        card.addView(
            StoreUi.body(this, "三档仅有效期与价格不同：周卡 7 天、月卡 30 天、年卡 365 天。", 12f),
            StoreUi.matchWrap(this)
        )
        root.addView(card, StoreUi.matchWrap(this))
    }

    /** 三档套餐明细 + 每档「立即购买」按钮。 */
    private fun addPlansCard(root: LinearLayout) {
        val card = StoreUi.card(this)
        card.addView(StoreUi.sectionLabel(this, "会员套餐与价格"), StoreUi.matchWrap(this))
        card.addView(
            StoreUi.body(this, MemberPlans.priceSummary(), 12f),
            StoreUi.matchWrap(this)
        )
        for (plan in MemberPlans.ALL) {
            card.addView(
                StoreUi.sectionLabel(this, MemberPlans.priceLine(plan)),
                StoreUi.matchWrap(this)
            )
            card.addView(
                StoreUi.body(
                    this,
                    "有效期 ${plan.days} 天 ｜ 价格 ${plan.priceYuan} 元 ｜ 支付方式：支付宝",
                    13f
                ),
                StoreUi.matchWrap(this)
            )
            card.addView(StoreUi.body(this, plan.benefits, 11f), StoreUi.matchWrap(this))

            val buyButton = StoreUi.primaryButton(this, "立即购买 · ${plan.priceYuan} 元")
            buyButton.setOnClickListener {
                val intent = Intent(this@MemberStoreActivity, PaymentConfirmActivity::class.java)
                    .putExtra(PaymentConfirmActivity.EXTRA_PLAN, plan.code)
                    .putExtra(PaymentConfirmActivity.EXTRA_AMOUNT_YUAN, plan.priceYuan)
                    .putExtra(PaymentConfirmActivity.EXTRA_DAYS, plan.days)
                startActivity(intent)
            }
            card.addView(buyButton, StoreUi.matchWrap(this))
        }
        root.addView(card, StoreUi.matchWrap(this))
    }

    /** 订单与发货口径说明，避免把本页误读成已付款页面。 */
    private fun addNoticeCard(root: LinearLayout) {
        val card = StoreUi.card(this)
        card.addView(StoreUi.sectionLabel(this, "购买说明"), StoreUi.matchWrap(this))
        card.addView(
            StoreUi.body(
                this,
                "本页仅展示商品与价格，不产生订单号、不伪造付款结果；订单由服务端创建，" +
                    "是否到账以服务端支付宝异步通知与订单状态查询为准。",
                11f
            ),
            StoreUi.matchWrap(this)
        )
        root.addView(card, StoreUi.matchWrap(this))
    }
}
