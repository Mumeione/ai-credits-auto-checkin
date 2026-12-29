package com.example.checkin.worker

import com.example.checkin.data.Jwt
import com.example.checkin.network.ApiClient
import com.example.checkin.network.HttpResult
import org.json.JSONObject
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import javax.net.ssl.SSLHandshakeException

enum class WbRevokeReason {
    REFRESH_TOKEN_REVOKED, SESSION_REVOKED, SESSION_NOT_FOUND, SESSION_EXPIRED, OTHER
}

sealed class WbRefreshResult {
    data class Success(val access: String, val refresh: String) : WbRefreshResult()

    /** 确认 12153（或明确的 session/refresh token revoked）：整条 token family 已死，不可重试。 */
    data class SessionRevoked(val code: Int, val reason: WbRevokeReason, val rawMsg: String) : WbRefreshResult()

    /** 其它业务拒绝（非 12153 的 401/403 或业务码）：本轮不刷，但不等同于确认死链，下次仍可正常走状态接口。 */
    data class Rejected(val code: Int, val msg: String) : WbRefreshResult()

    object MissingRefreshToken : WbRefreshResult()

    /** 网络超时/连接中断/429/5xx：稍后重试；绝不立即拿同一枚旧 RT 重发（防重放吊销）。 */
    data class Transient(val msg: String) : WbRefreshResult()
}

typealias WbPostHttpFn = (
    url: String,
    body: String,
    authHeader: String,
    extraHeaders: Map<String, String>,
    connectSec: Long,
    readSec: Long,
) -> HttpResult

/**
 * WorkBuddy 接口层：refreshToken 续期 + 跨调用方共用的响应判定。
 *
 * 口径与历史约定：
 * - 续期 `POST https://copilot.tencent.com/v2/plugin/auth/token/refresh`，body `{}`，
 *   凭据走 `X-Refresh-Token` + `X-Auth-Refresh-Source: plugin`（不带 Authorization，保持线上已验证行为）。
 * - 每次续期都会轮换 RT，拿到新 token **必须立即由调用方原子写回 store**。
 * - 防自伤重放（12153 的首要诱因）：
 *   1. 网络层只对「明确未连上服务器」（UnknownHost / ConnectException / SSLHandshake）重试 1 次；
 *      **读超时 SocketTimeoutException 绝不立即重发旧 RT**（服务端可能已消费旧 RT 并签发了新 RT）；
 *   2. HTTP 429/5xx 不当场重发 RT，记为 Transient 交给上层 10 分钟节奏。
 */
object WorkBuddyApi {

    private const val REFRESH_URL = "https://copilot.tencent.com/v2/plugin/auth/token/refresh"
    private const val REVOKED_CODE = 12153
    private val AUTH_CODES = setOf(401, 403)

    /**
     * 鉴权失败判定：HTTP 状态码、业务码（含 12153 吊销）或文案（token / 登录 / 未授权 / session revoked）任一命中。
     *
     * @param json 响应体解析结果，解析失败（非 JSON）时传 null。
     *   **调用方必须传入 [parseJson] 的结果**，不要图省事传 null——传 null 时只剩 HTTP 码一条路径，
     *   「HTTP 200 + 业务码 401 / 12153」这类响应会漏判，随后还会带着失效 Token 发写请求。
     */
    fun isAuthFailure(resp: HttpResult, json: JSONObject?): Boolean {
        if (resp.code in AUTH_CODES) return true
        if (json == null) return false
        val code = json.optInt("code")
        if (code in AUTH_CODES || code == REVOKED_CODE) return true
        if (code == 0 || code == 200) return false
        val msg = json.optString("msg").ifBlank { json.optString("message") }
        return msg.contains("token", ignoreCase = true) ||
            msg.contains("登录") || msg.contains("未授权") ||
            msg.contains("unauthorized", ignoreCase = true) ||
            msg.contains("session revoked", ignoreCase = true)
    }

    /**
     * 用 refreshToken 换新 accessToken。返回值携带完整失败原因（12153 吊销 / 拒绝 / 瞬时网络）。
     * 默认参数走真实 ApiClient；测试可注入 fake http / sleeper。
     */
    fun refreshToken(
        refreshToken: String,
        deviceToken: String = "",
        sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) },
        http: WbPostHttpFn = { url, body, auth, headers, cSec, rSec ->
            ApiClient.postRaw(url, body, auth, headers, cSec, rSec)
        },
    ): WbRefreshResult {
        if (refreshToken.isBlank()) return WbRefreshResult.MissingRefreshToken
        val headers = mutableMapOf(
            "X-Refresh-Token" to refreshToken,
            "X-Auth-Refresh-Source" to "plugin",
            "Content-Type" to "application/json",
        )
        if (isValidDeviceToken(deviceToken)) headers["X-Device-Token"] = deviceToken

        var attempt = 0
        while (true) {
            try {
                val resp = http(REFRESH_URL, "{}", "", headers, 12L, 15L)
                return classifyRefreshHttp(resp, refreshToken)
            } catch (e: SocketTimeoutException) {
                // 读/连接超时都可能发生在服务端已消费 RT 之后：绝不立即重发同一枚 RT。
                return WbRefreshResult.Transient("续期请求超时（为防旧 RT 重放已停止连刷，稍后重试）")
            } catch (e: UnknownHostException) {
                if (attempt == 0) { attempt++; sleeper(1000L); continue }
                return WbRefreshResult.Transient("网络 DNS 解析失败")
            } catch (e: ConnectException) {
                if (attempt == 0) { attempt++; sleeper(1000L); continue }
                return WbRefreshResult.Transient("无法连接续期服务器")
            } catch (e: SSLHandshakeException) {
                if (attempt == 0) { attempt++; sleeper(1000L); continue }
                return WbRefreshResult.Transient("TLS 握手失败")
            } catch (e: Exception) {
                // 请求可能已发出后中断，保守归为瞬时错误，不当场重发旧 RT
                return WbRefreshResult.Transient("续期网络异常：${(e.message ?: e.javaClass.simpleName).take(80)}")
            }
        }
    }

    private fun classifyRefreshHttp(resp: HttpResult, oldRefreshToken: String): WbRefreshResult {
        val json = parseJson(resp.body)
        val code = json?.optInt("code", -1) ?: -1
        val msg = json?.let { it.optString("msg").ifBlank { it.optString("message") } }.orEmpty()
        val wwwAuth = resp.headers["www-authenticate"].orEmpty()

        // 1) 明确 12153 或响应里的吊销特征
        if (code == REVOKED_CODE || (json?.optString("code") == REVOKED_CODE.toString())) {
            return WbRefreshResult.SessionRevoked(REVOKED_CODE, classifyRevokeReason(msg), msg.ifBlank { "code=12153" })
        }
        if (resp.code in AUTH_CODES) {
            val low = "$msg $wwwAuth".lowercase()
            if (low.contains("revoked") || low.contains("session not found") ||
                (low.contains("invalid_grant") && low.contains("expired"))
            ) {
                return WbRefreshResult.SessionRevoked(
                    if (code > 0) code else resp.code,
                    classifyRevokeReason("$msg $wwwAuth"),
                    msg.ifBlank { wwwAuth.ifBlank { "HTTP ${resp.code}" } },
                )
            }
            return WbRefreshResult.Rejected(
                if (code != -1) code else resp.code,
                msg.ifBlank { wwwAuth.take(120).ifBlank { "刷新接口返回 HTTP ${resp.code}（非 JSON 或被网关拦截）" } },
            )
        }

        // 2) 成功：code 0（兼容 200 或缺省 code）且 data.accessToken 非空
        val data = json?.optJSONObject("data") ?: (if (json != null && json.optString("accessToken").isNotBlank()) json else null)
        val successCode = json == null || !json.has("code") || code == 0 || code == 200
        if (data != null && successCode) {
            val access = data.optString("accessToken", "").trim()
            if (access.isNotBlank()) {
                val nextRefresh = data.optString("refreshToken", "")
                    .ifBlank { data.optString("refresh_token", "") }
                    .ifBlank { oldRefreshToken }
                return WbRefreshResult.Success(access, nextRefresh)
            }
        }

        if (resp.code == 429 || resp.code in 500..599 || code == 429) {
            return WbRefreshResult.Transient(msg.ifBlank { "HTTP ${resp.code} 限流/服务异常" })
        }
        return WbRefreshResult.Rejected(
            if (code != -1) code else resp.code,
            msg.ifBlank { "刷新失败（code=$code，HTTP ${resp.code}）" },
        )
    }

    fun classifyRevokeReason(raw: String): WbRevokeReason {
        val low = raw.lowercase()
        return when {
            low.contains("refresh token revoked") || low.contains("refresh_token_revoked") -> WbRevokeReason.REFRESH_TOKEN_REVOKED
            low.contains("session revoked") || low.contains("session has been revoked") || low.contains("session dead") -> WbRevokeReason.SESSION_REVOKED
            low.contains("offline user session not found") || low.contains("session not found") -> WbRevokeReason.SESSION_NOT_FOUND
            low.contains("refresh token expired") || (low.contains("refresh_token") && low.contains("expired")) -> WbRevokeReason.SESSION_EXPIRED
            else -> WbRevokeReason.OTHER
        }
    }

    /** 统一的吊销文案（12153 具体原因 + 下一步该点哪里），Worker / 查询 / 卡片共用同一份。 */
    fun revokedMessageFor(reason: WbRevokeReason, code: Int, rawMsg: String): String {
        val clean = rawMsg.removePrefix("12153:").trim().take(100)
        return when (reason) {
            WbRevokeReason.REFRESH_TOKEN_REVOKED ->
                "登录凭据已被顶用或轮换（$code refresh token revoked）：可能与其它工具或旧导出凭据共用了同一条登录链。请点击该账号「重新授权」。"
            WbRevokeReason.SESSION_REVOKED, WbRevokeReason.SESSION_NOT_FOUND ->
                "登录会话已被注销或吊销（$code session revoked）：可能在桌面端切换账号、退出登录或被服务端下线。请点击该账号「重新授权」。"
            WbRevokeReason.SESSION_EXPIRED ->
                "登录会话已过期（$code）：长期未续期或会话到期，请点击该账号「重新授权」。"
            WbRevokeReason.OTHER ->
                "登录会话已被吊销（code=$code）" + (if (clean.isNotBlank()) "：$clean" else "") + "。请点击该账号「重新授权」。"
        }
    }

    /** 非 revoked 的续期失败文案（区分缺 RT / 被拒 / 网络瞬时故障）。 */
    fun renewFailureText(result: WbRefreshResult): String = when (result) {
        is WbRefreshResult.SessionRevoked -> revokedMessageFor(result.reason, result.code, result.rawMsg)
        WbRefreshResult.MissingRefreshToken ->
            "未保存 refreshToken，无法自动续期。请点击该账号「重新授权」（或粘贴含 wb_refresh 的凭据）。"
        is WbRefreshResult.Rejected ->
            "自动续期被拒（code=${result.code}）：${result.msg.take(120)}。若持续出现请点击该账号「重新授权」。"
        is WbRefreshResult.Transient -> "网络波动导致自动续期未完成：${result.msg}"
        is WbRefreshResult.Success -> "续期成功"
    }

    fun isValidDeviceToken(tok: String): Boolean =
        tok.startsWith("v3:") && tok.length in 20..65536 && tok.all { it.code in 0x21..0x7E }

    /** billing / 签到请求头：低风险常规身份头对齐；X-Device-Token 只在有值时带（不伪造）。 */
    fun buildBizHeaders(
        domain: String,
        uid: String,
        enterpriseId: String = "",
        deviceToken: String = "",
    ): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["X-Product"] = "SaaS"
        h["X-Request-ID"] = UUID.randomUUID().toString().replace("-", "")
        val host = domain.substringAfter("://", domain).substringBefore("/").trim()
        h["X-Domain"] = host.ifBlank { "www.workbuddy.cn" }
        if (uid.isNotBlank()) h["X-User-Id"] = uid
        if (enterpriseId.isNotBlank()) h["X-Enterprise-Id"] = enterpriseId
        if (isValidDeviceToken(deviceToken)) h["X-Device-Token"] = deviceToken
        return h
    }

    fun expiresWithinDays(token: String, days: Int): Boolean {
        if (days <= 0) return false
        val exp = Jwt.expEpochSeconds(token) ?: return false
        return exp * 1000L - System.currentTimeMillis() < days * 86_400_000L
    }

    /**
     * 统一的响应体解析入口：空 body / 非 JSON 一律返回 null。
     * 禁止调用方用 `JSONObject(body.ifBlank { "{}" })` 之类的兜底——那会把网关错误页 / 空响应
     * 伪装成空对象，让业务码判定漂移成 `code=0`。
     */
    fun parseJson(body: String): JSONObject? = try {
        if (body.isBlank()) null else JSONObject(body)
    } catch (e: Exception) {
        null
    }
}
