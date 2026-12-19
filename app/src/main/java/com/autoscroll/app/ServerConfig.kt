package com.autoscroll.app

/**
 * 服务端授权接口根地址（编译时内置，界面不再提供输入框）。
 *
 * 已接入激活码授权服务：主域 /api 与代理商后台共用同一套服务和数据库，激活码由
 * 代理商在后台发码并领取后交给用户，用户在本 App 输入激活码兑换、服务端统一校验。
 * 应用内「购买会员」走支付宝 APP 支付（服务端 alipay.trade.app.pay 下单并验签），
 * 是否发货以服务端异步通知与查单为准；真实收款需服务端配好支付宝商户凭据。
 * 换域名只需改这一处再发版，无需用户手动配置。
 */
object ServerConfig {
    /** 不带尾斜杠；请求路径由 ApiClient 以 "/xxx" 形式拼接。 */
    const val API_BASE_URL: String = "https://lvdan.icu/api"

    /**
     * 免费功能测试版开关（编译期常量）。
     *
     * true  = 免费测试版：跳过授权与付费校验，全部功能解锁，不发任何网络请求；
     *         仅用于本人真机验证自动滑动 / 短剧三态翻集是否正常工作。
     * false = 激活码授权版：启用服务端设备注册 / 登录 / 验证与激活码兑换，
     *         授权门禁由 LicenseManager.isLicensed 控制；同时展示应用内「购买会员」
     *         入口（仅支付宝 APP 支付），与激活码兑换并存。
     *
     * 切换授权方式需同时做三件事，仅改本常量会让界面与版本号不同步：
     *   ① 把本常量改成目标值；
     *   ② 核对上面的 API_BASE_URL 为已备案 HTTPS 域名 + /api（无尾斜杠）；
     *   ③ 同步 app/build.gradle 的 versionName、ApiClient.APP_VERSION 与页脚版本文案。
     */
    const val FREE_TEST_BUILD: Boolean = false
}
