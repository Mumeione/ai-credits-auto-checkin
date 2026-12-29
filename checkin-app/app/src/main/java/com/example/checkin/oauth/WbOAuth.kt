package com.example.checkin.oauth

import com.example.checkin.data.Jwt
import com.example.checkin.network.ApiClient
import com.example.checkin.network.HttpResult
import java.util.UUID
import org.json.JSONObject

data class WbAuthSession(
    val state: String,
    val authUrl: String,
    val deviceToken: String = "",
    val deviceTokenAt: Long = 0L,
    val createdAtMs: Long = System.currentTimeMillis(),
)

sealed class WbPollOutcome {
    object Pending : WbPollOutcome()
    data class Ready(
        val access: String,
        val refresh: String,
        val domain: String,
        val session: WbAuthSession,
    ) : WbPollOutcome()
    data class Fatal(val code: Int, val msg: String) : WbPollOutcome()
}

data class WbAccountInfo(
    val uid: String,
    val nickname: String,
    val phoneTail: String,
    val enterpriseId: String = "",
)

sealed class WbAccountFetch {
    data class Ok(val info: WbAccountInfo) : WbAccountFetch()
    object Pending : WbAccountFetch()
    data class Failed(val msg: String) : WbAccountFetch()
}

/**
 * WorkBuddy 官方浏览器授权客户端（auth/state → auth/token 轮询 → login/account）。
 *
 * - platform 固定 `workbuddy`（绝不用 CLI，避免签发 product=cli 高风险身份）。
 * - 无本地回调端口、无 PKCE，纯靠服务端签发的 state 轮询。
 * - HTTP 通过构造参数注入，JVM 单测可直接喂假响应测试码表与请求头。
 */
class WbOAuthClient(
    private val postFn: (url: String, body: String, headers: Map<String, String>) -> HttpResult = { u, b, h ->
        ApiClient.postRaw(u, b, "", h, connectTimeoutSec = 12, readTimeoutSec = 15)
    },
    private val getFn: (url: String, headers: Map<String, String>) -> HttpResult = { u, h ->
        ApiClient.getRaw(u, h, connectTimeoutSec = 12, readTimeoutSec = 15)
    },
) {
    companion object {
        const val API_BASE = "https://copilot.tencent.com"
        const val DOMAIN_HOST = "www.workbuddy.cn"
        const val PLATFORM = "workbuddy"
        const val APP_VERSION = "5.13.2"
        const val BUILTIN_CLI = "2.185.0"
        const val TIMEOUT_MS = 300_000L

        fun headers(
            post: Boolean,
            domain: Boolean,
            customChannel: Boolean,
            noAuth: Boolean,
            deviceToken: String = "",
        ): Map<String, String> {
            val h = LinkedHashMap<String, String>()
            h["Accept"] = "application/json, text/plain, */*"
            if (post) h["Content-Type"] = "application/json"
            h["User-Agent"] = "WorkBuddy/$APP_VERSION WorkBuddy/$APP_VERSION CLI/$BUILTIN_CLI"
            h["X-Product"] = "SaaS"
            h["X-Request-ID"] = UUID.randomUUID().toString().replace("-", "")
            if (domain) h["X-Domain"] = DOMAIN_HOST
            if (customChannel) h["X-Custom-Channel-Id"] = "unknown"
            if (noAuth) h["X-No-Authorization"] = "true"
            h["X-No-User-Id"] = "true"
            h["X-No-Enterprise-Id"] = "true"
            h["X-No-Department-Info"] = "true"
            if (deviceToken.isNotBlank()) h["X-Device-Token"] = deviceToken
            return h
        }

        fun decorateAuthUrl(rawUrl: String, forceLogin: Boolean = true): String {
            val uri = java.net.URI(rawUrl)
            val pairs = mutableListOf<Pair<String, String>>()
            uri.query.orEmpty().split("&").filter { it.isNotBlank() }.forEach { p ->
                val k = p.substringBefore("=")
                val v = p.substringAfter("=", "")
                pairs.add(k to v)
            }
            val keys = pairs.map { it.first }.toMutableList()
            fun ensure(k: String, v: String) {
                if (!keys.contains(k)) {
                    keys.add(k)
                    pairs.add(k to v)
                }
            }
            ensure("version", APP_VERSION)
            ensure("loginSessionId", UUID.randomUUID().toString())
            if (forceLogin) ensure("force_login", "1")
            val enc: (String) -> String = { s ->
                java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
            }
            val query = pairs.joinToString("&") { (k, v) ->
                // v 可能已编码（如 state 中的保留字符），对 value 原样保留避免二次编码 state
                "$k=${if (k == "version" || k == "loginSessionId" || k == "force_login") enc(v) else v}"
            }
            return "${uri.scheme}://${uri.authority}${uri.path}?$query"
        }

        fun profileFromJwt(access: String): WbAccountInfo {
            val uid = Jwt.wbSub(access).orEmpty()
            val nick = Jwt.wbNickname(access).orEmpty()
            val pref = Jwt.wbPreferredUsername(access).orEmpty()
            val tail = if (pref.length >= 4 && pref.all { it.isDigit() }) pref.takeLast(4) else ""
            return WbAccountInfo(uid, nick, tail)
        }
    }

    fun startSession(deviceToken: String = "", forceLogin: Boolean = true): WbAuthSession {
        val url = "$API_BASE/v2/plugin/auth/state?platform=$PLATFORM"
        val resp = postFn(url, "{}", headers(true, domain = true, customChannel = true, noAuth = true, deviceToken = deviceToken))
        val j = parseJson(resp.body) ?: throw IllegalStateException("申请授权链接失败：HTTP ${resp.code} 非 JSON 响应")
        if (resp.code != 200 || j.optInt("code") != 0) {
            throw IllegalStateException("申请授权链接被拒（HTTP ${resp.code}，code=${j.optInt("code")}）：${j.optString("msg")}")
        }
        val data = j.optJSONObject("data") ?: throw IllegalStateException("auth/state 响应缺少 data")
        val state = data.optString("state", "").trim()
        val authUrl = data.optString("authUrl", "").trim()
        if (state.isBlank() || authUrl.isBlank()) throw IllegalStateException("auth/state 未返回 state 或 authUrl")
        return WbAuthSession(
            state = state,
            authUrl = decorateAuthUrl(authUrl, forceLogin),
            deviceToken = deviceToken,
            deviceTokenAt = if (deviceToken.isNotBlank()) System.currentTimeMillis() else 0L,
        )
    }

    fun pollOnce(session: WbAuthSession): WbPollOutcome {
        val url = "$API_BASE/v2/plugin/auth/token?state=" + encodeParam(session.state)
        val resp = getFn(
            url,
            headers(false, domain = false, customChannel = false, noAuth = true, deviceToken = session.deviceToken),
        )
        val j = parseJson(resp.body)
        if (j == null) {
            return if (resp.code >= 500 || resp.code == 429) WbPollOutcome.Pending
            else WbPollOutcome.Fatal(resp.code, "轮询响应非 JSON（HTTP ${resp.code}）")
        }
        val code = j.optInt("code", -1)
        val msg = j.optString("msg").ifBlank { j.optString("message") }
        if (resp.code == 200 && code == 0) {
            val data = j.optJSONObject("data")
            val access = data?.optString("accessToken", "").orEmpty().trim()
            val refresh = data?.optString("refreshToken", "").orEmpty().ifBlank { data?.optString("refresh_token", "").orEmpty() }.trim()
            if (access.isBlank() || refresh.isBlank()) {
                return WbPollOutcome.Fatal(-1, "授权接口未返回完整 accessToken/refreshToken")
            }
            val domain = normalizeDomain(data?.optString("domain", "") ?: "")
            return WbPollOutcome.Ready(access, refresh, domain, session)
        }
        if (code == 11217) return WbPollOutcome.Pending // RetryFetchToken：继续轮询
        if (code == 12005 || code == 11212 || code == 11216) {
            return WbPollOutcome.Fatal(code, msg.ifBlank { "登录被上游许可策略拒绝（code=$code）" })
        }
        if (resp.code == 429 || resp.code >= 500) return WbPollOutcome.Pending
        return WbPollOutcome.Fatal(code, msg.ifBlank { "获取登录 token 失败（HTTP ${resp.code}, code=$code）" })
    }

    fun fetchAccountOnce(access: String, state: String): WbAccountFetch {
        val url = "$API_BASE/v2/plugin/login/account?state=" + encodeParam(state)
        val h = headers(false, domain = true, customChannel = false, noAuth = false).toMutableMap()
        h["Authorization"] = "Bearer $access"
        val resp = try {
            getFn(url, h)
        } catch (e: Exception) {
            return WbAccountFetch.Pending
        }
        val j = parseJson(resp.body) ?: return WbAccountFetch.Failed("账号信息响应不是 JSON")
        val code = j.optInt("code", -1)
        if (code == 12151) return WbAccountFetch.Pending // RetryFetchAccount：账号信息还在落库
        if (code == 0) {
            val data = j.optJSONObject("data")
            val uid = data?.optString("uid", "").orEmpty()
            if (data != null && uid.isNotBlank()) {
                val phone = data.optString("phoneNumber", "").filter { it.isDigit() }
                val tail = if (phone.length >= 4) phone.takeLast(4) else ""
                return WbAccountFetch.Ok(
                    WbAccountInfo(
                        uid = uid,
                        nickname = data.optString("nickname", ""),
                        phoneTail = tail,
                        enterpriseId = data.optString("enterpriseId", ""),
                    )
                )
            }
        }
        return WbAccountFetch.Failed(j.optString("msg").ifBlank { "code=$code" })
    }

    private fun parseJson(body: String): JSONObject? = try {
        if (body.isBlank()) null else JSONObject(body)
    } catch (e: Exception) {
        null
    }

    private fun normalizeDomain(raw: String): String {
        val d = raw.trim().trimEnd('/')
        if (d.isBlank()) return API_BASE
        return if (d.startsWith("http://") || d.startsWith("https://")) d else "https://$d"
    }

    private fun encodeParam(v: String): String =
        java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
