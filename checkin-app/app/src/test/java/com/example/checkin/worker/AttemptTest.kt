package com.example.checkin.worker

import com.example.checkin.data.TraeAccount
import com.example.checkin.data.WbAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AttemptTest {

    private fun trae(checkedIn: Boolean? = null, date: String = "") = TraeAccount(
        id = "id", name = "账号1", access = "a", refresh = "r", device = "d",
        checkedInDate = date, checkedIn = checkedIn,
    )

    private fun wb(checkedIn: Boolean? = null, date: String = "") = WbAccount(
        id = "id", name = "账号1", token = "t", domain = "https://example.test",
        checkedInDate = date, checkedIn = checkedIn,
    )

    @Test
    fun trae_unknownResult_keepsPreviousStateButUpdatesText() {
        val updated = trae(checkedIn = true, date = "2026-12-26")
            .withAttempt(Attempt(CheckinOutcome.RETRYABLE, "失败", "网络异常", checkedInToday = null), "2026-12-27")
        assertEquals("2026-12-26", updated.checkedInDate)
        assertEquals(true, updated.checkedIn)
        assertEquals("网络异常", updated.lastResult)
    }

    @Test
    fun trae_confirmedResult_writesTodayAndFlag() {
        val signed = trae().withAttempt(
            Attempt(CheckinOutcome.OK, "成功", "ok", checkedInToday = true), "2026-12-27"
        )
        assertEquals("2026-12-27", signed.checkedInDate)
        assertEquals(true, signed.checkedIn)

        val unsigned = trae().withAttempt(
            Attempt(CheckinOutcome.FATAL, "失败", "bad", checkedInToday = false), "2026-12-27"
        )
        assertEquals("2026-12-27", unsigned.checkedInDate)
        assertEquals(false, unsigned.checkedIn)
    }

    @Test
    fun wb_confirmedResult_writesTodayAndFlag() {
        val signed = wb().withAttempt(
            Attempt(CheckinOutcome.OK, "成功", "ok", checkedInToday = true), "2026-12-27"
        )
        assertEquals("2026-12-27", signed.checkedInDate)
        assertEquals(true, signed.checkedIn)

        val unknown = wb().withAttempt(
            Attempt(CheckinOutcome.RETRYABLE, "失败", "bad", checkedInToday = null), "2026-12-27"
        )
        assertNull(unknown.checkedInDate.takeIf { it.isNotBlank() })
    }
}
