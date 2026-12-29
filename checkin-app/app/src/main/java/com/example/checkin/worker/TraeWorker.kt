package com.example.checkin.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.checkin.data.RunStateStore
import com.example.checkin.data.TokenStore
import com.example.checkin.data.TraeAccount
import com.example.checkin.data.scheduledRunStatus
import com.example.checkin.notify.Notifier
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * Trae 定时签到：遍历全部账号（续期与签到收敛在 [TraeAuthService] / [TraeAuthService.signInOne]）。
 * 失效隔离：已确认 RT 失效（20101 等 `REVOKED`）账号跳过请求、不进重试链、不触发全平台补签、不重复通知。
 */
class TraeWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    companion object {
        private const val ACCOUNT_GAP_MS = 3_000L
        private const val ACCOUNT_GAP_JITTER_MS = 2_000L
    }

    override suspend fun doWork(): Result {
        DailySchedule.scheduleNext(applicationContext, DailySchedule.WORK_TRAE, TraeWorker::class.java)
        val manual = inputData.getBoolean(DailySchedule.KEY_MANUAL, false)
        val origin = inputData.getString(DailySchedule.KEY_ORIGIN)
            ?: if (manual) DailySchedule.ORIGIN_MANUAL else DailySchedule.ORIGIN_SCHEDULED
        val interactive = manual || origin == DailySchedule.ORIGIN_CATCHUP
        val attempt = inputData.getInt(DailySchedule.KEY_ATTEMPT, 1)
        val today = cnToday()
        val chainId = inputData.getString(DailySchedule.KEY_CHAIN) ?: today.toString()

        val store = TokenStore(applicationContext)
        val authService = TraeAuthService(store)
        val attempts = mutableListOf<Pair<TraeAccount, Attempt>>()

        val accounts = store.getTraeAccounts().filter { it.access.isNotBlank() }
        var networkIndex = 0
        for (acc in accounts) {
            if (acc.isAutoSkipped()) {
                val tip = acc.authErrorMsg.ifBlank { "登录已失效，请点击「重新授权」。" }
                if (acc.lastResult != tip) store.patchTraeAccount(acc.id) { it.copy(lastResult = tip) }
                continue
            }
            if (networkIndex > 0) delay(ACCOUNT_GAP_MS + Random.nextLong(ACCOUNT_GAP_JITTER_MS))
            networkIndex++
            val (latest, result) = TraeAuthService.signInOne(store, authService, acc, interactive, attempt)
            store.patchTraeAccount(latest.id) { cur -> cur.withAttempt(result, today.toString()) }
            attempts.add(latest to result)
        }

        val active = attempts.filterNot { it.second.authIsolated }
        val allOk = active.all { it.second.outcome == CheckinOutcome.OK }
        val retryable = active.any { it.second.outcome == CheckinOutcome.RETRYABLE }
        val finalAttempt = !retryable || attempt >= DailySchedule.MAX_RUN_ATTEMPTS

        if (origin == DailySchedule.ORIGIN_SCHEDULED) {
            RunStateStore(applicationContext).record(
                DailySchedule.WORK_TRAE, today,
                scheduledRunStatus(allOk = allOk, retryable = retryable, finalAttempt = finalAttempt),
            )
        }

        attempts.forEach { (acc, res) ->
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
                    applicationContext, DailySchedule.WORK_TRAE, TraeWorker::class.java,
                    chainId, attempt + 1,
                )
                Result.failure()
            }
            else -> Result.failure()
        }
    }
}
