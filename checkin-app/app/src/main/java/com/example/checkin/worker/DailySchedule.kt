package com.example.checkin.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * 每日签到排程：把签到固定在东八区 **08:00 起、[JITTER_MINUTES] 分钟内随机**执行。
 *
 * 一次性任务自链（不用 `PeriodicWorkRequest`，其弹性窗口固定在周期末尾，
 * 会导致「窗口落在整点」和「今天就要跑一次」不可兼得）：每次跑完再排下一天，
 * `initialDelay` 精确对齐窗口，唯一任务名带目标日期 + `KEEP` 保证幂等。
 *
 * 失败重试：首轮失败后每 [RETRY_DELAY_MINUTES] 分钟自排下一轮，最多
 * [MAX_RUN_ATTEMPTS] 次即收手，由通知提醒用户手动处理（9074 是服务端容量问题，
 * 硬刚无收益）。失败最终态写入 [com.example.checkin.data.RunStateStore]。
 *
 * 打开 App：1.5.0 起 [ensureScheduled] **不再补签**，只确保下一次定时在队列里；
 * 打开 App 的补签由 [OpenCatchup] 按「当日首次打开 + 自动签到最终失败」单独判定。
 */
object DailySchedule {

    /** 窗口起点（东八区小时）：08:00。避开 9 点之后的早高峰。 */
    const val WINDOW_START_HOUR = 8

    /** 窗口内随机错峰幅度（分钟）：落点 `[08:00, 08:50]`。 */
    private const val JITTER_MINUTES = 50

    /** 任务种类，用于拼唯一任务名。 */
    const val WORK_TRAE = "trae"
    const val WORK_WB = "workbuddy"

    /** 手动签到标记：App 内按钮触发，每个账号的结果当场通知，失败不进入退避重试。 */
    const val KEY_MANUAL = "manual"

    /** 任务来源：scheduled（含重试链）/ manual（按钮）/ catchup（首次打开补签）。 */
    const val KEY_ORIGIN = "origin"
    const val ORIGIN_SCHEDULED = "scheduled"
    const val ORIGIN_MANUAL = "manual"
    const val ORIGIN_CATCHUP = "catchup"

    /** 重试链已尝试的轮次（1 起算），见 [enqueueRetry]。 */
    const val KEY_ATTEMPT = "attempt"

    /** 重试链标识 = 链首任务的目标日期；同一天的多轮重试共用它。 */
    const val KEY_CHAIN = "chain"

    /** 失败重试间隔：固定 10 分钟（不用 WorkManager 自带的「间隔 × 轮次」退避）。 */
    const val RETRY_DELAY_MINUTES = 10L

    /** 重试链最多尝试几轮（含首轮）：约 20 分钟内跑完。 */
    const val MAX_RUN_ATTEMPTS = 3

    fun constraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .build()

    /** 某天窗口内的随机落点。 */
    private fun slotOf(date: LocalDate): ZonedDateTime =
        date.atTime(WINDOW_START_HOUR, 0).atZone(CN_ZONE)
            .plusMinutes(Random.nextLong(0L, JITTER_MINUTES.toLong() + 1))

    /**
     * 当日「最晚应该跑完」的时刻：08:50 首轮 + 两次 10 分钟重试 = 09:10。
     * 超过该时刻仍无任何结果即视为 MISSED（UI 提示未执行，不自动补签）。
     */
    fun lastExpectedFinish(date: LocalDate): ZonedDateTime =
        date.atTime(WINDOW_START_HOUR, 0).atZone(CN_ZONE)
            .plusMinutes(JITTER_MINUTES + (MAX_RUN_ATTEMPTS - 1) * RETRY_DELAY_MINUTES)

    /**
     * 下一次执行时刻：今天窗口的落点还没过就用今天，否则顺延到明天。
     * （留 1 分钟余量，避免「刚算完就过期」导致任务立刻执行。）
     */
    fun nextTarget(now: ZonedDateTime = ZonedDateTime.now(CN_ZONE)): ZonedDateTime {
        val todaySlot = slotOf(now.toLocalDate())
        return if (todaySlot.isAfter(now.plusMinutes(1))) todaySlot
        else slotOf(now.toLocalDate().plusDays(1))
    }

    /**
     * App 启动时调用：只确保「下一次定时」在队列里。
     * 用目标日期做唯一任务名 + `KEEP`，反复调用不会堆任务。
     * **不再在这里补签**（1.5.0 起打开 App 不再无条件触发签到）。
     */
    fun ensureScheduled(context: Context, kind: String, worker: Class<out ListenableWorker>) {
        val wm = WorkManager.getInstance(context)
        val now = ZonedDateTime.now(CN_ZONE)
        val target = nextTarget(now)
        enqueue(
            wm,
            uniqueName(kind, target.toLocalDate()),
            worker,
            Duration.between(now, target).toMillis(),
            chainId = target.toLocalDate().toString(),
        )
    }

    /**
     * Worker 跑起来后调用：把下一天排上（固定排明天，名字必然与当前任务不同）。
     */
    fun scheduleNext(context: Context, kind: String, worker: Class<out ListenableWorker>) {
        val now = ZonedDateTime.now(CN_ZONE)
        val target = slotOf(now.toLocalDate().plusDays(1))
        enqueue(
            WorkManager.getInstance(context),
            uniqueName(kind, target.toLocalDate()),
            worker,
            Duration.between(now, target).toMillis(),
            chainId = target.toLocalDate().toString(),
        )
    }

    /**
     * 失败后的下一轮重试：延迟固定 [RETRY_DELAY_MINUTES] 分钟再跑一次。
     * 唯一名带轮次所以天然唯一，用 `KEEP` 不会取消正在运行的任务。
     */
    fun enqueueRetry(
        context: Context,
        kind: String,
        worker: Class<out ListenableWorker>,
        chainId: String,
        nextAttempt: Int,
    ) {
        val request = OneTimeWorkRequest.Builder(worker)
            .setConstraints(constraints())
            .setInitialDelay(RETRY_DELAY_MINUTES, TimeUnit.MINUTES)
            .setInputData(
                Data.Builder()
                    .putString(KEY_CHAIN, chainId)
                    .putInt(KEY_ATTEMPT, nextAttempt)
                    .putString(KEY_ORIGIN, ORIGIN_SCHEDULED)
                    .build()
            )
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(retryName(kind, chainId, nextAttempt), ExistingWorkPolicy.KEEP, request)
    }

    /**
     * 首次打开补签：仅由 [OpenCatchup] 判定通过后调用。
     * 使用独立唯一名，单轮执行不续接 10 分钟重试链。
     */
    fun enqueueCatchup(
        context: Context,
        kind: String,
        worker: Class<out ListenableWorker>,
        chainId: String,
    ) {
        val request = OneTimeWorkRequest.Builder(worker)
            .setConstraints(constraints())
            .setInputData(
                Data.Builder()
                    .putString(KEY_CHAIN, chainId)
                    .putInt(KEY_ATTEMPT, 1)
                    .putString(KEY_ORIGIN, ORIGIN_CATCHUP)
                    .build()
            )
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("${kind}_${chainId}_open_catchup", ExistingWorkPolicy.KEEP, request)
    }

    private fun uniqueName(kind: String, date: LocalDate) = "${kind}_$date"

    /** 重试轮唯一名：`{kind}_{链首日期}_retry_{轮次}`（轮次从 2 起）。 */
    private fun retryName(kind: String, chainId: String, attempt: Int) =
        "${kind}_${chainId}_retry_$attempt"

    private fun enqueue(
        wm: WorkManager,
        name: String,
        worker: Class<out ListenableWorker>,
        delayMillis: Long,
        chainId: String,
    ) {
        val request = OneTimeWorkRequest.Builder(worker)
            .setConstraints(constraints())
            .setInitialDelay(delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setInputData(
                Data.Builder()
                    .putString(KEY_CHAIN, chainId)
                    .putInt(KEY_ATTEMPT, 1)
                    .putString(KEY_ORIGIN, ORIGIN_SCHEDULED)
                    .build()
            )
            .build()
        wm.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * 取消 1.2.0 之前注册的周期任务（`trae_checkin` / `workbuddy_checkin`）。
     */
    fun cancelLegacyPeriodic(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork("trae_checkin")
        wm.cancelUniqueWork("workbuddy_checkin")
    }

    /**
     * 清理旧版 `_catchup` 命名任务（1.4.x 打开 App 自动补签的遗留）。
     * 升级到 1.5.0 时调用一次，避免新旧逻辑在同一时刻重复补签。
     */
    fun cancelLegacyCatchup(context: Context, kind: String) {
        val wm = WorkManager.getInstance(context)
        val today = cnToday().toString()
        wm.cancelUniqueWork("${kind}_${today}_catchup")
    }
}
