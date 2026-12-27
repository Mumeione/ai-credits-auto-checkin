package com.example.checkin.data

import org.json.JSONObject
import java.util.Base64

/**
 * 极简 JWT 解析（只读 payload，不校验签名——签名权威在服务端，本地只用它取稳定标识）。
 *
 * 用途：给账号算一个「跨 Token 轮换保持稳定」的身份键与展示信息。
 * - Trae 的 accessToken payload 里有 `data.id`（用户 ID，16 位数字）
 * - WorkBuddy 的 accessToken 是 Keycloak 风格，有 `sub`（用户 UUID）、`preferred_username`、`nickname`
 *
 * 从 1.5.0 起改用 `java.util.Base64`（minSdk 26 起可用），让身份逻辑能在 JVM 单测里直接跑。
 */
object Jwt {

    fun claims(token: String): JSONObject? {
        val parts = token.split(".")
        if (parts.size < 2) return null
        val payload = decode(parts[1]) ?: return null
        return try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (e: Exception) {
            null
        }
    }

    /** JWT 用 base64url 且去掉尾部 '='，这里补回填充再解码。 */
    private fun decode(seg: String): ByteArray? {
        return try {
            val s = seg.replace('-', '+').replace('_', '/').trimEnd('=')
            val padded = s + "=".repeat((4 - s.length % 4) % 4)
            Base64.getDecoder().decode(padded)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Trae 用户 ID 候选集合（按稳定度排序）：`payload.data.id` 为主，
     * 退化到常见字段名；用于多身份键匹配（任意一个命中即同账号）。
     */
    fun traeUserIds(accessToken: String): List<String> {
        val c = claims(accessToken) ?: return emptyList()
        val d = c.optJSONObject("data")
        return listOfNotNull(
            d?.optString("id"),
            d?.optString("userId"),
            d?.optString("uid"),
            c.optString("uid"),
            c.optString("user_id"),
            c.optString("sub"),
        ).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    /** Trae 用户 ID：payload.data.id，退化到常见字段名。 */
    fun traeUserId(accessToken: String): String? = traeUserIds(accessToken).firstOrNull()

    /** WorkBuddy `sub`（用户 UUID，稳定标识）。 */
    fun wbSub(token: String): String? =
        claims(token)?.optString("sub")?.takeIf { it.isNotBlank() }

    /** WorkBuddy 登录手机号（`preferred_username`，仅本地用于匹配/取尾号显示）。 */
    fun wbPreferredUsername(token: String): String? =
        claims(token)?.optString("preferred_username")?.takeIf { it.isNotBlank() }

    /** WorkBuddy 昵称（`nickname` claim）。 */
    fun wbNickname(token: String): String? =
        claims(token)?.optString("nickname")?.takeIf { it.isNotBlank() }

    /** accessToken 的过期时间（epoch 秒，payload.exp）；解析不出返回 null。 */
    fun expEpochSeconds(token: String): Long? {
        val c = claims(token) ?: return null
        val exp = c.optLong("exp", -1L)
        return if (exp > 0) exp else null
    }
}
