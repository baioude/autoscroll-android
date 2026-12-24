package com.autoscroll.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

/** 服务端授权的档位信息，字段与登录/验证/兑换/订单状态接口返回一致。 */
data class ServerLicense(
    val valid: Boolean,
    val type: String,
    val expireAt: Long,
    val serverTime: Long
)

/** 注册接口返回。 */
data class RegisterResult(
    val token: String,
    val deviceId: String
)

/** 登录接口返回。license 可能为空，表示服务器上还没有授权记录。 */
data class LoginResult(
    val token: String,
    val license: ServerLicense?
)

/** 授权验证与激活码兑换接口返回。 */
data class LicenseResult(
    val license: ServerLicense
)

/** 下单接口返回。
 *
 * 支付宝渠道走 alipay.trade.app.pay，返回 orderString（SDK PayTask.payV2 入参），
 * 不再产生二维码数据源，此时 payUrl / qrCode 为空串；微信渠道仍返回 code_url。
 */
data class OrderResult(
    val orderNo: String,
    val amountFen: Int,
    val orderString: String,
    val payUrl: String,
    val qrCode: String,
    val expireAt: Long
)

/** 订单状态接口返回。status 取 pending / paid / closed。 */
data class OrderStatusResult(
    val status: String,
    val license: ServerLicense?
)

/** 套餐列表中的单项。 */
data class PlanItem(
    val type: String,
    val days: Int,
    val amountFen: Int,
    val name: String
)

/** 套餐列表接口返回。 */
data class PlansResult(
    val plans: List<PlanItem>
)

/** 业务或网络异常。code 为服务端错误码，本地错误使用负数。 */
class ApiException(val code: Int, message: String) : Exception(message)

/** 异步回调，onSuccess / onError 均在主线程执行。 */
interface ApiCallback<T> {
    fun onSuccess(result: T)
    fun onError(code: Int, message: String)
}

/**
 * 服务端接口客户端。
 *
 * 全部请求使用 HttpURLConnection + org.json，不引入第三方依赖；同步方法供子线程调用，
 * 异步方法自动切到子线程执行网络请求并把结果切回主线程。
 * BASE 地址编译时内置于 ServerConfig.API_BASE_URL；界面无输入入口。
 */
object ApiClient {

    /** 客户端尚未初始化。 */
    const val CODE_NOT_INITIALIZED = -4

    /** 本地配置错误（内置地址为空或格式错误）。 */
    const val CODE_BAD_CONFIG = -1

    /** 服务器返回内容不是预期 JSON。 */
    const val CODE_BAD_RESPONSE = -2

    /** 网络不可达、超时等传输层错误。 */
    const val NETWORK_ERROR = -3

    const val CODE_SUCCESS = 0
    const val CODE_PARAM = 1001
    const val CODE_TOKEN_INVALID = 1002
    const val CODE_CODE_INVALID = 1003
    const val CODE_CODE_USED = 1004
    const val CODE_ORDER_MISSING = 1005
    const val CODE_NOT_PAID = 1006
    const val CODE_SERVER = 2001

    private const val APP_VERSION = "1.9.3-code"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    @Volatile
    private var appContext: Context? = null

    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 在使用任何接口前调用，传入应用上下文即可。 */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** 是否已内置可用的服务器地址（服务是否开通）。 */
    fun isConfigured(): Boolean {
        val context = appContext ?: return false
        return Prefs(context).apiBaseUrl.isNotEmpty()
    }

    /** 注册设备。请求体包含设备 ID、平台与 App 版本。 */
    fun register(deviceId: String): RegisterResult {
        val body = JSONObject()
            .put("device_id", deviceId)
            .put("platform", "android")
            .put("app_version", APP_VERSION)
        val json = request("POST", "/auth/register", body = body, auth = false)
        val token = json.optString("token", "")
        if (token.isEmpty()) {
            throw ApiException(CODE_SERVER, "服务器未返回有效令牌，请稍后重试")
        }
        return RegisterResult(token, json.optString("device_id", deviceId))
    }

    fun registerAsync(deviceId: String, callback: ApiCallback<RegisterResult>) {
        async({ register(deviceId) }, callback)
    }

    /** 登录并获取服务器上保存的授权信息。 */
    fun login(deviceId: String): LoginResult {
        val body = JSONObject().put("device_id", deviceId)
        val json = request("POST", "/auth/login", body = body, auth = false)
        val token = json.optString("token", "")
        return LoginResult(token, parseLicense(json.optJSONObject("license")))
    }

    fun loginAsync(deviceId: String, callback: ApiCallback<LoginResult>) {
        async({ login(deviceId) }, callback)
    }

    /** 主动刷新授权状态，到期判断以服务端返回的 server_time 为准。 */
    fun verify(deviceId: String): LicenseResult {
        val body = JSONObject().put("device_id", deviceId)
        val json = request("POST", "/license/verify", body = body)
        return LicenseResult(requireLicense(json))
    }

    fun verifyAsync(deviceId: String, callback: ApiCallback<LicenseResult>) {
        async({ verify(deviceId) }, callback)
    }

    /** 兑换激活码。激活码格式由服务端最终校验，客户端只做简单格式检查。 */
    fun redeem(deviceId: String, code: String): LicenseResult {
        val body = JSONObject()
            .put("device_id", deviceId)
            .put("code", code)
        val json = request("POST", "/activation/redeem", body = body)
        return LicenseResult(requireLicense(json))
    }

    fun redeemAsync(deviceId: String, code: String, callback: ApiCallback<LicenseResult>) {
        async({ redeem(deviceId, code) }, callback)
    }

    /** 创建支付订单。channel 取 wechat 或 alipay；支付宝返回 order_string。 */
    fun createOrder(deviceId: String, plan: String, channel: String): OrderResult {
        val body = JSONObject()
            .put("device_id", deviceId)
            .put("plan", plan)
            .put("channel", channel)
        val json = request("POST", "/order/create", body = body)
        return OrderResult(
            orderNo = json.optString("order_no", ""),
            amountFen = json.optInt("amount_fen", 0),
            orderString = json.optString("order_string", ""),
            payUrl = json.optString("pay_url", ""),
            qrCode = json.optString("qr_code", ""),
            expireAt = json.optLong("expire_at", 0L)
        )
    }

    /**
     * 取支付宝 APP 支付 order_string（alipay.trade.app.pay 已签名订单参数串）。
     *
     * 复用同一次下单结果，不会重复创建订单；空串按服务端数据异常处理，避免把空串
     * 交给 PayTask 后静默失败。客户端只负责唤起，支付结果以服务端异步通知为准。
     */
    fun appPayOrderString(result: OrderResult): String {
        if (result.orderString.isEmpty()) {
            throw ApiException(CODE_BAD_RESPONSE, "服务器未返回支付宝支付参数，请稍后重试")
        }
        return result.orderString
    }

    fun createOrderAsync(
        deviceId: String,
        plan: String,
        channel: String,
        callback: ApiCallback<OrderResult>
    ) {
        async({ createOrder(deviceId, plan, channel) }, callback)
    }

    /** 查询订单状态。GET 参数使用 query string，仍需携带 Bearer token。 */
    fun orderStatus(deviceId: String, orderNo: String): OrderStatusResult {
        val query = mapOf("order_no" to orderNo, "device_id" to deviceId)
        val json = request("GET", "/order/status", query = query)
        return OrderStatusResult(
            status = json.optString("status", "pending"),
            license = parseLicense(json.optJSONObject("license"))
        )
    }

    fun orderStatusAsync(
        deviceId: String,
        orderNo: String,
        callback: ApiCallback<OrderStatusResult>
    ) {
        async({ orderStatus(deviceId, orderNo) }, callback)
    }

    /**
     * 下载订单二维码图片。
     *
     * 该接口返回 image/png 二进制，不走统一的 JSON 解析；地址拼接、超时与 Bearer token 规则
     * 与其他受保护接口一致。业务错误（1005 等）通过响应体的 JSON 解析后抛出。
     */
    fun fetchQrCode(deviceId: String, orderNo: String): Bitmap {
        val context = appContext ?: throw ApiException(CODE_NOT_INITIALIZED, "网络客户端尚未初始化")
        val base = Prefs(context).apiBaseUrl.trim().trimEnd('/')
        if (base.isEmpty()) {
            throw ApiException(CODE_BAD_CONFIG, "授权服务暂不可用，请稍后再试")
        }
        if (!base.startsWith("https://", ignoreCase = true) &&
            !base.startsWith("http://", ignoreCase = true)
        ) {
            throw ApiException(CODE_BAD_CONFIG, "内置服务地址配置不正确，请联系管理员")
        }
        val query = "order_no=${URLEncoder.encode(orderNo, "UTF-8")}" +
            "&device_id=${URLEncoder.encode(deviceId, "UTF-8")}"

        var connection: HttpURLConnection? = null
        try {
            connection = URL("$base/order/qrcode?$query").openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.useCaches = false
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "image/png")
            connection.setRequestProperty("Cache-Control", "no-store")
            val token = Prefs(context).deviceToken
            if (token.isEmpty()) {
                throw ApiException(CODE_TOKEN_INVALID, "登录状态已失效，请稍后重试")
            }
            connection.setRequestProperty("Authorization", "Bearer $token")

            val responseCode = connection.responseCode
            if (responseCode != 200) {
                val raw = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw errorFromBody(raw, responseCode)
            }

            val contentType = connection.getHeaderField("Content-Type").orEmpty()
            val bytes = connection.inputStream.use { it.readBytes() }
            // 服务端业务错误统一为 HTTP 200 + application/json，必须按 Content-Type 分支处理。
            if (contentType.contains("json", ignoreCase = true)) {
                throw errorFromJsonBody(
                    String(bytes, Charsets.UTF_8),
                    "服务器未返回有效二维码图片，请稍后重试"
                )
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bitmap == null) {
                // Content-Type 配置异常或旧版本服务端返回 JSON 时，仍按业务错误解析文案。
                throw errorFromJsonBody(
                    String(bytes, Charsets.UTF_8),
                    "服务器未返回有效二维码图片，请稍后重试"
                )
            }
            return bitmap
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException(NETWORK_ERROR, readableNetworkError(e))
        } finally {
            connection?.disconnect()
        }
    }

    fun fetchQrCodeAsync(deviceId: String, orderNo: String, callback: ApiCallback<Bitmap>) {
        async({ fetchQrCode(deviceId, orderNo) }, callback)
    }

    /** 图片接口的非 200 响应体可能是 JSON 错误，按统一错误码解析。 */
    private fun errorFromBody(raw: String, responseCode: Int): ApiException {
        return errorFromJsonBody(raw, httpMessage(responseCode), httpCode(responseCode))
    }

    /** 解析统一 JSON 错误体；解析失败时使用传入的本地兜底文案与错误码。 */
    private fun errorFromJsonBody(
        raw: String,
        fallbackMessage: String,
        fallbackCode: Int = CODE_BAD_RESPONSE
    ): ApiException {
        if (raw.isEmpty()) return ApiException(fallbackCode, fallbackMessage)
        return try {
            val json = JSONObject(raw)
            val code = json.optInt("code", -1)
            val message = json.optString("msg", "")
            ApiException(if (code > 0) code else fallbackCode, message.ifEmpty { fallbackMessage })
        } catch (e: JSONException) {
            ApiException(fallbackCode, fallbackMessage)
        }
    }

    /** 连通性检查，无需 token。 */
    fun health(): Boolean {
        val json = request("GET", "/health", auth = false)
        return json.optInt("code", -1) == CODE_SUCCESS
    }

    fun healthAsync(callback: ApiCallback<Boolean>) {
        async({ health() }, callback)
    }

    /** 获取服务端套餐列表。接口允许匿名访问，传无效 token 反而会得到 1002，因此不带鉴权头。 */
    fun plans(): PlansResult {
        val json = request("GET", "/plans", auth = false)
        val items = json.optJSONArray("plans")
        val result = mutableListOf<PlanItem>()
        if (items != null) {
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                result.add(
                    PlanItem(
                        type = item.optString("type", ""),
                        days = item.optInt("days", 0),
                        amountFen = item.optInt("amount_fen", 0),
                        name = item.optString("name", "")
                    )
                )
            }
        }
        return PlansResult(result)
    }

    fun plansAsync(callback: ApiCallback<PlansResult>) {
        async({ plans() }, callback)
    }

    /** 把同步调用放到线程池，再把结果或异常切回主线程。 */
    private fun <T> async(call: () -> T, callback: ApiCallback<T>) {
        executor.execute {
            try {
                val result = call()
                mainHandler.post { callback.onSuccess(result) }
            } catch (e: ApiException) {
                val message = e.message ?: defaultMessage(e.code)
                mainHandler.post { callback.onError(e.code, message) }
            } catch (e: Exception) {
                val message = readableNetworkError(e)
                mainHandler.post { callback.onError(NETWORK_ERROR, message) }
            }
        }
    }

    /** 执行 HTTP 请求并解析统一的 {code, ...} 响应体。 */
    private fun request(
        method: String,
        path: String,
        body: JSONObject? = null,
        query: Map<String, String>? = null,
        auth: Boolean = true
    ): JSONObject {
        val context = appContext ?: throw ApiException(CODE_NOT_INITIALIZED, "网络客户端尚未初始化")
        val base = Prefs(context).apiBaseUrl.trim().trimEnd('/')
        if (base.isEmpty()) {
            throw ApiException(CODE_BAD_CONFIG, "授权服务暂不可用，请稍后再试")
        }
        if (!base.startsWith("https://", ignoreCase = true) &&
            !base.startsWith("http://", ignoreCase = true)
        ) {
            throw ApiException(CODE_BAD_CONFIG, "内置服务地址配置不正确，请联系管理员")
        }

        val queryString = if (query.isNullOrEmpty()) {
            ""
        } else {
            val builder = StringBuilder("?")
            var first = true
            for ((key, value) in query) {
                if (!first) builder.append('&')
                builder.append(URLEncoder.encode(key, "UTF-8"))
                builder.append('=')
                builder.append(URLEncoder.encode(value, "UTF-8"))
                first = false
            }
            builder.toString()
        }

        var connection: HttpURLConnection? = null
        try {
            val url = URL("$base$path$queryString")
            connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = method
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.useCaches = false
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "application/json")
            if (auth) {
                val token = Prefs(context).deviceToken
                if (token.isEmpty()) {
                    throw ApiException(CODE_TOKEN_INVALID, "登录状态已失效，请稍后重试")
                }
                connection.setRequestProperty("Authorization", "Bearer $token")
            }
            if (method == "POST") {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val payload = (body?.toString() ?: "{}").toByteArray(Charsets.UTF_8)
                connection.outputStream.use { it.write(payload) }
            }

            val responseCode = connection.responseCode
            val stream = if (responseCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (raw.isEmpty()) {
                throw ApiException(httpCode(responseCode), httpMessage(responseCode))
            }

            val json = try {
                JSONObject(raw)
            } catch (e: JSONException) {
                throw ApiException(CODE_BAD_RESPONSE, "服务返回内容不是有效 JSON，请稍后重试")
            }

            if (responseCode !in 200..299) {
                val serverCode = json.optInt("code", -1)
                val serverMsg = json.optString("msg", "")
                val finalCode = if (serverCode > 0) serverCode else httpCode(responseCode)
                val finalMessage = serverMsg.ifEmpty { httpMessage(responseCode) }
                throw ApiException(finalCode, finalMessage)
            }

            val resultCode = json.optInt("code", -1)
            if (resultCode != CODE_SUCCESS) {
                val message = json.optString("msg", "").ifEmpty { defaultMessage(resultCode) }
                throw ApiException(resultCode, message)
            }
            return json
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException(NETWORK_ERROR, readableNetworkError(e))
        } finally {
            connection?.disconnect()
        }
    }

    /** 从响应中取 license，缺失时视为服务端数据异常。 */
    private fun requireLicense(json: JSONObject): ServerLicense {
        return parseLicense(json.optJSONObject("license"))
            ?: throw ApiException(CODE_BAD_RESPONSE, "服务器未返回授权信息，请稍后重试")
    }

    private fun parseLicense(value: JSONObject?): ServerLicense? {
        if (value == null) return null
        return ServerLicense(
            valid = value.optBoolean("valid", false),
            type = value.optString("type", ""),
            expireAt = value.optLong("expire_at", 0L),
            serverTime = value.optLong("server_time", 0L)
        )
    }

    /** HTTP 4xx/5xx 转为业务错误码，401/403 按 token 失效处理。 */
    private fun httpCode(responseCode: Int): Int {
        return when (responseCode) {
            401, 403 -> CODE_TOKEN_INVALID
            in 400..499 -> CODE_PARAM
            in 500..599 -> CODE_SERVER
            else -> CODE_BAD_RESPONSE
        }
    }

    private fun httpMessage(responseCode: Int): String {
        return when (responseCode) {
            401, 403 -> "登录状态已失效，请稍后重试"
            in 400..499 -> "服务拒绝请求（HTTP $responseCode），请稍后重试"
            in 500..599 -> "服务器暂时不可用（HTTP $responseCode），请稍后重试"
            else -> "服务器响应异常（HTTP $responseCode）"
        }
    }

    /** 服务端未给出 msg 时使用统一的中文提示。 */
    private fun defaultMessage(code: Int): String {
        return when (code) {
            CODE_SUCCESS -> "操作成功"
            CODE_PARAM -> "请求参数错误，请检查设备信息或服务器配置"
            CODE_TOKEN_INVALID -> "登录状态已失效，请稍后重试"
            CODE_CODE_INVALID -> "激活码无效，请检查后重试"
            CODE_CODE_USED -> "激活码已被使用，请更换激活码"
            CODE_ORDER_MISSING -> "订单不存在，请重新下单"
            CODE_NOT_PAID -> "订单尚未支付，请完成支付后再查询"
            CODE_SERVER -> "服务器错误，请稍后重试"
            CODE_BAD_CONFIG -> "授权服务暂不可用或配置异常，请稍后再试"
            CODE_BAD_RESPONSE -> "服务返回数据格式不正确，请稍后重试"
            NETWORK_ERROR -> "网络不可达，请检查手机网络或稍后重试"
            CODE_NOT_INITIALIZED -> "网络客户端尚未初始化"
            else -> "请求失败（错误码 $code），请稍后重试"
        }
    }

    /** 将底层网络异常转换为不泄露敏感信息的中文提示。 */
    private fun readableNetworkError(error: Exception): String {
        return when (error) {
            is SocketTimeoutException -> "连接服务超时，请检查网络或稍后重试"
            is UnknownHostException -> "无法解析服务地址，请检查网络或稍后重试"
            is SSLException -> "HTTPS 证书校验失败，请检查服务器证书配置"
            is SocketException -> "无法连接服务，请检查网络或稍后重试"
            else -> "网络请求失败，请检查网络或稍后重试"
        }
    }
}
