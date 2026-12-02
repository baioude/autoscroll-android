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
}
