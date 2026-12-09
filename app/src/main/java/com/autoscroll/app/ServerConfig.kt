package com.autoscroll.app

/**
 * 服务端授权接口根地址（编译时内置，界面不再提供输入框）。
 *
 * 当前留空 = 服务尚未开通，App 会明确提示「服务未开通」并禁用付费入口。
 * 拿到已部署的 HTTPS 域名后，把 https://你的域名/api 填进 API_BASE_URL，
 * 重新打包发版即可，无需用户手动配置；换域名同样只需改这一处再发版。
 */
object ServerConfig {
    const val API_BASE_URL: String = ""

    /**
     * 免费功能测试版开关（编译期常量）。
     *
     * true  = 免费测试版：跳过授权与付费校验，全部功能解锁，不发任何网络请求；
     *         仅用于本人真机验证自动滑动 / 短剧三态翻集是否正常工作。
     * false = 正式付费版：恢复完整的服务端授权逻辑与付费入口。
     *
     * 切回正式版只需把本常量改成 false 并重新打包，其余代码无需改动。
     */
    const val FREE_TEST_BUILD: Boolean = true
}
