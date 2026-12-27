package com.example.checkin.worker

import android.content.Context
import com.example.checkin.data.RunStateStore
import com.example.checkin.data.TokenStore
import com.example.checkin.data.hasUsableTrae
import com.example.checkin.data.hasUsableWb
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 打开 App 的首次补签决策。
 *
 * 旧逻辑（1.4.x）：`MainActivity.onCreate -> ensureScheduled` 会在今天没有任何任务记录时
 * 直接补跑一整条签到链；打开 App 本身就会触发自动签到。
 * 1.5.0 起：打开 App 只负责记录「当日首次打开」，不再无条件补签；
 * 仅当当日**首次打开** + 该平台定时链最终 FAILED + 今日未补签过 + 有账号时，
 * 才由 [MainActivity] 投递一次补签任务（`origin=catchup`，单轮不续重试链）。
 * MISSED（定时任务完全没跑）只提示不自动签。
 */
object OpenCatchup {

    private val mutex = Mutex()

    /**
     * 返回本次应触发首次打开补签的平台 kind 列表（可能为空）。
     * [enqueue] 在持锁且判定通过后调用：只有入队成功才写入补签已完成标记，
     * 避免进程在入队前崩溃就把当天唯一一次补签名额消耗掉。
     */
    suspend fun evaluateAndEnqueue(context: Context, enqueue: (String) -> Unit): List<String> =
        mutex.withLock {
        val tokenStore = TokenStore(context)
        val traeAccounts = tokenStore.getTraeAccounts()
        val wbAccounts = tokenStore.getWbAccounts()
        val hasTrae = traeAccounts.hasUsableTrae()
        val hasWb = wbAccounts.hasUsableWb()

        val state = RunStateStore(context)
        val today = cnToday()
        val firstOpen = state.markOpened(today)
        if (firstOpen) state.prune(today)
        if (!firstOpen) return@withLock emptyList()

        val result = mutableListOf<String>()
        val traeStatus = state.status(DailySchedule.WORK_TRAE, today)
        if (OpenCatchupPolicy.shouldCatchup(
                firstOpenToday = true,
                status = traeStatus,
                catchupDone = state.isCatchupDone(DailySchedule.WORK_TRAE, today),
                hasAccounts = hasTrae,
            )
        ) {
            enqueue(DailySchedule.WORK_TRAE)
            state.markCatchupDone(DailySchedule.WORK_TRAE, today)
            result.add(DailySchedule.WORK_TRAE)
        }
        val wbStatus = state.status(DailySchedule.WORK_WB, today)
        if (OpenCatchupPolicy.shouldCatchup(
                firstOpenToday = true,
                status = wbStatus,
                catchupDone = state.isCatchupDone(DailySchedule.WORK_WB, today),
                hasAccounts = hasWb,
            )
        ) {
            enqueue(DailySchedule.WORK_WB)
            state.markCatchupDone(DailySchedule.WORK_WB, today)
            result.add(DailySchedule.WORK_WB)
        }
        result
    }
}
