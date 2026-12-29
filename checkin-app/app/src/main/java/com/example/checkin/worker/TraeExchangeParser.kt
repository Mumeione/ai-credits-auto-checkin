package com.example.checkin.worker

import com.example.checkin.oauth.TraeDeviceProof
import org.json.JSONObject

/** Trae ExchangeToken 的结构化结果（与签到状态/领取的 sealed class 分开，避免触发 when 穷尽改动）。 */
sealed class TraeExchangeResult {
    data class Success(val access: String, val refresh: String) : TraeExchangeResult()

    /** RT 明确失效/被轮换/被吊销（如 20101）：只能重新授权，自动签到可隔离。 */
    data class Revoked(val code: Int, val msg: String) : TraeExchangeResult()

    /** 服务端要求设备证明（20405）而当前凭据没有可用设备密钥。 */
    data class NeedDeviceProof(val msg: String) : TraeExchangeResult()

    /** 其它业务拒绝（参数/设备不匹配/拒绝续期等）：本轮不可重试硬刷，但不误判成 20101 吊销。 */
    data class Rejected(val code: Int, val msg: String) : TraeExchangeResult()

    /** 网络异常、超时、429/5xx 或非 JSON 网关错误：值得稍后重试，绝不改 authState。 */
    data class Transient(val msg: String) : TraeExchangeResult()
}

/**
 * ExchangeToken 请求构造与响应解析（纯 Kotlin，集中处理 `ResponseMetadata.Error` 字符串码）。
 * 官方端点错误码常在 `ResponseMetadata.Error.Code`（字符串，如 `"20101"`）里，不能只看顶层 `code`。
 */
object TraeExchangeParser {
    const val EXCHANGE_URL = "https://api.trae.cn/trae/api/v3/oauth/ExchangeToken"
    const val EXCHANGE_PATH = "/trae/api/v3/oauth/ExchangeToken"
    const val LEGACY_EXCHANGE_URL = "https://api.trae.com.cn/cloudide/api/v3/trae/oauth/ExchangeToken"
    const val OAUTH_APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8"

    fun buildDeviceInfo(
        deviceId: String,
        machineId: String,
        publicPem: String,
        appVersion: String,
        platformCode: String = "IDE_PC",
    ): JSONObject = JSONObject().apply {
        put("DeviceID", deviceId)
        put("MachineID", machineId)
        put("PlatformCode", platformCode)
        put("DeviceType", "PC")
        put("DeviceName", "android-pc")
        put("DeviceModel", "PC")
        put("ClientVersion", appVersion)
        put("DevicePublicKey", publicPem)
        put("DeviceBrand", "PC")
        put("DeviceCPU", "")
        put("OSInfo", "Windows")
        put("OSVersion", "10.0.19045")
    }

    fun buildRefreshBodyWithProof(
        refreshToken: String,
        clientId: String,
        appVersion: String,
        identity: TraeDeviceInfoInput,
        timestampSec: Long,
        nonce: String,
    ): JSONObject {
        val msg = TraeDeviceProof.buildRefreshMessage(
            "POST", EXCHANGE_PATH, clientId, refreshToken, timestampSec, nonce,
        )
        val sig = TraeDeviceProof.signBase64(identity.devicePriv, msg)
        return JSONObject().apply {
            put("ClientID", clientId)
            put("ClientSecret", "")
            put("RefreshToken", refreshToken)
            put("DeviceInfo", buildDeviceInfo(identity.deviceId, identity.machineId, identity.devicePub, appVersion, identity.platformCode))
            put("DeviceProof", JSONObject().apply {
                put("Signature", sig)
                put("Timestamp", timestampSec)
                put("Nonce", nonce)
            })
            put("IDEVersion", appVersion)
        }
    }

    fun exchangeHeaders(deviceId: String, appVersion: String, includeEmptyCloudideToken: Boolean): Map<String, String> {
        val h = linkedMapOf(
            "Content-Type" to "application/json",
            "Accept" to "*/*",
            "User-Agent" to "Trae/$appVersion",
            "x-device-id" to deviceId,
            "x-app-id" to OAUTH_APP_ID,
            "x-platform-code" to "IDE_PC",
        )
        if (includeEmptyCloudideToken) {
            // 官方与参考实现实测：该头必须存在且值为空串（缺了报 20403）。值必须原样传空串，不能过滤空值。
            h["x-cloudide-token"] = ""
        }
        return h
    }

    fun parse(httpCode: Int, body: String): TraeExchangeResult {
        val json: JSONObject = (try {
            if (body.isBlank()) null else JSONObject(body)
        } catch (e: Exception) {
            null
        }) ?: return TraeExchangeResult.Transient("HTTP $httpCode 响应不是合法 JSON")

        // 1) 优先看 ResponseMetadata.Error（Trae 网关标准错误信封，Code 是字符串）
        val meta = json.optJSONObject("ResponseMetadata")
        val errObj = meta?.optJSONObject("Error")
        val errCodeStr = errObj?.let { if (it.has("Code") && !it.isNull("Code")) it.optString("Code") else "" }.orEmpty()
        if (errCodeStr.isNotBlank() && errCodeStr != "0") {
            val codeInt = errCodeStr.toIntOrNull() ?: -1
            val errData = errObj?.optJSONObject("Data")
            val innerMsg = errData?.optString("__Message.error").orEmpty()
            val rawMsg = errObj?.optString("Message").orEmpty().ifBlank { innerMsg }
            return classifyError(httpCode, codeInt, rawMsg, forceHttpBusy = httpCode == 429 || (httpCode >= 500 && codeInt != 20101))
        }

        // 2) 兼容顶层 code / message 结构
        if (json.has("code") && json.optInt("code", 0) != 0) {
            val c = json.optInt("code")
            val m = json.optString("message").ifBlank { json.optString("msg") }
            return classifyError(httpCode, c, m, forceHttpBusy = httpCode == 429 || httpCode >= 500)
        }

        // 3) 成功：兼容 Result / data / 顶层与多套字段名
        val res = json.optJSONObject("Result") ?: json.optJSONObject("data") ?: json
        val access = firstNonBlank(res, listOf("Token", "AccessToken", "accessToken", "access_token", "token"))
        val refresh = firstNonBlank(res, listOf("RefreshToken", "refreshToken", "refresh_token"))
        if (access.isNotBlank() && refresh.isNotBlank()) return TraeExchangeResult.Success(access, refresh)
        if (access.isNotBlank() && refresh.isBlank()) {
            return TraeExchangeResult.Rejected(-1, "ExchangeToken 未返回新 RefreshToken，为保护续期链已拒绝落盘")
        }
        return TraeExchangeResult.Rejected(-1, "ExchangeToken 响应缺少 Token（HTTP $httpCode）")
    }

    private fun classifyError(httpCode: Int, code: Int, rawMsg: String, forceHttpBusy: Boolean): TraeExchangeResult {
        val msg = rawMsg.trim()
        val low = msg.lowercase()
        return when {
            code == 20101 || (low.contains("invalid_grant") && low.contains("revoked")) || low.contains("refresh token is invalid") ->
                TraeExchangeResult.Revoked(code, msg.ifBlank { "refresh token invalid (code=$code)" })

            code == 20405 || low.contains("device proof required") ->
                TraeExchangeResult.NeedDeviceProof(msg.ifBlank { "服务端要求设备证明（20405）" })

            forceHttpBusy || code == 429 || httpCode == 429 ->
                TraeExchangeResult.Transient(msg.ifBlank { "HTTP $httpCode 限流/繁忙" })

            else -> TraeExchangeResult.Rejected(code, msg.ifBlank { "code=$code" })
        }
    }

    private fun firstNonBlank(o: JSONObject, keys: List<String>): String {
        for (k in keys) {
            val v = o.optString(k, "").trim()
            if (v.isNotBlank()) return v
        }
        return ""
    }
}

data class TraeDeviceInfoInput(
    val deviceId: String,
    val machineId: String,
    val devicePub: String,
    val devicePriv: String,
    val platformCode: String = "IDE_PC",
)
