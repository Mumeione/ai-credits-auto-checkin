package com.example.checkin.worker

import com.example.checkin.data.RunStatus
import java.time.ZonedDateTime

/** 页面展示用状态（在 [RunStatus] 基础上结合时间窗口判断「待执行 / 未执行」）。 */
enum class DailyPhase { NO_ACCOUNTS, WAITING, RETRYING, SUCCESS, FAILED, MISSED, INCOMPLETE }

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
}
