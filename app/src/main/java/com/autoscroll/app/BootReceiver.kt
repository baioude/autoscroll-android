package com.autoscroll.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机 / 升级广播的「轻量登记」。
 *
 * 本 App 此前的 receiver 是 exported=false 的 no-op：BOOT_COMPLETED 是系统发出的
 * 跨应用广播，exported=false 会被部分 ROM 判定为不接收外部来源（含系统）的隐式
 * 广播而直接拦截；厂商「自启动管理」列表又正是按「能否被开机广播拉起」枚举应用，
 * 于是用户根本找不到「自动滑动助手」的自启动开关。现改为 exported=true 并补齐
 * 多个到达时机，同时做最小动作。
 *
 * 边界（刻意保守）：
 * - 不启动 Activity、不发通知（除非只读检查发现无障碍已被关闭）、不弹窗、
 *   不读写网络、不申请权限、不改识别循环生命周期；广播接收器主线程约 10s 超时，
 *   这里只做登记 + 拉起已有前台服务 + 一次只读检查，立刻返回。
 * - 必须由用户在「后台保活」卡里显式开启 keepAliveArmed 才动作；默认 false，
 *   绝不擅自开机自启动、绝不代替用户改任何系统设置。
 * - 不声明 directBootAware / 不监听 LOCKED_BOOT_COMPLETED：本 App 的授权与配置
 *   都在凭据加密存储里，解锁前读取会失败，等 BOOT_COMPLETED 才是正确时机。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context?.applicationContext ?: return
        if (intent?.action !in ACCEPTED_ACTIONS) return
        val prefs = Prefs(ctx)
        // 门禁语义完全不变：开关未开时不启动任何组件、不发通知、不读写网络。
        // 只补一条诊断，让界面能区分「广播根本没到」与「广播到了但用户没开 App 内开关」。
        if (!prefs.keepAliveArmed) {
            prefs.lastBootSkippedAtMillis = System.currentTimeMillis()
            return
        }
        prefs.lastBootRecoveryAtMillis = System.currentTimeMillis()
        try {
            // 恢复常驻通知与无障碍状态监听；该服务本身有 START_STICKY 与既有门禁。
            ForegroundController.ensureStarted(ctx)
        } catch (e: Throwable) {
            // 部分 ROM 在开机窗口禁止后台启动前台服务，静默失败不影响开机流程。
        }
        try {
            // 首帧只读检查：若系统未把无障碍服务重新绑定，给出可点击的恢复引导。
            AccessibilityStateObserver(ctx).checkNow()
        } catch (e: Throwable) {
        }
    }

    companion object {
        /** 只接受系统侧到达时机；QUICKBOOT_POWERON 为部分厂商快速开机广播。 */
        private val ACCEPTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
    }
}
