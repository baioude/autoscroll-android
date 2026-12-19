package com.autoscroll.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机广播接收器的「资格声明」。
 *
 * 国产 ROM 的自启动管理白名单通常只列出声明了 RECEIVE_BOOT_COMPLETED 且带静态
 * 广播接收器的应用；本 App 此前只有无障碍服务与前台服务，既无该权限也无 receiver，
 * 用户在厂商「自启动管理 / 省电策略」里根本找不到本 App，无法加白名单。
 *
 * 这里刻意不做任何启动动作：不启动 Activity / Service、不发通知、不弹窗、
 * 不申请权限、不读写配置，也不改变任何识别循环生命周期。识别循环仍只由
 * AutoScrollAccessibilityService.onServiceConnected()、服务侧 5s 时间驱动巡检
 * 与 10min 授权保活负责。这样既满足「被加白名单的资格」，又绝不擅自开机自启动、
 * 不打扰用户、不越权。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        // 有意 no-op：仅提供被厂商自启动管理列出并加白名单的资格。
    }
}
