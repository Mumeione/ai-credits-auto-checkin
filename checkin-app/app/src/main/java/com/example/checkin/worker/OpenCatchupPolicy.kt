package com.example.checkin.worker

import com.example.checkin.data.RunStatus
import com.example.checkin.data.TodaySignSummary
import java.time.ZonedDateTime

/** 页面展示用状态（在 [RunStatus] 基础上结合时间窗口判断「待执行 / 未执行」）。 */
enum class DailyPhase { NO_ACCOUNTS, WAITING, RETRYING, SUCCESS, FAILED, MISSED, INCOMPLETE }

/** 概览卡片最终展示状态：优先反映账号今天实际已确认的签到结果，而不是只看定时任务跑没跑。 */
enum class OverviewState {
    NO_ACCOUNTS, ALL_SIGNED, PARTIAL_SIGNED, WAITING, RETRYING, FAILED, SUCCESS, INCOMPLETE,
    UNSIGNED, NEED_QUERY,
}

/**
 * 打开 App 的首次补签策略（纯逻辑，方便单测）。
 *
 * 规则：打开 App 不再无条件补签；只有「当日首次打开 + 该平台当日自动签到最终失败
 * + 今日还没补签过 + 确实有账号」才自动补签一次。
 */
object OpenCatchupPolicy {

    fun shouldCatchup(
        firstOpenToday: Boolean,
        status: RunStatus,
        catchupDone: Boolean,
        hasAccounts: Boolean,
    ): Boolean = firstOpenToday && hasAccounts && !catchupDone && status == RunStatus.FAILED

    fun dailyPhase(
        status: RunStatus,
        hasAccounts: Boolean,
        now: ZonedDateTime,
        deadline: ZonedDateTime,
    ): DailyPhase = when {
        !hasAccounts -> DailyPhase.NO_ACCOUNTS
        status == RunStatus.SUCCESS -> DailyPhase.SUCCESS
        status == RunStatus.FAILED -> DailyPhase.FAILED
        status == RunStatus.RETRYING ->
            if (now.isBefore(deadline)) DailyPhase.RETRYING else DailyPhase.INCOMPLETE
        now.isBefore(deadline) -> DailyPhase.WAITING
        else -> DailyPhase.MISSED
    }

    /**
     * 概览卡片状态优先级：
     * 已确认签到数 > 定时任务进行状态（待执行/重试中/失败/已完成/未完成）> 已确认未签到 > 未知待查询。
     *
     * 这样手动签到、查询积分或旧版本升级后尚未同步状态都不会误报「今日未执行」：
     * 只要账号状态明确已签，就显示已签；从未查询过且定时任务也没记录时显示「待查询签到状态」。
     */
    fun overviewState(summary: TodaySignSummary, phase: DailyPhase): OverviewState = when {
        summary.total == 0 || phase == DailyPhase.NO_ACCOUNTS -> OverviewState.NO_ACCOUNTS
        summary.signed >= summary.total -> OverviewState.ALL_SIGNED
        summary.signed > 0 -> OverviewState.PARTIAL_SIGNED
        phase == DailyPhase.WAITING -> OverviewState.WAITING
        phase == DailyPhase.RETRYING -> OverviewState.RETRYING
        phase == DailyPhase.FAILED -> OverviewState.FAILED
        // 已确认未签到优先于「定时签到已完成 / 未完成」：例如 enable=false 跳过时
        // 定时任务虽返回完成态，但账号今天并没有签上，必须如实显示未签到
        summary.confirmedUnsigned > 0 -> OverviewState.UNSIGNED
        phase == DailyPhase.INCOMPLETE -> OverviewState.INCOMPLETE
        phase == DailyPhase.SUCCESS -> OverviewState.SUCCESS
        else -> OverviewState.NEED_QUERY
    }
}
