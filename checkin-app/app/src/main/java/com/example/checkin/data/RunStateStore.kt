package com.example.checkin.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import java.time.LocalDate

private val Context.runStateDataStore: DataStore<Preferences> by preferencesDataStore(name = "run_state")

/** 持久化的「当日自动签到」最终状态（只由定时/重试链写入，手动与补签不覆盖）。 */
enum class RunStatus { NONE, RETRYING, SUCCESS, FAILED }

/** 由定时链一次执行的结果汇总出要落盘的 [RunStatus]。 */
fun scheduledRunStatus(allOk: Boolean, retryable: Boolean, finalAttempt: Boolean): RunStatus = when {
    allOk -> RunStatus.SUCCESS
    retryable && !finalAttempt -> RunStatus.RETRYING
    else -> RunStatus.FAILED
}

/**
 * 每日自动签到状态存储（独立 DataStore，与凭据分开）。
 *
 * 只记录「定时 / 重试链」的自动签到状态与「首次打开补签」标记；
 * 手动签到不写每日状态，避免把自动失败覆盖掉。
 */
class RunStateStore(private val context: Context) {

    companion object {
        private val LAST_OPEN_DATE = stringPreferencesKey("last_open_date")
        private const val RUN_PREFIX = "run_"
        private const val CATCHUP_PREFIX = "catchup_"

        private fun runKey(platform: String, date: LocalDate) =
            stringPreferencesKey("$RUN_PREFIX${platform}_$date")

        private fun catchupKey(platform: String, date: LocalDate) =
            booleanPreferencesKey("$CATCHUP_PREFIX${platform}_$date")
    }

    /** 记录本次打开：若为当日首次返回 true，并把 last_open_date 更新为今天。 */
    suspend fun markOpened(date: LocalDate): Boolean {
        var first = false
        context.runStateDataStore.edit { prefs ->
            val last = prefs[LAST_OPEN_DATE]
            val today = date.toString()
            if (last != today) {
                first = true
                prefs[LAST_OPEN_DATE] = today
            }
        }
        return first
    }

    suspend fun record(platform: String, date: LocalDate, status: RunStatus) {
        context.runStateDataStore.edit { prefs ->
            prefs[runKey(platform, date)] = status.name
        }
    }

    suspend fun status(platform: String, date: LocalDate): RunStatus {
        val raw = context.runStateDataStore.data.first()[runKey(platform, date)] ?: return RunStatus.NONE
        return runCatching { RunStatus.valueOf(raw) }.getOrDefault(RunStatus.NONE)
    }

    suspend fun markCatchupDone(platform: String, date: LocalDate) {
        context.runStateDataStore.edit { prefs ->
            prefs[catchupKey(platform, date)] = true
        }
    }

    suspend fun isCatchupDone(platform: String, date: LocalDate): Boolean =
        context.runStateDataStore.data.first()[catchupKey(platform, date)] == true

    /** 清理 7 天前（不含）的每日状态，避免 DataStore 无限增长（最多保留最近 8 天）。 */
    suspend fun prune(today: LocalDate) {
        val cutoff = today.minusDays(7)
        context.runStateDataStore.edit { prefs ->
            val stale = prefs.asMap().keys.filter { key ->
                if (!key.name.startsWith(RUN_PREFIX) && !key.name.startsWith(CATCHUP_PREFIX)) return@filter false
                val dateStr = key.name.takeLast(10)
                val parsed = runCatching { LocalDate.parse(dateStr) }.getOrNull()
                parsed != null && parsed.isBefore(cutoff)
            }
            stale.forEach { prefs.remove(it) }
        }
    }
}
