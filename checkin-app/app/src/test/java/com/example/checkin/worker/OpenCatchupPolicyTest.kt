package com.example.checkin.worker

import com.example.checkin.data.RunStatus
import com.example.checkin.data.TodaySignSummary
import com.example.checkin.data.scheduledRunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class OpenCatchupPolicyTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val deadline = ZonedDateTime.of(2026, 12, 27, 9, 10, 0, 0, zone)
    private val before = ZonedDateTime.of(2026, 12, 27, 8, 30, 0, 0, zone)
    private val after = ZonedDateTime.of(2026, 12, 27, 9, 30, 0, 0, zone)

    @Test
    fun catchup_onlyOnFirstOpenWhenScheduledFailed() {
        assertTrue(OpenCatchupPolicy.shouldCatchup(true, RunStatus.FAILED, false, true))
    }

    @Test
    fun catchup_neverOnNonFirstOpen() {
        assertFalse(OpenCatchupPolicy.shouldCatchup(false, RunStatus.FAILED, false, true))
    }

    @Test
    fun catchup_neverForSuccessRetryingNoneOrMissingAccounts() {
        assertFalse(OpenCatchupPolicy.shouldCatchup(true, RunStatus.SUCCESS, false, true))
        assertFalse(OpenCatchupPolicy.shouldCatchup(true, RunStatus.RETRYING, false, true))
        assertFalse(OpenCatchupPolicy.shouldCatchup(true, RunStatus.NONE, false, true))
        assertFalse(OpenCatchupPolicy.shouldCatchup(true, RunStatus.FAILED, false, false))
    }

    @Test
    fun catchup_neverRepeatsSameDay() {
        assertFalse(OpenCatchupPolicy.shouldCatchup(true, RunStatus.FAILED, true, true))
    }

    @Test
    fun overview_prefersConfirmedSignedCountOverScheduledPhase() {
        val all = TodaySignSummary(total = 2, signed = 2, confirmedUnsigned = 0)
        assertEquals(OverviewState.ALL_SIGNED, OpenCatchupPolicy.overviewState(all, DailyPhase.FAILED))

        val partial = TodaySignSummary(total = 2, signed = 1, confirmedUnsigned = 0)
        assertEquals(OverviewState.PARTIAL_SIGNED, OpenCatchupPolicy.overviewState(partial, DailyPhase.FAILED))
    }

    @Test
    fun overview_confirmedUnsignedBeatsSuccessAndIncompletePhases() {
        val skipped = TodaySignSummary(total = 1, signed = 0, confirmedUnsigned = 1)
        assertEquals(OverviewState.UNSIGNED, OpenCatchupPolicy.overviewState(skipped, DailyPhase.SUCCESS))
        assertEquals(OverviewState.UNSIGNED, OpenCatchupPolicy.overviewState(skipped, DailyPhase.INCOMPLETE))
    }

    @Test
    fun overview_noUsableAccountsBeatsUnknownSummary() {
        val unusable = TodaySignSummary(total = 2, signed = 0, confirmedUnsigned = 0)
        assertEquals(
            OverviewState.NO_ACCOUNTS,
            OpenCatchupPolicy.overviewState(unusable, DailyPhase.NO_ACCOUNTS),
        )
    }

    @Test
    fun overview_neverMisreportsUpgradedUnknownAccountsAsMissed() {
        val unknown = TodaySignSummary(total = 2, signed = 0, confirmedUnsigned = 0)
        // 升级当天没有 RunStateStore 记录（MISSED）且尚未查询：应提示待查询，而不是「今日未执行」
        assertEquals(OverviewState.NEED_QUERY, OpenCatchupPolicy.overviewState(unknown, DailyPhase.MISSED))

        val confirmedUnsigned = TodaySignSummary(total = 2, signed = 0, confirmedUnsigned = 2)
        assertEquals(OverviewState.UNSIGNED, OpenCatchupPolicy.overviewState(confirmedUnsigned, DailyPhase.MISSED))
    }

    @Test
    fun overview_usesScheduledPhaseWhenNoAccountConfirmed() {
        val unknown = TodaySignSummary(total = 1, signed = 0, confirmedUnsigned = 0)
        assertEquals(OverviewState.WAITING, OpenCatchupPolicy.overviewState(unknown, DailyPhase.WAITING))
        assertEquals(OverviewState.RETRYING, OpenCatchupPolicy.overviewState(unknown, DailyPhase.RETRYING))
        assertEquals(OverviewState.FAILED, OpenCatchupPolicy.overviewState(unknown, DailyPhase.FAILED))
        assertEquals(OverviewState.SUCCESS, OpenCatchupPolicy.overviewState(unknown, DailyPhase.SUCCESS))
        assertEquals(
            OverviewState.NO_ACCOUNTS,
            OpenCatchupPolicy.overviewState(TodaySignSummary(0, 0, 0), DailyPhase.MISSED),
        )
    }

    @Test
    fun phase_waitsBeforeDeadlineAndMarksMissedAfter() {
        assertEquals(DailyPhase.WAITING, OpenCatchupPolicy.dailyPhase(RunStatus.NONE, true, before, deadline))
        assertEquals(DailyPhase.MISSED, OpenCatchupPolicy.dailyPhase(RunStatus.NONE, true, after, deadline))
        assertEquals(DailyPhase.RETRYING, OpenCatchupPolicy.dailyPhase(RunStatus.RETRYING, true, before, deadline))
        assertEquals(DailyPhase.INCOMPLETE, OpenCatchupPolicy.dailyPhase(RunStatus.RETRYING, true, after, deadline))
    }

    @Test
    fun scheduledStatus_mapsAttemptsToPersistedStatus() {
        assertEquals(RunStatus.SUCCESS, scheduledRunStatus(allOk = true, retryable = false, finalAttempt = true))
        assertEquals(
            RunStatus.RETRYING,
            scheduledRunStatus(allOk = false, retryable = true, finalAttempt = false),
        )
        assertEquals(RunStatus.FAILED, scheduledRunStatus(allOk = false, retryable = true, finalAttempt = true))
        assertEquals(RunStatus.FAILED, scheduledRunStatus(allOk = false, retryable = false, finalAttempt = true))
    }

    @Test
    fun phase_reportsSuccessFailedAndNoAccounts() {
        assertEquals(DailyPhase.SUCCESS, OpenCatchupPolicy.dailyPhase(RunStatus.SUCCESS, true, after, deadline))
        assertEquals(DailyPhase.FAILED, OpenCatchupPolicy.dailyPhase(RunStatus.FAILED, true, before, deadline))
        assertEquals(DailyPhase.NO_ACCOUNTS, OpenCatchupPolicy.dailyPhase(RunStatus.NONE, false, before, deadline))
    }
}
