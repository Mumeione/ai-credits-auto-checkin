package com.example.checkin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class CreditSummaryTest {

    private val today = "2026-12-29"

    private fun wb(
        id: String,
        balance: Double? = null,
        todayCredit: Int? = null,
        creditDate: String = "",
        creditAt: Long = 0L,
        checked: Boolean? = null,
        checkedDate: String = "",
        authState: String = AuthStatus.ACTIVE,
    ) = WbAccount(
        id = id, name = id, token = "t", domain = "d",
        balance = balance, todayCredit = todayCredit, creditDate = creditDate, creditAt = creditAt,
        checkedIn = checked, checkedInDate = checkedDate, authState = authState,
    )

    private fun trae(
        id: String,
        used: Double? = null,
        total: Double? = null,
        todayCredit: Int? = null,
        creditDate: String = "",
        creditAt: Long = 0L,
        checked: Boolean? = null,
        checkedDate: String = "",
        authState: String = AuthStatus.ACTIVE,
    ) = TraeAccount(
        id = id, name = id, access = "a", refresh = "r", device = "d",
        quotaUsed = used, quotaTotal = total, todayCredit = todayCredit,
        creditDate = creditDate, creditAt = creditAt,
        checkedIn = checked, checkedInDate = checkedDate, authState = authState,
    )

    @Test fun formatNumber_groupsThousandsAndTrimsNoise() {
        assertEquals("680.06", CreditSummary.formatNumber(680.06000007))
        assertEquals("3,732.02", CreditSummary.formatNumber(3732.02))
        assertEquals("1,000", CreditSummary.formatNumber(1000.0))
        assertEquals("0", CreditSummary.formatNumber(0.0))
        assertEquals("320.5", CreditSummary.formatNumber(320.5))
    }

    @Test fun formatUpdated_sameDayShowsClockAndOtherDayShowsDate() {
        val day = LocalDate.of(2026, 12, 29)
        val ts = LocalDateTime.of(2026, 12, 29, 8, 5).toInstant(ZoneOffset.ofHours(8)).toEpochMilli()
        val yTs = LocalDateTime.of(2026, 12, 28, 21, 40).toInstant(ZoneOffset.ofHours(8)).toEpochMilli()
        assertEquals("更新于 08:05", CreditSummary.formatUpdated(ts, day))
        assertEquals("更新于 12/28 21:40", CreditSummary.formatUpdated(yTs, day))
        assertEquals("尚未查询", CreditSummary.formatUpdated(0L, day))
    }

    @Test fun summarizeWb_onlyAvailableBalancesAndTodayCredit() {
        val s = CreditSummary.summarizeWb(
            listOf(
                wb("a", balance = 680.06, todayCredit = 100, creditDate = today, creditAt = 100L, checked = true, checkedDate = today),
                wb("b", balance = 3051.96, todayCredit = 0, creditDate = today, checked = false, checkedDate = today),
                wb("c", balance = null, authState = AuthStatus.REVOKED, checked = false, checkedDate = today),
            ),
            today,
        )
        assertEquals(3, s.totalCount)
        assertEquals(2, s.availableCount)
        assertEquals(1, s.reauthCount)
        assertEquals(1, s.signedCount)
        assertEquals(3732.02, s.balanceTotal!!, 0.0001)
        assertEquals(100, s.todayCredit)
        assertEquals(100L, s.updatedAt)
    }

    @Test fun summarizeWb_yesterdayCreditDoesNotCountAndUnknownBalanceStaysNull() {
        val s = CreditSummary.summarizeWb(
            listOf(wb("a", balance = null, todayCredit = 100, creditDate = "2026-12-28")),
            today,
        )
        assertEquals(0, s.todayCredit)
        assertNull(s.balanceTotal)
    }

    @Test fun summarizeTrae_sumsQuotaOfAvailableAccountsAndIgnoresReauth() {
        val s = CreditSummary.summarizeTrae(
            listOf(
                trae("t1", used = 320.0, total = 500.0, todayCredit = 150, creditDate = today, creditAt = 50L, checked = true, checkedDate = today),
                trae("t2", used = 80.0, total = 500.0, todayCredit = 0, creditDate = today, checked = false, checkedDate = today),
                trae("t3", used = 999.0, total = 999.0, authState = AuthStatus.EXPIRED),
            ),
            today,
        )
        assertEquals(3, s.totalCount)
        assertEquals(2, s.availableCount)
        assertEquals(1, s.reauthCount)
        assertEquals(1, s.signedCount)
        assertEquals(400.0, s.quotaUsed!!, 0.0001)
        assertEquals(1000.0, s.quotaTotal!!, 0.0001)
        assertEquals(40, s.quotaPercent)
        assertTrue(s.hasQuota)
        assertEquals(150, s.todayCredit)
        assertEquals(50L, s.updatedAt)
    }

    @Test fun summarizeTrae_noQuotaDataIsUnknownNotZero() {
        val s = CreditSummary.summarizeTrae(listOf(trae("t1")), today)
        assertNull(s.quotaUsed)
        assertNull(s.quotaTotal)
        assertFalse(s.hasQuota)
        assertEquals(0, s.quotaPercent)
    }
}
