package com.example.checkin.worker

import com.example.checkin.data.TraeAccount
import com.example.checkin.data.WbAccount

/**
 * 单个账号的一次签到结果（两个平台的 Worker 共用）。
 *
 * 原先 [TraeWorker] 与 [WorkBuddyWorker] 各自在 `companion object` 里私有了一份字段完全
 * 相同的 data class——两处字段一旦漂移（比如一边加了标记、另一边没加），
 * 通知与收尾逻辑就会各按各的理解走。这里是收敛后的唯一一份。
 *
 * @param outcome 归类结果，决定外层 WorkManager 是 success 还是 failure
 * @param title 通知标题（不含账号名，账号名由调用方拼上）
 * @param message 通知正文，同时会写回账号卡片的「最近一次结果」
 * @param checkedInToday 本次执行是否确认了「今天已签到」：true 已签 / false 确认未签 / null 无法确认
 */
internal data class Attempt(
    val outcome: CheckinOutcome,
    val title: String,
    val message: String,
    val checkedInToday: Boolean? = null,
    /** 本次属于确认死链（12153 revoked/expired）导致的硬失败；不计入自动重试与首日补签失败判定。 */
    val authIsolated: Boolean = false,
)

/** 把本次结果写回账号：同时更新展示文案与结构化的今日签到状态（unknown 不覆盖旧值）。 */
internal fun TraeAccount.withAttempt(result: Attempt, today: String = cnToday().toString()): TraeAccount {
    if (result.checkedInToday == null) return copy(lastResult = result.message)
    return copy(
        lastResult = result.message,
        checkedInDate = today,
        checkedIn = result.checkedInToday,
    )
}

internal fun WbAccount.withAttempt(result: Attempt, today: String = cnToday().toString()): WbAccount {
    if (result.checkedInToday == null) return copy(lastResult = result.message)
    return copy(
        lastResult = result.message,
        checkedInDate = today,
        checkedIn = result.checkedInToday,
    )
}
