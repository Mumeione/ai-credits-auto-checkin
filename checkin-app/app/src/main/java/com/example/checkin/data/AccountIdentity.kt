package com.example.checkin.data

import java.security.MessageDigest

/** 账号在 UI / 通知里的展示名与尾号标签。 */
data class AccountDisplay(val title: String, val hint: String) {
    /** 例如 `示例昵称 · 尾号1234`；没有尾号时就是标题本身。 */
    val fullLabel: String
        get() = listOf(title, hint).filter { it.isNotBlank() }.joinToString(" · ")
}

/** 从 Token 里能直接读到的展示信息（无元数据旧凭据的兜底）。 */
data class AccountProfile(val nickname: String = "", val phoneTail: String = "")

/** 某个平台当前账号列表的「今日签到」确认情况（来自定时/手动签到与查询积分写入的结构化状态）。 */
data class TodaySignSummary(
    val total: Int,
    val signed: Int,
    val confirmedUnsigned: Int,
) {
    val unknown: Int get() = (total - signed - confirmedUnsigned).coerceAtLeast(0)
}

/**
 * 汇总账号在 [today]（yyyy-MM-dd，东八区自然日）的确认状态。
 * 只有 `checkedInDate == today` 的条目才计入已确认，旧日期的记录视为未知，避免跨天误报。
 */
fun summarizeToday(states: List<Pair<String, Boolean?>>, today: String): TodaySignSummary {
    var signed = 0
    var unsigned = 0
    states.forEach { (date, flag) ->
        if (date == today) {
            when (flag) {
                true -> signed++
                false -> unsigned++
                null -> Unit
            }
        }
    }
    return TodaySignSummary(total = states.size, signed = signed, confirmedUnsigned = unsigned)
}

/**
 * 账号身份键与展示名规则（纯 Kotlin，方便单测）。
 *
 * 身份键解决「同一账号 Token 轮换后认不出来 → 重复添加」：
 * 一个账号可以同时拥有多个键（WorkBuddy: sub/uid/preferred_username；
 * Trae: data.id），与已有账号**任意一个键交集**即视为同一账号。
 */
object AccountIdentity {

    const val PLATFORM_TRAE = "trae"
    const val PLATFORM_WB = "wb"

    /** 旧版提取脚本把加密对象直接写进 Token 字段，这类记录永远无法鉴权，迁移时优先清理。 */
    fun isLegacyInvalidToken(token: String): Boolean {
        val t = token.trim()
        return t.isEmpty() || t.startsWith("{")
    }

    fun traeKeys(token: String, refresh: String = "", userId: String = ""): List<String> {
        val keys = LinkedHashSet<String>()
        fun add(kind: String, value: String) {
            val v = value.trim().lowercase()
            if (v.isNotEmpty()) keys.add("$PLATFORM_TRAE:$kind:$v")
        }
        add("uid", userId)
        Jwt.traeUserIds(token).forEach { add("uid", it) }
        if (keys.isEmpty()) {
            val r = refresh.trim()
            val a = token.trim()
            if (r.isNotEmpty()) keys.add("$PLATFORM_TRAE:rf:${shortHash(r)}")
            else if (a.isNotEmpty()) keys.add("$PLATFORM_TRAE:tok:${shortHash(a)}")
        }
        return keys.toList()
    }

    fun wbKeys(token: String, uid: String = ""): List<String> {
        val keys = LinkedHashSet<String>()
        fun add(kind: String, value: String) {
            val v = value.trim().lowercase()
            if (v.isNotEmpty()) keys.add("$PLATFORM_WB:$kind:$v")
        }
        add("uid", uid)
        Jwt.wbSub(token)?.let { add("uid", it) }
        // preferred_username 是登录手机号：只把哈希摘要入键，不把完整手机号落盘
        Jwt.wbPreferredUsername(token)?.let { add("user", shortHash(it)) }
        if (keys.isEmpty()) {
            val t = token.trim()
            if (t.isNotEmpty()) keys.add("$PLATFORM_WB:tok:${shortHash(t)}")
        }
        return keys.toList()
    }

    fun matches(a: Collection<String>, b: Collection<String>): Boolean =
        a.any { key -> key.isNotBlank() && key in b }

    /** 返回第一组有交集的已有账号下标；没有命中返回 -1。 */
    fun firstMatch(existing: List<Collection<String>>, incoming: Collection<String>): Int =
        existing.indexOfFirst { matches(it, incoming) }

    /** WorkBuddy：从 JWT 读取昵称与手机尾号（旧版导入没有元数据时兜底）。 */
    fun wbProfileFromToken(token: String): AccountProfile {
        val phone = Jwt.wbPreferredUsername(token).orEmpty()
        val tail = if (phone.length >= 4 && phone.isDigitsOnly()) phone.takeLast(4) else ""
        return AccountProfile(nickname = Jwt.wbNickname(token).orEmpty(), phoneTail = tail)
    }

    /** Trae：优先展示已提取的手机提示（`138**88`），没有则用用户 ID 后 4 位。 */
    fun traeHint(phoneHint: String, userId: String): String {
        val hint = phoneHint.trim()
        if (hint.isNotEmpty()) return hint
        val uid = userId.trim()
        return if (uid.length >= 4) "ID ${uid.takeLast(4)}" else ""
    }

    fun wbDisplay(fallbackName: String, nickname: String, phoneTail: String): AccountDisplay {
        val title = nickname.trim().ifBlank { fallbackName.trim().ifBlank { "账号" } }
        val tail = phoneTail.trim()
        val hint = if (tail.length >= 4) "尾号${tail.takeLast(4)}" else ""
        return AccountDisplay(title, hint)
    }

    fun traeDisplay(
        fallbackName: String,
        nickname: String,
        hint: String,
        userId: String = "",
    ): AccountDisplay {
        val title = nickname.trim().ifBlank { fallbackName.trim().ifBlank { "账号" } }
        return AccountDisplay(title, hint.trim().ifBlank { traeHint("", userId) })
    }

    private fun String.isDigitsOnly(): Boolean = all { it.isDigit() }

    private fun shortHash(value: String): String = try {
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
    } catch (e: Exception) {
        value.hashCode().toString()
    }
}

/** 账号记录是否可直接用于签到（排除空 Token 与旧版加密对象占位记录）。 */
fun List<TraeAccount>.hasUsableTrae(): Boolean =
    any { it.access.isNotBlank() && !AccountIdentity.isLegacyInvalidToken(it.access) }

fun List<WbAccount>.hasUsableWb(): Boolean =
    any { it.token.isNotBlank() && it.domain.isNotBlank() && !AccountIdentity.isLegacyInvalidToken(it.token) }
