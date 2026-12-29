package com.example.checkin.worker

import java.math.BigDecimal
import java.math.RoundingMode
import org.json.JSONObject

data class WbCreditBalance(val total: Double, val display: String)

/**
 * WorkBuddy 剩余积分查询（签到完成后 / 查询积分时补充展示，只读、失败绝不影响签到主流程）。
 *
 * 端点口径（本机 5.13.2 实测）：
 * - `POST {domain}/billing/meter/get-user-resource-summary`（**不带 `/v2`**，带 `/v2` 是 404），body `{}`；
 * - 头：`Authorization: Bearer <AT>`、`X-User-Id: <uid>`、`X-Domain: <裸域名>`、
 *   **`User-Agent: WorkBuddy/5.13.2`**（网关要求 UA 含 WorkBuddy 标识，OkHttp 默认 UA 会被拒为 10085）；
 * - 返回 `data.TotalCredits` 为字符串数字（实测带浮点运算尾巴，如 `"680.06000007"`），统一四舍五入到 2 位小数去尾零；
 * - 字段缺失 / 非成功码 / 网络异常一律返回 null（**绝不把解析不到当成 0 上报**），且内部不做 refresh 轮换。
 */
object WorkBuddyBalance {
    private const val BALANCE_UA = "WorkBuddy/5.13.2"
    private const val BALANCE_PATH = "/billing/meter/get-user-resource-summary"

    fun formatTotal(v: Double): String =
        BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    fun parse(httpCode: Int, body: String): WbCreditBalance? {
        val json = WorkBuddyApi.parseJson(body) ?: return null
        if (httpCode != 200) return null
        if (json.has("code")) {
            val c = json.optInt("code", -1)
            if (c != 0 && c != 200) return null
        }
        val data = json.optJSONObject("data") ?: return null
        if (!data.has("TotalCredits") || data.isNull("TotalCredits")) return null
        val v = data.optDouble("TotalCredits", Double.NaN)
        if (v.isNaN() || v.isInfinite() || v < 0) return null
        return WbCreditBalance(v, formatTotal(v))
    }

    fun fetch(
        domain: String,
        accessToken: String,
        uid: String,
        postFn: WbPostHttpFn = { url, body, auth, headers, cSec, rSec ->
            com.example.checkin.network.ApiClient.postRaw(url, body, auth, headers, cSec, rSec)
        },
    ): WbCreditBalance? {
        if (domain.isBlank() || accessToken.isBlank()) return null
        val base = domain.trim().trimEnd('/').let { if (it.startsWith("http")) it else "https://$it" }
        val host = base.substringAfter("://", base).substringBefore("/").trim()
        val headers = linkedMapOf(
            "Authorization" to "Bearer $accessToken",
            "User-Agent" to BALANCE_UA,
            "X-Domain" to host,
        )
        if (uid.isNotBlank()) headers["X-User-Id"] = uid
        return try {
            val resp = postFn("$base$BALANCE_PATH", "{}", "", headers, 10L, 10L)
            parse(resp.code, resp.body)
        } catch (e: Exception) {
            null
        }
    }
}
