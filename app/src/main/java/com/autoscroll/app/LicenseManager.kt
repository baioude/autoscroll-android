package com.autoscroll.app

import org.json.JSONException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 授权信息。
 *
 * @param expireMillis 到期时间对应的毫秒时间戳
 * @param source 授权来源描述，仅用于界面展示
 */
data class LicenseInfo(
    val code: String,
    val type: String,
    val expireDate: String,
    val expireMillis: Long,
    val days: Int,
    val source: String = ""
) {
    /** 界面展示用的档位名称。 */
    val typeLabel: String
        get() = when (type) {
            "W" -> "周卡（7 天）"
            "M" -> "月卡（30 天）"
            "Y" -> "年卡（365 天）"
            else -> "未知类型"
        }
}

/** 授权激活结果。 */
data class ActivationResult(
    val success: Boolean,
    val message: String,
    val info: LicenseInfo? = null
)

/** 主界面展示用的授权状态快照。 */
data class LicenseState(
    val licensed: Boolean,
    val info: LicenseInfo?,
    val sourceLabel: String,
    val connection: String,
    val detail: String
)

/**
 * 服务端在线授权管理器。
 *
 * 授权判断以服务端返回的 license.valid 与 server_time / expire_at 为准；缓存只用于短期离线宽限，
 * 超过宽限期必须重新联网验证。旧版离线码的解析函数保留用于兼容历史输入，但不再作为授权依据。
 */
class LicenseManager(private val prefs: Prefs) {

    /** 当前是否处于有效授权期，判断基于服务端缓存与离线宽限期。 */
    val isLicensed: Boolean
        get() {
            // 免费功能测试版：单点放行。界面配置卡、总开关、无障碍引擎、
            // 手势派发前的最后一道门禁都通过本属性判断，无需逐个修改。
            if (ServerConfig.FREE_TEST_BUILD) return true
            val license = cachedLicense() ?: return false
            return isLocallyAllowed(license)
        }

    /** 读取当前缓存的服务端授权信息；没有缓存时返回 null。 */
    fun currentInfo(): LicenseInfo? {
        val license = cachedLicense() ?: return null
        if (license.type.isEmpty() || license.expireAt <= 0L) return null
        return LicenseInfo(
            code = "SERVER",
            type = license.type,
            expireDate = formatExpireTime(license.expireAt),
            expireMillis = license.expireAt * 1000L,
            days = DAYS[license.type] ?: 0,
            source = sourceLabel()
        )
    }

    /** 当前授权来源的中文描述。 */
    fun sourceLabel(): String {
        return when (prefs.licenseSource) {
            SOURCE_ACTIVATION -> "激活码"
            SOURCE_PAYMENT -> "在线支付"
            else -> "未知"
        }
    }

    /** 组装当前状态快照，供界面直接展示。 */
    fun currentState(connection: String = "未连接", detail: String = ""): LicenseState {
        val message = detail.ifEmpty { statusDetail() }
        return LicenseState(
            licensed = isLicensed,
            info = currentInfo(),
            sourceLabel = sourceLabel(),
            connection = connection,
            detail = message
        )
    }

    /** 未发起请求时显示的本地状态说明。 */
    fun statusDetail(): String {
        if (prefs.licenseRevoked) return REVOKED_DETAIL
        if (!ApiClient.isConfigured()) return "授权服务暂不可用，本版不提供应用内购买，请使用激活码"
        if (prefs.deviceToken.isEmpty()) return "服务已连接但尚未完成设备注册，请重启应用重试"
        val license = cachedLicense() ?: return "尚未获取到授权信息，请兑换激活码"
        if (!license.valid) return "服务端记录为未授权，请兑换激活码"
        if (System.currentTimeMillis() > prefs.offlineGraceUntil) {
            return "离线时间超过宽限期，请联网后重新验证"
        }
        return "授权状态已缓存，最近同步于服务端时间 ${formatExpireTime(prefs.lastServerTime)}"
    }

    /**
     * 启动或进入主界面时调用：无 token 先注册，再登录获取授权。
     * 网络失败时使用缓存授权；1002 错误清理 token 后自动重试一次注册与登录。
     */
    /** 登录请求序号，用于丢弃过期的登录响应，避免旧 token 覆盖新 token。 */
    @Volatile
    private var loginRequestId: Int = 0

    fun bootstrap(deviceId: String, callback: (LicenseState) -> Unit) {
        val requestId = ++loginRequestId
        bootstrapInternal(deviceId, true, requestId, callback)
    }

    private fun bootstrapInternal(
        deviceId: String,
        allowRegisterRetry: Boolean,
        requestId: Int,
        callback: (LicenseState) -> Unit
    ) {
        if (!ApiClient.isConfigured()) {
            callback(currentState("未开通", "授权服务暂不可用，本版不提供应用内购买，请使用激活码"))
            return
        }
        if (prefs.deviceToken.isEmpty()) {
            ApiClient.registerAsync(deviceId, object : ApiCallback<RegisterResult> {
                override fun onSuccess(result: RegisterResult) {
                    if (requestId != loginRequestId) return
                    prefs.deviceToken = result.token
                    loginInternal(deviceId, allowRegisterRetry, requestId, callback)
                }

                override fun onError(code: Int, message: String) {
                    if (requestId != loginRequestId) return
                    callback(currentState("连接失败", "设备注册失败：$message"))
                }
            })
            return
        }
        loginInternal(deviceId, allowRegisterRetry, requestId, callback)
    }

    private fun loginInternal(
        deviceId: String,
        allowRegisterRetry: Boolean,
        requestId: Int,
        callback: (LicenseState) -> Unit
    ) {
        ApiClient.loginAsync(deviceId, object : ApiCallback<LoginResult> {
            override fun onSuccess(result: LoginResult) {
                if (requestId != loginRequestId) return
                if (result.token.isEmpty()) {
                    callback(currentState("服务器异常", "服务器未返回有效令牌，请稍后重试"))
                    return
                }
                // 服务端每次 login 都会轮换 token，必须用响应里的新值覆盖旧值。
                prefs.deviceToken = result.token
                val license = result.license
                if (license == null) {
                    clearCachedLicenseOnly()
                    callback(currentState("已连接", "服务器上暂无授权，请兑换激活码"))
                    return
                }
                applyServerLicense(license, currentSource())
                callback(currentState("已连接", "授权状态已同步"))
            }

            override fun onError(code: Int, message: String) {
                if (requestId != loginRequestId) return
                if (code == ApiClient.CODE_TOKEN_INVALID) {
                    prefs.deviceToken = ""
                    if (allowRegisterRetry) {
                        bootstrapInternal(deviceId, false, requestId, callback)
                    } else {
                        callback(currentState("未授权", "登录状态已失效，请稍后重试"))
                    }
                    return
                }
                callback(currentState("离线", "$message；当前使用缓存授权（如有）"))
            }
        })
    }

    /** 定时调用 verify 刷新授权，服务端时间是唯一到期判断依据。 */
    fun refresh(deviceId: String, callback: (LicenseState) -> Unit) {
        if (!ApiClient.isConfigured()) {
            callback(currentState("未开通", "授权服务暂不可用，暂无法刷新授权"))
            return
        }
        if (prefs.deviceToken.isEmpty()) {
            bootstrap(deviceId, callback)
            return
        }
        ApiClient.verifyAsync(deviceId, object : ApiCallback<LicenseResult> {
            override fun onSuccess(result: LicenseResult) {
                applyServerLicense(result.license, currentSource())
                callback(currentState("已连接", "授权状态已刷新"))
            }

            override fun onError(code: Int, message: String) {
                if (code == ApiClient.CODE_TOKEN_INVALID) {
                    prefs.deviceToken = ""
                    bootstrap(deviceId, callback)
                    return
                }
                callback(currentState("连接失败", "$message；当前使用缓存授权（如有）"))
            }
        })
    }

    /** 兑换激活码。成功时立即把服务端 license 写入本地缓存。 */
    fun redeem(deviceId: String, rawCode: String, callback: (ActivationResult) -> Unit) {
        redeemInternal(deviceId, rawCode, true, callback)
    }

    /**
     * 兑换激活码的内部实现。
     *
     * 1002（token 失效，常见于设备注册未完成或 login 轮换 token 的窗口）时清 token，
     * 复用既有 bootstrap 重新注册/登录后自动重试一次兑换；allowTokenRetry 只在此入口
     * 为 true，重试调用传 false，杜绝 1002 递归与重复兑换。bootstrap 沿用 loginRequestId
     * 丢弃过期登录响应，不会用旧 token 覆盖新 token。
     */
    private fun redeemInternal(
        deviceId: String,
        rawCode: String,
        allowTokenRetry: Boolean,
        callback: (ActivationResult) -> Unit
    ) {
        val code = rawCode.trim().uppercase(Locale.US)
        if (code.isEmpty()) {
            callback(ActivationResult(false, "请输入激活码"))
            return
        }
        if (!ApiClient.isConfigured()) {
            callback(ActivationResult(false, "授权服务暂不可用，暂无法兑换激活码"))
            return
        }
        ApiClient.redeemAsync(deviceId, code, object : ApiCallback<LicenseResult> {
            override fun onSuccess(result: LicenseResult) {
                applyServerLicense(result.license, SOURCE_ACTIVATION)
                val info = currentInfo()
                val expire = info?.expireDate ?: "-"
                callback(
                    ActivationResult(
                        true,
                        "激活成功，${info?.typeLabel ?: "授权"}，到期时间 $expire",
                        info
                    )
                )
            }

            override fun onError(code: Int, message: String) {
                if (code == ApiClient.CODE_TOKEN_INVALID && allowTokenRetry) {
                    prefs.deviceToken = ""
                    bootstrap(deviceId) { state ->
                        // 只在 bootstrap 明确成功且写入新 token 时重试；重试时关闭标志，仅一次。
                        if (state.connection == "已连接" && prefs.deviceToken.isNotEmpty()) {
                            redeemInternal(deviceId, rawCode, false, callback)
                        } else {
                            callback(ActivationResult(false, "登录状态已失效，请稍后重试"))
                        }
                    }
                    return
                }
                val text = when (code) {
                    ApiClient.CODE_CODE_INVALID -> "激活码无效，请检查后重试"
                    ApiClient.CODE_CODE_USED -> "激活码已被使用，请更换激活码"
                    ApiClient.CODE_TOKEN_INVALID -> "登录状态已失效，请稍后重试"
                    ApiClient.CODE_SERVER -> "服务器错误，请稍后重试"
                    else -> message
                }
                callback(ActivationResult(false, text))
            }
        })
    }

    /** 支付成功后应用订单状态接口返回的授权信息。 */
    fun applyOrderLicense(license: ServerLicense) {
        applyServerLicense(license, SOURCE_PAYMENT)
    }

    /** 清除本机授权状态（设备 ID 与内置服务地址保留） */
    fun clearLocal() {
        prefs.clearLicenseState()
    }

    /**
     * 解析旧版离线授权码，仅用于兼容历史用户输入与迁移排查。
     * 注意：解析成功不代表已授权，当前版本不会以本地解析结果放行。
     */
    fun parseLegacyCode(rawCode: String): LicenseInfo? {
        val code = rawCode.trim().uppercase(Locale.US)
        return parseLegacy(code)
    }

    /** 保存服务端授权快照，并计算不超过到期时间的离线宽限期。 */
    private fun applyServerLicense(license: ServerLicense, source: String) {
        // 需求 C：必须在 saveLicenseSnapshot() 覆盖旧快照之前读取，用于保守判定「已退款失效」。
        val previous = cachedLicense()
        when {
            license.valid -> prefs.licenseRevoked = false
            source == SOURCE_ACTIVATION && previous?.valid == true -> prefs.licenseRevoked = true
        }
        val json = JSONObject()
            .put("valid", license.valid)
            .put("type", license.type)
            .put("expire_at", license.expireAt)
            .put("server_time", license.serverTime)
            .toString()
        val now = System.currentTimeMillis()
        val graceMs = prefs.offlineGraceHours.coerceIn(1, 720) * HOUR_MS
        val remainingMs = (license.expireAt - license.serverTime)
            .coerceIn(0L, MAX_LICENSE_MS) * 1000L
        val expireWallTime = now + remainingMs
        val graceUntil = minOf(now + graceMs, expireWallTime)
        prefs.saveLicenseSnapshot(
            licenseJson = json,
            serverTime = license.serverTime,
            source = source,
            graceUntil = graceUntil,
            expireMillis = license.expireAt * 1000L
        )
    }

    /** 服务端明确返回无授权时，只清理缓存字段，保留 token 与设备注册信息。 */
    private fun clearCachedLicenseOnly() {
        prefs.cachedLicenseJson = ""
        prefs.lastServerTime = 0L
        prefs.lastSyncWallTime = 0L
        prefs.licenseSource = ""
        prefs.offlineGraceUntil = 0L
    }

    /** 用缓存 license 与服务端时间判断是否可以短期放行。 */
    private fun isLocallyAllowed(license: ServerLicense): Boolean {
        if (!license.valid || license.expireAt <= license.serverTime) return false
        val lastSync = prefs.lastSyncWallTime
        if (lastSync <= 0L) return false
        val now = System.currentTimeMillis()
        // 以最近一次 server_time 为基准推算当前服务端时间，本地时钟只用于计算离线经过时长。
        // serverTime / expireAt 是秒，lastSyncWallTime 与 now 是毫秒，必须先 /1000 才能相加。
        val estimatedServerNow = license.serverTime + maxOf(0L, (now - lastSync) / 1000L)
        if (license.expireAt <= estimatedServerNow) return false
        // 宽限期是唯一允许短暂离线的窗口，超过后必须重新联网验证。
        return now <= prefs.offlineGraceUntil
    }

    /** 读取并解析缓存的授权 JSON。 */
    private fun cachedLicense(): ServerLicense? {
        val raw = prefs.cachedLicenseJson
        if (raw.isEmpty()) return null
        return try {
            val json = JSONObject(raw)
            ServerLicense(
                valid = json.optBoolean("valid", false),
                type = json.optString("type", ""),
                expireAt = json.optLong("expire_at", 0L),
                serverTime = json.optLong("server_time", 0L)
            )
        } catch (e: JSONException) {
            null
        }
    }

    private fun currentSource(): String {
        return if (prefs.licenseSource.isEmpty()) SOURCE_ACTIVATION else prefs.licenseSource
    }

    /** 把秒级时间戳格式化为本地时间文本。 */
    private fun formatExpireTime(seconds: Long): String {
        if (seconds <= 0L) return "-"
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        formatter.timeZone = TimeZone.getDefault()
        return formatter.format(Date(seconds * 1000L))
    }

    /** 解析并完整校验一个旧版离线授权码。 */
    private fun parseLegacy(code: String): LicenseInfo? {
        val parts = code.split("-")
        if (parts.size != 4 || parts[0] != "AS") return null

        val type = parts[1]
        val days = DAYS[type] ?: return null
        val expireDate = parts[2]
        val signature = parts[3]

        if (expireDate.length != 8 || expireDate.any { !it.isDigit() }) return null
        if (signature.length != 6 || signature.any { !it.isDigit() && it !in 'A'..'F' }) return null
        if (calculateSignature(type, expireDate) != signature) return null

        val expireMillis = parseExpireDate(expireDate) ?: return null
        return LicenseInfo(code, type, expireDate, expireMillis, days, "历史离线码（不再生效）")
    }

    /** 把 yyyyMMdd 解析为到期日最后一刻，严格校验日期合法性。 */
    private fun parseExpireDate(value: String): Long? {
        return try {
            val format = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getDefault()
            }
            val date = format.parse(value) ?: return null
            val calendar = Calendar.getInstance().apply {
                time = date
                set(Calendar.HOUR_OF_DAY, 23)
                set(Calendar.MINUTE, 59)
                set(Calendar.SECOND, 59)
                set(Calendar.MILLISECOND, 999)
            }
            calendar.timeInMillis
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val MAGIC = "autoscroll-v1"
        private const val SALT = "autoscroll-offline-v1-9f3c2a7b"
        private const val SOURCE_ACTIVATION = "activate"
        private const val SOURCE_PAYMENT = "pay"
        /** 换码后旧授权被撤销时的专用提示，界面与 statusDetail 共用同一口径。 */
        const val REVOKED_DETAIL = "此激活码已退款失效，请联系代理商获取新激活码后重新兑换"
        private const val HOUR_MS = 60L * 60L * 1000L
        private const val MAX_LICENSE_MS = 3650L * 24L * 60L * 60L
        private val DAYS = mapOf("W" to 7, "M" to 30, "Y" to 365)

        /**
         * 计算旧版 6 位大写十六进制签名。
         * 与 tools/generate_license.py 中的 sign 方法保持一致，仅供历史码解析兼容。
         */
        fun calculateSignature(type: String, expireDate: String): String {
            val message = "$MAGIC|$type|$expireDate"
            val key = SecretKeySpec(SALT.toByteArray(Charsets.UTF_8), "HmacSHA256")
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(key)
            val digest = mac.doFinal(message.toByteArray(Charsets.UTF_8))
            val builder = StringBuilder()
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                if (value < 16) builder.append('0')
                builder.append(value.toString(16).uppercase(Locale.US))
            }
            return builder.toString().take(6)
        }
    }
}
