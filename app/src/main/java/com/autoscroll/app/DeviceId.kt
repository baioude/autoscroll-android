package com.autoscroll.app

import android.content.Context
import android.provider.Settings
import java.util.Locale
import java.util.UUID

/**
 * 设备标识解析结果。
 *
 * @param id 用于绑定服务端授权的稳定设备 ID
 * @param changed 与上次保存的 ID 不一致时为 true，界面应提示用户重新激活
 */
data class DeviceIdResult(val id: String, val changed: Boolean)

/**
 * 生成稳定的设备 ID。
 *
 * 优先使用系统 ANDROID_ID；当系统返回空值或模拟器通用值时，回退到应用内持久化的随机 UUID。
 * 所用 ID 会写入 Prefs，下次启动优先复用，从而避免卸载重装之外的频繁变化。
 */
object DeviceId {

    /** 模拟器与部分定制 ROM 上常见的无效 ANDROID_ID。 */
    private const val GENERIC_ANDROID_ID = "9774d56d682e549c"

    /** 解析设备 ID；首次调用会生成并保存，后续调用检测是否发生变化。 */
    fun resolve(context: Context, prefs: Prefs): DeviceIdResult {
        val androidId = readAndroidId(context)
        val id = if (isValidAndroidId(androidId)) {
            androidId!!.lowercase(Locale.US)
        } else {
            getOrCreateInstallationId(prefs)
        }

        val stored = prefs.deviceId
        val changed = stored.isNotEmpty() && stored != id
        if (stored.isEmpty() || changed) {
            prefs.deviceId = id
        }
        return DeviceIdResult(id, changed)
    }

    /** 读取系统 ANDROID_ID，任何异常都按不可用处理。 */
    private fun readAndroidId(context: Context): String? {
        return try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (e: Exception) {
            null
        }
    }

    private fun isValidAndroidId(value: String?): Boolean {
        return !value.isNullOrEmpty() &&
            value != GENERIC_ANDROID_ID &&
            value.length >= 8
    }

    /** 获取或创建应用内持久化的随机 UUID，作为 ANDROID_ID 不可用时的兜底。 */
    private fun getOrCreateInstallationId(prefs: Prefs): String {
        val saved = prefs.installationId
        if (saved.isNotEmpty()) return saved
        val generated = UUID.randomUUID().toString()
        prefs.installationId = generated
        return generated
    }
}
