package com.example.checkin.oauth

import com.example.checkin.data.AccountIdentity
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject

data class TraeWebIdentity(
    val deviceId: String,
    val machineId: String,
    val devicePub: String,
    val devicePriv: String,
)

data class TraeCallbackData(
    val authCode: String,
    val refreshToken: String,
    val uid: String,
    val nickname: String,
    val phoneHint: String,
)

/**
 * Trae 官网 IDE 线 OAuth 授权（PKCE + loopback 回调解析）纯协议层。
 *
 * - 不走网页版 `/login` cookie 谱系；统一走官方桌面端 `https://www.trae.cn/authorization`。
 * - `client_id` 用 IDE 线 `ono9krqynydwx5`，`auth_from=trae`（与 App 现有签到 `req_source=1` 自洽）。
 * - 回调解析支持 `authCodeInfo`（PKCE 授权码）与 `refreshToken` / `userJwt` 直传两种形态。
 */
object TraeWebOAuth {
    const val AUTHORIZE_URL = "https://www.trae.cn/authorization"
    const val CALLBACK_PORT = 17388
    const val CLIENT_ID = "ono9krqynydwx5"
    const val APP_VERSION = "3.4.45"
    const val PLUGIN_VERSION = "2.3.125734"

    private val credMarkers = setOf("authCodeInfo", "code", "accessToken", "access_token", "refreshToken", "refresh_token", "userJwt")

    fun newIdentity(): TraeWebIdentity {
        val rnd = SecureRandom()
        val did = (rnd.nextInt(9) + 1).toString() + (1..15).map { rnd.nextInt(10) }.joinToString("")
        val (priv, pub) = TraeDeviceProof.generateKeyPairPem()
        // machine_id 官方为 32 位 hex：直接用 hex 编码保证纯 32 hex
        val hexMid = (1..32).map { "0123456789abcdef"[rnd.nextInt(16)] }.joinToString("")
        return TraeWebIdentity(did, hexMid, pub, priv)
    }

    fun pkcePair(): Pair<String, String> {
        val bytes = ByteArray(48).also { SecureRandom().nextBytes(it) }
        val verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return verifier to challenge
    }

    fun buildAuthorizeUrl(
        identity: TraeWebIdentity,
        codeChallenge: String,
        port: Int = CALLBACK_PORT,
        appVersion: String = APP_VERSION,
        pluginVersion: String = PLUGIN_VERSION,
        clientId: String = CLIENT_ID,
    ): String {
        val cb = "http://127.0.0.1:$port/authorize"
        val params = listOf(
            "login_version" to "1",
            "auth_from" to "trae",
            "login_channel" to "native_ide",
            "plugin_version" to pluginVersion,
            "auth_type" to "local",
            "client_id" to clientId,
            "redirect" to "0",
            "login_trace_id" to hexRandom(16),
            "auth_callback_url" to cb,
            "machine_id" to identity.machineId,
            "device_id" to identity.deviceId,
            "x_device_id" to identity.deviceId,
            "x_machine_id" to identity.machineId,
            "x_device_brand" to "PC",
            "x_device_type" to "Windows",
            "x_os_version" to "10.0.19045",
            "x_app_version" to appVersion,
            "x_app_type" to "stable",
            "code_challenge" to codeChallenge,
            "code_challenge_method" to "S256",
            "channel_name" to "common",
        )
        return AUTHORIZE_URL + "?" + params.joinToString("&") { (k, v) -> "${pctEncode(k)}=${pctEncode(v)}" }
    }

    fun isHttpOrHttps(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val t = url.trim().lowercase()
        return t.startsWith("http://") || t.startsWith("https://")
    }

    fun isLoopbackCallbackUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val low = url.trim().lowercase()
        return low.startsWith("http://127.0.0.1:") || low.startsWith("http://127.0.0.1/") || low.startsWith("http://localhost:")
    }

    fun parseCallback(rawInput: String): TraeCallbackData? {
        val s = rawInput.trim().trim('"').trim('\'').trim()
        if (s.isBlank()) return null
        val rawQuery = when {
            s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true) ->
                try { java.net.URI(s).rawQuery.orEmpty() }
                catch (e: Exception) { s.substringAfter("?", "").substringBefore("#") }
            s.contains("?") -> s.substringAfter("?").substringBefore("#")
            else -> s.trimStart('?').substringBefore("#")
        }
        val params = decodeQuery(rawQuery)
        if (params.keys.none { it in credMarkers }) return null

        var authCode = ""
        val rawAc = params["authCodeInfo"].orEmpty()
        if (rawAc.isNotBlank()) {
            try {
                val o = JSONObject(rawAc)
                authCode = o.optString("AuthCode").ifBlank { o.optString("authCode") }.trim()
            } catch (e: Exception) {
                // authCodeInfo 解析失败时不静默吞掉：若后面也没有 code，将由上层报「回调解析失败」
            }
        }
        if (authCode.isBlank()) authCode = params["code"].orEmpty().trim()

        var refresh = listOf("refreshToken", "refresh_token", "RefreshToken")
            .mapNotNull { params[it]?.trim()?.trim('"')?.takeIf { v -> v.isNotBlank() } }
            .firstOrNull().orEmpty()
        if (refresh.isBlank()) {
            params["userJwt"]?.let { uj ->
                try {
                    val o = JSONObject(uj)
                    refresh = o.optString("RefreshToken").ifBlank { o.optString("refreshToken") }.trim()
                } catch (e: Exception) { }
            }
        }

        var uid = params["UserID"].orEmpty()
        var nick = ""
        var hint = ""
        params["userInfo"]?.let { ui ->
            try {
                val o = JSONObject(ui)
                uid = uid.ifBlank { o.optString("UserID").ifBlank { o.optString("uid") } }
                for (k in listOf("ScreenName", "NickName", "nickname", "nickName")) {
                    val v = o.optString(k, "").trim()
                    if (v.isNotBlank()) { nick = v; break }
                }
                hint = maskPhone(o.optString("NonPlainTextMobile", ""))
            } catch (e: Exception) { }
        }
        if (nick.isBlank()) nick = params["userName"].orEmpty()

        if (authCode.isBlank() && refresh.isBlank()) {
            // 只有 userJwt.Token 老 token 或只有 userInfo 而没有凭据：不当作成功
            return null
        }
        return TraeCallbackData(authCode, refresh, uid, nick, hint)
    }

    fun decodeQuery(rawQuery: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (pair in rawQuery.split("&")) {
            if (pair.isBlank()) continue
            var s = pair
            repeat(3) {
                val next = percentDecodeOnce(s)
                if (next == s) return@repeat
                s = next
            }
            val idx = s.indexOf('=')
            if (idx >= 0) out[s.substring(0, idx)] = s.substring(idx + 1) else out[s] = ""
        }
        return out
    }

    /** 只解码 %XX（连续字节合并按 UTF-8 解码），绝不把字面量 '+' 改成空格。 */
    fun percentDecodeOnce(input: String): String {
        val out = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            if (input[i] == '%' && i + 2 < input.length) {
                val bytes = ByteArrayOutputStream()
                while (i + 2 < input.length && input[i] == '%') {
                    val hi = Character.digit(input[i + 1], 16)
                    val lo = Character.digit(input[i + 2], 16)
                    if (hi < 0 || lo < 0) break
                    bytes.write((hi shl 4) or lo)
                    i += 3
                }
                if (bytes.size() > 0) {
                    out.append(String(bytes.toByteArray(), Charsets.UTF_8))
                    continue
                }
            }
            out.append(input[i])
            i++
        }
        return out.toString()
    }

    private fun pctEncode(value: String): String {
        val sb = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if ((c in 0x41..0x5A) || (c in 0x61..0x7A) || (c in 0x30..0x39) || c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code) {
                sb.append(c.toChar())
            } else {
                sb.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 0x0F])
            }
        }
        return sb.toString()
    }

    private fun hexRandom(count: Int): String {
        val chars = "0123456789abcdef"
        val r = SecureRandom()
        return (1..count).map { chars[r.nextInt(16)] }.joinToString("")
    }

    private fun maskPhone(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        val digits = s.filter { it.isDigit() }
        return if (digits.length >= 7) digits.take(3) + "**" + digits.takeLast(2) else ""
    }

    fun phoneTailOrFallback(phoneHint: String, userId: String): String =
        phoneHint.ifBlank { AccountIdentity.traeHint("", userId) }
}
