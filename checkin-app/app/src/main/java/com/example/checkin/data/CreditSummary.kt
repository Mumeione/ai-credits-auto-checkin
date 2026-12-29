package com.example.checkin.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/** WorkBuddy 平台级积分汇总（供首页主卡展示）。 */
data class WbCreditSummary(
    val totalCount: Int,
    val availableCount: Int,
    val reauthCount: Int,
    val signedCount: Int,
    val todayCredit: Int,
    /** 可用账号剩余积分合计；一个都没查到过时为 null（不能把未知当 0）。 */
    val balanceTotal: Double?,
    val updatedAt: Long,
)

/** Trae 平台级额度汇总（供首页主卡展示）。 */
data class TraeCreditSummary(
    val totalCount: Int,
    val availableCount: Int,
    val reauthCount: Int,
    val signedCount: Int,
    val todayCredit: Int,
    /** 可用账号额度已用 / 总额合计；都没查到过时为 null。 */
    val quotaUsed: Double?,
    val quotaTotal: Double?,
    val updatedAt: Long,
) {
    val hasQuota: Boolean get() = quotaUsed != null && quotaTotal != null && quotaTotal > 0.0

    /** 已用百分比（0..100，四舍五入）；没有额度数据时为 0。 */
    val quotaPercent: Int
        get() = if (!hasQuota) 0 else ((quotaUsed!! / quotaTotal!!) * 100.0).roundToInt().coerceIn(0, 100)
}

/**
 * 首页积分区的纯计算逻辑（不依赖 Android，方便单测）：
 * - 只汇总「可用账号」的余额/额度，需重授的账号不参与金额统计；
 * - 今日到账只认 creditDate == today 的记录，跨天自动归零；
 * - 未知（null）不按 0 参与金额合计，但今日到账可自然按 0 累加。
 */
object CreditSummary {
    private val CN_OFFSET: ZoneOffset = ZoneOffset.ofHours(8)
    private val HHMM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    fun summarizeWb(accounts: List<WbAccount>, today: String): WbCreditSummary {
        val available = accounts.filterNot { it.needsReauthAttention() }
        val balances = available.mapNotNull { it.balance }
        return WbCreditSummary(
            totalCount = accounts.size,
            availableCount = available.size,
            reauthCount = accounts.count { it.needsReauthAttention() },
            signedCount = accounts.count { it.checkedInDate == today && it.checkedIn == true },
            todayCredit = accounts.sumOf { todayCreditOf(it.creditDate, it.todayCredit, today) },
            balanceTotal = if (balances.isEmpty()) null else balances.sum(),
            updatedAt = accounts.maxOfOrNull { it.creditAt } ?: 0L,
        )
    }

    fun summarizeTrae(accounts: List<TraeAccount>, today: String): TraeCreditSummary {
        val available = accounts.filterNot { it.needsReauthAttention() }
        val quotas = available.filter { it.quotaUsed != null && it.quotaTotal != null }
        return TraeCreditSummary(
            totalCount = accounts.size,
            availableCount = available.size,
            reauthCount = accounts.count { it.needsReauthAttention() },
            signedCount = accounts.count { it.checkedInDate == today && it.checkedIn == true },
            todayCredit = accounts.sumOf { todayCreditOf(it.creditDate, it.todayCredit, today) },
            quotaUsed = if (quotas.isEmpty()) null else quotas.sumOf { it.quotaUsed!! },
            quotaTotal = if (quotas.isEmpty()) null else quotas.sumOf { it.quotaTotal!! },
            updatedAt = accounts.maxOfOrNull { it.creditAt } ?: 0L,
        )
    }

    /** 只有同一天的记录才计入「今日到账」，旧日期一律视为 0。 */
    fun todayCreditOf(creditDate: String, credit: Int?, today: String): Int =
        if (creditDate == today) credit ?: 0 else 0

    /** 金额/额度显示：千分位分组，最多两位小数，去掉无意义的尾零（680.06000007 -> 680.06，1000.0 -> 1,000）。 */
    fun formatNumber(value: Double): String {
        val rounded = BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros()
        if (rounded.compareTo(BigDecimal.ZERO) == 0) return "0"
        val negative = rounded.signum() < 0
        val plain = rounded.abs().toPlainString()
        val intPart = plain.substringBefore('.')
        val frac = plain.substringAfter('.', "")
        val grouped = intPart.reversed().chunked(3).joinToString(",").reversed()
        return (if (negative) "-" else "") + grouped + if (frac.isNotEmpty()) ".$frac" else ""
    }

    /** 「更新于 HH:mm」；非今天带日期；从未查到过显示「尚未查询」。 */
    fun formatUpdated(updatedAt: Long, today: LocalDate): String {
        if (updatedAt <= 0L) return "尚未查询"
        val dt = Instant.ofEpochMilli(updatedAt).atOffset(CN_OFFSET)
        val day = dt.toLocalDate()
        val hhmm = dt.toLocalTime().format(HHMM)
        return if (day == today) "更新于 $hhmm" else "更新于 ${day.monthValue}/${day.dayOfMonth} $hhmm"
    }
}
