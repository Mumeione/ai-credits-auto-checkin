package com.example.checkin.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.checkin.data.RunStateStore
import com.example.checkin.data.TokenStore
import com.example.checkin.data.WbAccount
import com.example.checkin.data.scheduledRunStatus
import com.example.checkin.notify.Notifier
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/**
 * WorkBuddy 定时签到：遍历全部账号（单账号续期/防重放/12153 判定收敛在 [WbAuthService] 与 [WbAuthService.signInOne]）。
 *
 * 失效隔离约定：
 * - 已确认死链（12153 `REVOKED` / `EXPIRED`）的账号直接跳过：不发网络请求、不进重试链、不重复发通知；
 * - `scheduledRunStatus` 只对本次实际运行的「非隔离账号」汇总：若只是死链账号坏了，平台仍记 `SUCCESS`，
 *   不会触发「当日首次打开 App」的全平台补签（OpenCatchup）去反复折腾健康账号；
 * - 本次新变 12153 吊销的账号属 FATAL（不可重试）→ `finalAttempt` 成立，按现有规则发 1 次明确通知。
 */
class WorkBuddyWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    companion object {
        private const val ACCOUNT_GAP_MS = 3_000L
        private const val ACCOUNT_GAP_JITTER_MS = 2_000L
    }

    override suspend fun doWork(): Result {
        DailySchedule.scheduleNext(applicationContext, DailySchedule.WORK_WB, WorkBuddyWorker::class.java)
        val manual = inputData.getBoolean(DailySchedule.KEY_MANUAL, false)
        val origin = inputData.getString(DailySchedule.KEY_ORIGIN)
            ?: if (manual) DailySchedule.ORIGIN_MANUAL else DailySchedule.ORIGIN_SCHEDULED
        val interactive = manual || origin == DailySchedule.ORIGIN_CATCHUP
        val attempt = inputData.getInt(DailySchedule.KEY_ATTEMPT, 1)
        val today = cnToday()
        val chainId = inputData.getString(DailySchedule.KEY_CHAIN) ?: today.toString()

        val store = TokenStore(applicationContext)
        val authService = WbAuthService(store)
        val attempts = mutableListOf<Pair<WbAccount, Attempt>>()

        WbCheckinGate.mutex.withLock {
            val list = store.getWbAccounts().filter { it.token.isNotBlank() && it.domain.isNotBlank() }
            var networkIndex = 0
            for (acc in list) {
                if (acc.isAutoSkipped()) {
                    // 死链跳过：只把展示文案同步为明确失效原因，不发任何请求
                    val tip = acc.authErrorMsg.ifBlank { "登录会话已吊销，请点击「重新授权」。" }
                    if (acc.lastResult != tip) store.patchWbAccount(acc.id) { it.copy(lastResult = tip) }
                    continue
                }
                if (networkIndex > 0) delay(ACCOUNT_GAP_MS + Random.nextLong(ACCOUNT_GAP_JITTER_MS))
                networkIndex++
                val (latest, result) = WbAuthService.signInOne(store, authService, acc)
                store.patchWbAccount(latest.id) { cur -> cur.withAttempt(result, today.toString()) }
                attempts.add(latest to result)
            }
        }

        val active = attempts.filterNot { it.second.authIsolated }
        val allOk = active.all { it.second.outcome == CheckinOutcome.OK }
        val retryable = active.any { it.second.outcome == CheckinOutcome.RETRYABLE }
        val finalAttempt = !retryable || attempt >= DailySchedule.MAX_RUN_ATTEMPTS

        if (origin == DailySchedule.ORIGIN_SCHEDULED) {
            RunStateStore(applicationContext).record(
                DailySchedule.WORK_WB, today,
                scheduledRunStatus(allOk = allOk, retryable = retryable, finalAttempt = finalAttempt),
            )
        }

        attempts.forEach { (acc, res) ->
            // 成功通知一律发；失败只在交互式或不再重试的末轮发。死链后续轮次已被跳过不会重复打扰。
            when {
                res.outcome == CheckinOutcome.OK ->
                    Notifier.notify(applicationContext, "${res.title} · ${acc.display().fullLabel}", res.message)
                // 新进入失效隔离的账号（已落库 REVOKED）当轮就通知一次，后续轮次会被跳过不重复提醒
                res.outcome != CheckinOutcome.OK && (interactive || finalAttempt || res.authIsolated) ->
                    Notifier.notify(applicationContext, "${res.title} · ${acc.display().fullLabel}", res.message)
            }
        }

        return when {
            allOk -> Result.success()
            retryable && !finalAttempt && !interactive -> {
                DailySchedule.enqueueRetry(
                    applicationContext, DailySchedule.WORK_WB, WorkBuddyWorker::class.java,
                    chainId, attempt + 1,
                )
                Result.failure()
            }
            else -> Result.failure()
        }
    }
}
