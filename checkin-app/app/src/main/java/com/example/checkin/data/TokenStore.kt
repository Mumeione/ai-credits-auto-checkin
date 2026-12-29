package com.example.checkin.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "auth")

data class TraeAccount(
    val id: String,
    val name: String,
    val access: String,
    val refresh: String,
    val device: String,
    val lastResult: String = "",
    val nickname: String = "",
    val hint: String = "",
    val identityKeys: List<String> = emptyList(),
    /** 最近一次确认「今日是否已签到」的东八区日期（yyyy-MM-dd）；未确认过为空。 */
    val checkedInDate: String = "",
    /** 与 [checkedInDate] 对应的确认结果：true 已签到 / false 未签到 / null 未知。 */
    val checkedIn: Boolean? = null,
    /** 最近一次成功刷新额度/签到积分的时间（毫秒）；0 表示从未查到过。 */
    val creditAt: Long = 0L,
    /** 今日签到到账积分（与 [creditDate] 同一天才有效）；未知为 null。 */
    val todayCredit: Int? = null,
    val creditDate: String = "",
    /** 额度已用 / 总额（来自 usage_summary）；未查到为 null。 */
    val quotaUsed: Double? = null,
    val quotaTotal: Double? = null,
    val machineId: String = "",
    val devicePub: String = "",
    val devicePriv: String = "",
    val platformCode: String = "IDE_PC",
    val clientId: String = "ono9krqynydwx5",
    val appVersion: String = "",
    val authSource: String = "desktop_extract",
    val authState: String = AuthStatus.ACTIVE,
    val authErrorCode: Int = 0,
    val authErrorMsg: String = "",
    val lastAuthChangeAt: Long = 0L,
) {
    fun isAutoSkipped(): Boolean = AuthStatus.isAutoSkipped(authState)
    fun needsReauthAttention(): Boolean = AuthStatus.needsAttention(authState)

    fun display(): AccountDisplay = AccountIdentity.traeDisplay(
        fallbackName = name,
        nickname = nickname,
        hint = hint,
        userId = Jwt.traeUserId(access).orEmpty(),
    )
}

data class WbAccount(
    val id: String,
    val name: String,
    val token: String,
    val domain: String,
    /** refreshToken：插件接口续期凭据，每次续期会轮换，必须写回（见 WorkBuddyApi）。 */
    val refresh: String = "",
    val lastResult: String = "",
    val nickname: String = "",
    /** 手机号后 4 位（只存尾号，不存完整手机号）。 */
    val phoneTail: String = "",
    val identityKeys: List<String> = emptyList(),
    /** 最近一次确认「今日是否已签到」的东八区日期（yyyy-MM-dd）；未确认过为空。 */
    val checkedInDate: String = "",
    /** 与 [checkedInDate] 对应的确认结果：true 已签到 / false 未签到 / null 未知。 */
    val checkedIn: Boolean? = null,
    /** 最近一次成功刷新余额/签到积分的时间（毫秒）；0 表示从未查到过。 */
    val creditAt: Long = 0L,
    /** 今日签到到账积分（与 [creditDate] 同一天才有效）；未知为 null。 */
    val todayCredit: Int? = null,
    val creditDate: String = "",
    /** 剩余积分（WorkBuddy 余额接口 TotalCredits）；未查到为 null。 */
    val balance: Double? = null,
    /** 本期累计签到积分（checkin-activity-status 的 total_credits）；未查到为 null。 */
    val periodCredits: Int? = null,
    val enterpriseId: String = "",
    val deviceToken: String = "",
    val deviceTokenAt: Long = 0L,
    val authSource: String = "desktop_extract",
    val authState: String = AuthStatus.ACTIVE,
    val authErrorCode: Int = 0,
    val authErrorMsg: String = "",
    val lastAuthChangeAt: Long = 0L,
) {
    fun isAutoSkipped(): Boolean = AuthStatus.isAutoSkipped(authState)
    fun needsReauthAttention(): Boolean = AuthStatus.needsAttention(authState)

    fun display(): AccountDisplay {
        val profile = AccountIdentity.wbProfileFromToken(token)
        return AccountIdentity.wbDisplay(
            fallbackName = name,
            nickname = nickname.ifBlank { profile.nickname },
            phoneTail = phoneTail.ifBlank { profile.phoneTail },
        )
    }
}

/** 导入结果：区分「新增」与「覆盖更新」，UI 据此给出准确提示。 */
enum class ImportOutcome { ADDED, UPDATED }

data class ImportResult(val name: String, val outcome: ImportOutcome, val label: String = name)

/** 启动迁移清理结果：无效旧凭据条数 / 合并掉的重复条数。 */
data class CleanupSummary(val invalidRemoved: Int = 0, val duplicatesMerged: Int = 0) {
    val changed: Boolean get() = invalidRemoved > 0 || duplicatesMerged > 0
}

/** TokenStore 进程内写锁：串行化「读列表 → 判断重复 → 写回」，避免导入连点/并发导致重复新增。 */
private object TokenStoreGate {
    val mutex = Mutex()
}

/**
 * 多账号凭据存储：按平台各存一个 JSON 数组，账号名自动编号（账号1、账号2……）。
 * 旧版单账号扁平 key 在首次访问时一次性迁移为一个账号。
 *
 * 「同一个账号」的判定（1.5.0 强化为多身份键）：
 * - 不再只看单一 Token 字符串：每个账号可带多个稳定身份键（WorkBuddy 的 sub/uid/手机号、
 *   Trae 的 data.id），与新导入的键**任意交集即命中**，覆盖更新并保留原编号/名称；
 * - 写操作统一经 [TokenStoreGate] 串行，避免读改写竞态；
 * - 旧版加密对象占位记录在启动/导入时自动清理，历史重复自动合并。
 */
class TokenStore(private val context: Context) {

    companion object {
        private val TRAE_ACCOUNTS = stringPreferencesKey("trae_accounts_json")
        private val WB_ACCOUNTS = stringPreferencesKey("wb_accounts_json")
        private val WB_SEND_DEVICE_TOKEN = booleanPreferencesKey("wb_send_stored_device_token")

        // 旧版单账号 key，仅用于迁移
        private val LEGACY_TRAE_ACCESS = stringPreferencesKey("trae_access_token")
        private val LEGACY_TRAE_REFRESH = stringPreferencesKey("trae_refresh_token")
        private val LEGACY_TRAE_DEVICE = stringPreferencesKey("trae_device_id")
        private val LEGACY_WB_TOKEN = stringPreferencesKey("wb_access_token")
        private val LEGACY_WB_DOMAIN = stringPreferencesKey("wb_domain")
    }

    // ---------- 迁移 ----------

    /** 调用方必须已持有 [TokenStoreGate.mutex]。 */
    private suspend fun migrateLocked() {
        context.dataStore.edit { prefs ->
            if (!prefs.contains(TRAE_ACCOUNTS)) {
                val access = prefs[LEGACY_TRAE_ACCESS] ?: ""
                if (access.isNotBlank()) {
                    val arr = JSONArray().put(
                        JSONObject()
                            .put("id", UUID.randomUUID().toString())
                            .put("name", "账号1")
                            .put("access", access)
                            .put("refresh", prefs[LEGACY_TRAE_REFRESH] ?: "")
                            .put("device", prefs[LEGACY_TRAE_DEVICE] ?: "")
                            .put("last_result", "")
                    )
                    prefs[TRAE_ACCOUNTS] = arr.toString()
                }
                prefs.remove(LEGACY_TRAE_ACCESS)
                prefs.remove(LEGACY_TRAE_REFRESH)
                prefs.remove(LEGACY_TRAE_DEVICE)
            }
            if (!prefs.contains(WB_ACCOUNTS)) {
                val token = prefs[LEGACY_WB_TOKEN] ?: ""
                if (token.isNotBlank()) {
                    val arr = JSONArray().put(
                        JSONObject()
                            .put("id", UUID.randomUUID().toString())
                            .put("name", "账号1")
                            .put("token", token)
                            .put("domain", prefs[LEGACY_WB_DOMAIN] ?: "")
                            .put("refresh", "")
                            .put("last_result", "")
                    )
                    prefs[WB_ACCOUNTS] = arr.toString()
                }
                prefs.remove(LEGACY_WB_TOKEN)
                prefs.remove(LEGACY_WB_DOMAIN)
            }
        }
    }

    private fun parseKeys(o: JSONObject): List<String> {
        val arr = o.optJSONArray("keys") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).takeIf { it.isNotBlank() }
        }
    }

    private fun readCheckedIn(o: JSONObject): Boolean? =
        if (o.has("checked_in") && !o.isNull("checked_in")) o.optBoolean("checked_in") else null

    private fun readIntOrNull(o: JSONObject, key: String): Int? =
        if (o.has(key) && !o.isNull(key)) o.optInt(key) else null

    private fun readDoubleOrNull(o: JSONObject, key: String): Double? =
        if (o.has(key) && !o.isNull(key)) o.optDouble(key).takeIf { !it.isNaN() } else null

    private fun putOrNull(obj: JSONObject, key: String, value: Any?): JSONObject =
        obj.put(key, value ?: JSONObject.NULL)

    private fun putCheckedIn(obj: JSONObject, date: String, state: Boolean?): JSONObject {
        obj.put("checked_in_date", date)
        obj.put("checked_in", if (state == null) JSONObject.NULL else state)
        return obj
    }

    private fun keysToJson(keys: List<String>): JSONArray {
        val arr = JSONArray()
        keys.distinct().forEach { arr.put(it) }
        return arr
    }

    private fun traeKeysOf(acc: TraeAccount): List<String> =
        (acc.identityKeys + AccountIdentity.traeKeys(acc.access, acc.refresh)).distinct()

    private fun wbKeysOf(acc: WbAccount): List<String> =
        (acc.identityKeys + AccountIdentity.wbKeys(acc.token)).distinct()

    // ---------- Trae ----------

    private suspend fun readTraeLocked(): List<TraeAccount> {
        migrateLocked()
        val raw = context.dataStore.data.first()[TRAE_ACCOUNTS] ?: return emptyList()
        val arr = JSONArray(raw)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            TraeAccount(
                id = o.optString("id"),
                name = o.optString("name"),
                access = o.optString("access"),
                refresh = o.optString("refresh"),
                device = o.optString("device"),
                lastResult = o.optString("last_result"),
                nickname = o.optString("nickname"),
                hint = o.optString("hint"),
                identityKeys = parseKeys(o),
                checkedInDate = o.optString("checked_in_date"),
                checkedIn = readCheckedIn(o),
                creditAt = o.optLong("credit_at", 0L),
                todayCredit = readIntOrNull(o, "today_credit"),
                creditDate = o.optString("credit_date"),
                quotaUsed = readDoubleOrNull(o, "quota_used"),
                quotaTotal = readDoubleOrNull(o, "quota_total"),
                machineId = o.optString("machine_id"),
                devicePub = o.optString("device_pub"),
                devicePriv = o.optString("device_priv"),
                platformCode = o.optString("platform_code", "IDE_PC").ifBlank { "IDE_PC" },
                clientId = o.optString("client_id", "ono9krqynydwx5").ifBlank { "ono9krqynydwx5" },
                appVersion = o.optString("app_version"),
                authSource = o.optString("auth_source", "desktop_extract"),
                authState = o.optString("auth_state", AuthStatus.ACTIVE).ifBlank { AuthStatus.ACTIVE },
                authErrorCode = o.optInt("auth_error_code", 0),
                authErrorMsg = o.optString("auth_error_msg"),
                lastAuthChangeAt = o.optLong("last_auth_change_at", 0L),
            )
        }
    }

    suspend fun getTraeAccounts(): List<TraeAccount> =
        TokenStoreGate.mutex.withLock { readTraeLocked() }

    /**
     * 追加账号；若判定为同一账号（任意身份键交集 / Token 相同）
     * 则**覆盖更新并保留原编号与账号名**，同时补齐昵称与尾号。
     */
    suspend fun addTraeAccount(
        access: String,
        refresh: String,
        device: String,
        nickname: String = "",
        phoneHint: String = "",
        userId: String = "",
        machineId: String = "",
        devicePub: String = "",
        devicePriv: String = "",
        platformCode: String = "IDE_PC",
        clientId: String = "",
        appVersion: String = "",
        authSource: String = "import_json",
        targetId: String? = null,
    ): ImportResult = TokenStoreGate.mutex.withLock {
        cleanupTraeLocked()
        val current = readTraeLocked()
        val newKeys = AccountIdentity.traeKeys(access, refresh, userId)
        val idx = if (targetId != null) {
            current.indexOfFirst { it.id == targetId }
        } else current.indexOfFirst { existing ->
            AccountIdentity.matches(traeKeysOf(existing), newKeys) ||
                (access.isNotBlank() && existing.access == access) ||
                (refresh.isNotBlank() && existing.refresh.isNotBlank() && existing.refresh == refresh)
        }
        val finalNickname = nickname.trim()
        val finalHint = if (phoneHint.isNotBlank()) {
            phoneHint.trim()
        } else if (userId.trim().length >= 4) {
            "ID ${userId.trim().takeLast(4)}"
        } else {
            ""
        }
        if (idx >= 0) {
            val old = current[idx]
            val updated = old.copy(
                access = access.ifBlank { old.access },
                refresh = refresh.ifBlank { old.refresh },
                device = device.ifBlank { old.device },
                nickname = finalNickname.ifBlank { old.nickname },
                hint = finalHint.ifBlank { old.hint },
                lastResult = "",
                // 保留旧键并与新键取并集，避免新 Token 缺少某字段时丢掉可匹配身份
                identityKeys = (old.identityKeys + newKeys).distinct(),
                machineId = machineId.ifBlank { old.machineId },
                devicePub = devicePub.ifBlank { old.devicePub },
                devicePriv = devicePriv.ifBlank { old.devicePriv },
                platformCode = platformCode.ifBlank { old.platformCode },
                clientId = clientId.ifBlank { old.clientId },
                appVersion = appVersion.ifBlank { old.appVersion },
                authSource = authSource.ifBlank { old.authSource },
                authState = AuthStatus.ACTIVE,
                authErrorCode = 0,
                authErrorMsg = "",
                lastAuthChangeAt = System.currentTimeMillis(),
            )
            saveTraeAccountsLocked(current.toMutableList().apply { set(idx, updated) })
            return@withLock ImportResult(updated.name, ImportOutcome.UPDATED, updated.display().fullLabel)
        }
        val name = nextName(current.map { it.name })
        val created = TraeAccount(
            id = UUID.randomUUID().toString(),
            name = name,
            access = access,
            refresh = refresh,
            device = device,
            nickname = finalNickname,
            hint = finalHint,
            identityKeys = newKeys,
            machineId = machineId,
            devicePub = devicePub,
            devicePriv = devicePriv,
            platformCode = platformCode.ifBlank { "IDE_PC" },
            clientId = clientId.ifBlank { "ono9krqynydwx5" },
            appVersion = appVersion,
            authSource = authSource.ifBlank { "import_json" },
        )
        saveTraeAccountsLocked(current + created)
        ImportResult(name, ImportOutcome.ADDED, created.display().fullLabel)
    }

    /** 原子局部更新：锁内重读最新对象再应用 transform，绝不拿外部旧快照覆盖刚轮换的新 RT。 */
    suspend fun patchTraeAccount(id: String, transform: (TraeAccount) -> TraeAccount): TraeAccount? =
        TokenStoreGate.mutex.withLock {
            val current = readTraeLocked()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return@withLock null
            val updated = transform(current[idx]).let { u ->
                u.copy(identityKeys = (u.identityKeys + AccountIdentity.traeKeys(u.access, u.refresh)).distinct())
            }
            saveTraeAccountsLocked(current.toMutableList().apply { set(idx, updated) })
            updated
        }

    suspend fun updateTraeAccount(account: TraeAccount) {
        TokenStoreGate.mutex.withLock {
            val current = readTraeLocked()
            val idx = current.indexOfFirst { it.id == account.id }
            if (idx >= 0) {
                saveTraeAccountsLocked(current.toMutableList().apply { set(idx, account) })
            }
        }
    }

    suspend fun removeTraeAccount(id: String) {
        TokenStoreGate.mutex.withLock {
            val current = readTraeLocked()
            if (current.any { it.id == id }) {
                saveTraeAccountsLocked(current.filterNot { it.id == id })
            }
        }
    }

    private suspend fun saveTraeAccountsLocked(accounts: List<TraeAccount>) {
        val arr = JSONArray()
        accounts.forEach { a ->
            arr.put(
                putCheckedIn(
                    JSONObject()
                        .put("id", a.id).put("name", a.name)
                        .put("access", a.access).put("refresh", a.refresh)
                        .put("device", a.device).put("last_result", a.lastResult)
                        .put("nickname", a.nickname).put("hint", a.hint)
                        .put("keys", keysToJson(a.identityKeys))
                        .put("machine_id", a.machineId)
                        .put("device_pub", a.devicePub).put("device_priv", a.devicePriv)
                        .put("platform_code", a.platformCode).put("client_id", a.clientId)
                        .put("app_version", a.appVersion).put("auth_source", a.authSource)
                        .put("auth_state", a.authState).put("auth_error_code", a.authErrorCode)
                        .put("auth_error_msg", a.authErrorMsg).put("last_auth_change_at", a.lastAuthChangeAt)
                        .put("credit_at", a.creditAt).put("credit_date", a.creditDate)
                        .also {
                            putOrNull(it, "today_credit", a.todayCredit)
                            putOrNull(it, "quota_used", a.quotaUsed)
                            putOrNull(it, "quota_total", a.quotaTotal)
                        },
                    a.checkedInDate,
                    a.checkedIn,
                )
            )
        }
        context.dataStore.edit { it[TRAE_ACCOUNTS] = arr.toString() }
    }

    /** 清理旧版无效占位凭据 + 合并历史重复（调用方需持锁）。 */
    private suspend fun cleanupTraeLocked(): CleanupSummary {
        val raw = readTraeLocked()
        var invalid = 0
        var merged = 0
        val kept = mutableListOf<TraeAccount>()
        for (acc in raw) {
            if (AccountIdentity.isLegacyInvalidToken(acc.access)) {
                invalid++
                continue
            }
            val keys = traeKeysOf(acc)
            val idx = kept.indexOfFirst { AccountIdentity.matches(traeKeysOf(it), keys) }
            if (idx >= 0) {
                kept[idx] = mergeTrae(kept[idx], acc, keys)
                merged++
            } else {
                kept.add(acc)
            }
        }
        if (invalid > 0 || merged > 0) saveTraeAccountsLocked(kept)
        return CleanupSummary(invalid, merged)
    }

    private fun mergeTrae(keep: TraeAccount, dup: TraeAccount, dupKeys: List<String>): TraeAccount {
        val daySource = when {
            dup.checkedInDate > keep.checkedInDate -> dup
            dup.checkedInDate < keep.checkedInDate -> keep
            else -> if (dup.checkedIn != null) dup else keep
        }
        val statsSource = if (dup.creditAt >= keep.creditAt) dup else keep
        return keep.copy(
            access = keep.access.ifBlank { dup.access },
            refresh = keep.refresh.ifBlank { dup.refresh },
            device = keep.device.ifBlank { dup.device },
            nickname = keep.nickname.ifBlank { dup.nickname },
            hint = keep.hint.ifBlank { dup.hint },
            // 列表靠后的重复项通常是较新导入/更新的记录，结果优先取它
            lastResult = dup.lastResult.ifBlank { keep.lastResult },
            identityKeys = (traeKeysOf(keep) + dupKeys).distinct(),
            checkedInDate = daySource.checkedInDate,
            checkedIn = daySource.checkedIn,
            creditAt = statsSource.creditAt,
            todayCredit = statsSource.todayCredit,
            creditDate = statsSource.creditDate,
            quotaUsed = statsSource.quotaUsed,
            quotaTotal = statsSource.quotaTotal,
        )
    }

    // ---------- WorkBuddy ----------

    private suspend fun readWbLocked(): List<WbAccount> {
        migrateLocked()
        val raw = context.dataStore.data.first()[WB_ACCOUNTS] ?: return emptyList()
        val arr = JSONArray(raw)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            WbAccount(
                id = o.optString("id"),
                name = o.optString("name"),
                token = o.optString("token"),
                domain = o.optString("domain"),
                refresh = o.optString("refresh"),
                lastResult = o.optString("last_result"),
                nickname = o.optString("nickname"),
                phoneTail = o.optString("phone_tail"),
                identityKeys = parseKeys(o),
                checkedInDate = o.optString("checked_in_date"),
                checkedIn = readCheckedIn(o),
                creditAt = o.optLong("credit_at", 0L),
                todayCredit = readIntOrNull(o, "today_credit"),
                creditDate = o.optString("credit_date"),
                balance = readDoubleOrNull(o, "balance"),
                periodCredits = readIntOrNull(o, "period_credits"),
                enterpriseId = o.optString("enterprise_id"),
                deviceToken = o.optString("device_token"),
                deviceTokenAt = o.optLong("device_token_at", 0L),
                authSource = o.optString("auth_source", "desktop_extract"),
                authState = o.optString("auth_state", AuthStatus.ACTIVE).ifBlank { AuthStatus.ACTIVE },
                authErrorCode = o.optInt("auth_error_code", 0),
                authErrorMsg = o.optString("auth_error_msg"),
                lastAuthChangeAt = o.optLong("last_auth_change_at", 0L),
            )
        }
    }

    suspend fun getWbAccounts(): List<WbAccount> =
        TokenStoreGate.mutex.withLock { readWbLocked() }

    /** 追加账号；同一账号（任意身份键交集 / Token 相同）覆盖更新并保留原编号。 */
    suspend fun addWbAccount(
        token: String,
        domain: String,
        refresh: String = "",
        nickname: String = "",
        phoneTail: String = "",
        uid: String = "",
        enterpriseId: String = "",
        deviceToken: String = "",
        deviceTokenAt: Long = 0L,
        authSource: String = "import_json",
        targetId: String? = null,
    ): ImportResult = TokenStoreGate.mutex.withLock {
        cleanupWbLocked()
        val current = readWbLocked()
        val newKeys = AccountIdentity.wbKeys(token, uid)
        val idx = if (targetId != null) {
            current.indexOfFirst { it.id == targetId }
        } else current.indexOfFirst { existing ->
            AccountIdentity.matches(wbKeysOf(existing), newKeys) ||
                (token.isNotBlank() && existing.token == token) ||
                (refresh.isNotBlank() && existing.refresh.isNotBlank() && existing.refresh == refresh)
        }
        val profile = AccountIdentity.wbProfileFromToken(token)
        val finalNickname = nickname.trim().ifBlank { profile.nickname }
        val finalTail = phoneTail.trim().takeIf { it.length >= 4 }?.takeLast(4)
            ?: profile.phoneTail
        if (idx >= 0) {
            val old = current[idx]
            val updated = old.copy(
                token = token.ifBlank { old.token },
                domain = domain.ifBlank { old.domain },
                refresh = refresh.ifBlank { old.refresh },
                nickname = finalNickname.ifBlank { old.nickname },
                phoneTail = finalTail.ifBlank { old.phoneTail },
                lastResult = "",
                // 保留旧键并与新键取并集，避免 Token 轮换/字段缺失导致再次重复添加
                identityKeys = (old.identityKeys + newKeys).distinct(),
                enterpriseId = enterpriseId.ifBlank { old.enterpriseId },
                deviceToken = deviceToken.ifBlank { old.deviceToken },
                deviceTokenAt = if (deviceTokenAt > 0L) deviceTokenAt else old.deviceTokenAt,
                authSource = authSource.ifBlank { old.authSource },
                authState = AuthStatus.ACTIVE,
                authErrorCode = 0,
                authErrorMsg = "",
                lastAuthChangeAt = System.currentTimeMillis(),
            )
            saveWbAccountsLocked(current.toMutableList().apply { set(idx, updated) })
            return@withLock ImportResult(updated.name, ImportOutcome.UPDATED, updated.display().fullLabel)
        }
        val name = nextName(current.map { it.name })
        val created = WbAccount(
            id = UUID.randomUUID().toString(),
            name = name,
            token = token,
            domain = domain.ifBlank { "https://copilot.tencent.com" },
            refresh = refresh,
            nickname = finalNickname,
            phoneTail = finalTail,
            identityKeys = newKeys,
            enterpriseId = enterpriseId,
            deviceToken = deviceToken,
            deviceTokenAt = deviceTokenAt,
            authSource = authSource.ifBlank { "import_json" },
        )
        saveWbAccountsLocked(current + created)
        ImportResult(name, ImportOutcome.ADDED, created.display().fullLabel)
    }

    suspend fun patchWbAccount(id: String, transform: (WbAccount) -> WbAccount): WbAccount? =
        TokenStoreGate.mutex.withLock {
            val current = readWbLocked()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return@withLock null
            val updated = transform(current[idx]).let { u ->
                u.copy(identityKeys = (u.identityKeys + AccountIdentity.wbKeys(u.token)).distinct())
            }
            saveWbAccountsLocked(current.toMutableList().apply { set(idx, updated) })
            updated
        }

    suspend fun updateWbAccount(account: WbAccount) {
        TokenStoreGate.mutex.withLock {
            val current = readWbLocked()
            val idx = current.indexOfFirst { it.id == account.id }
            if (idx >= 0) {
                saveWbAccountsLocked(current.toMutableList().apply { set(idx, account) })
            }
        }
    }

    suspend fun removeWbAccount(id: String) {
        TokenStoreGate.mutex.withLock {
            val current = readWbLocked()
            if (current.any { it.id == id }) {
                saveWbAccountsLocked(current.filterNot { it.id == id })
            }
        }
    }

    private suspend fun saveWbAccountsLocked(accounts: List<WbAccount>) {
        val arr = JSONArray()
        accounts.forEach { a ->
            arr.put(
                putCheckedIn(
                    JSONObject()
                        .put("id", a.id).put("name", a.name)
                        .put("token", a.token).put("domain", a.domain)
                        .put("refresh", a.refresh)
                        .put("last_result", a.lastResult)
                        .put("nickname", a.nickname).put("phone_tail", a.phoneTail)
                        .put("keys", keysToJson(a.identityKeys))
                        .put("enterprise_id", a.enterpriseId)
                        .put("device_token", a.deviceToken).put("device_token_at", a.deviceTokenAt)
                        .put("auth_source", a.authSource)
                        .put("auth_state", a.authState).put("auth_error_code", a.authErrorCode)
                        .put("auth_error_msg", a.authErrorMsg).put("last_auth_change_at", a.lastAuthChangeAt)
                        .put("credit_at", a.creditAt).put("credit_date", a.creditDate)
                        .also {
                            putOrNull(it, "today_credit", a.todayCredit)
                            putOrNull(it, "balance", a.balance)
                            putOrNull(it, "period_credits", a.periodCredits)
                        },
                    a.checkedInDate,
                    a.checkedIn,
                )
            )
        }
        context.dataStore.edit { it[WB_ACCOUNTS] = arr.toString() }
    }

    private suspend fun cleanupWbLocked(): CleanupSummary {
        val raw = readWbLocked()
        var invalid = 0
        var merged = 0
        val kept = mutableListOf<WbAccount>()
        for (acc in raw) {
            if (AccountIdentity.isLegacyInvalidToken(acc.token)) {
                invalid++
                continue
            }
            val keys = wbKeysOf(acc)
            val idx = kept.indexOfFirst { AccountIdentity.matches(wbKeysOf(it), keys) }
            if (idx >= 0) {
                kept[idx] = mergeWb(kept[idx], acc, keys)
                merged++
            } else {
                kept.add(acc)
            }
        }
        if (invalid > 0 || merged > 0) saveWbAccountsLocked(kept)
        return CleanupSummary(invalid, merged)
    }

    private fun mergeWb(keep: WbAccount, dup: WbAccount, dupKeys: List<String>): WbAccount {
        val daySource = when {
            dup.checkedInDate > keep.checkedInDate -> dup
            dup.checkedInDate < keep.checkedInDate -> keep
            else -> if (dup.checkedIn != null) dup else keep
        }
        val statsSource = if (dup.creditAt >= keep.creditAt) dup else keep
        return keep.copy(
            token = keep.token.ifBlank { dup.token },
            domain = keep.domain.ifBlank { dup.domain },
            refresh = keep.refresh.ifBlank { dup.refresh },
            nickname = keep.nickname.ifBlank { dup.nickname },
            phoneTail = keep.phoneTail.ifBlank { dup.phoneTail },
            // 列表靠后的重复项通常是较新导入/更新的记录，结果优先取它
            lastResult = dup.lastResult.ifBlank { keep.lastResult },
            identityKeys = (wbKeysOf(keep) + dupKeys).distinct(),
            checkedInDate = daySource.checkedInDate,
            checkedIn = daySource.checkedIn,
            creditAt = statsSource.creditAt,
            todayCredit = statsSource.todayCredit,
            creditDate = statsSource.creditDate,
            balance = statsSource.balance,
            periodCredits = statsSource.periodCredits,
        )
    }

    // ---------- 统一清理入口 ----------

    /** 启动时调用：清理旧版无效占位凭据并合并重复账号（幂等）。 */
    suspend fun cleanupLegacyAndDuplicates(): CleanupSummary = TokenStoreGate.mutex.withLock {
        val trae = cleanupTraeLocked()
        val wb = cleanupWbLocked()
        CleanupSummary(
            invalidRemoved = trae.invalidRemoved + wb.invalidRemoved,
            duplicatesMerged = trae.duplicatesMerged + wb.duplicatesMerged,
        )
    }

    // ---------- 全局开关 ----------

    /** 是否在请求里发送导入凭据附带的 X-Device-Token 快照（默认 false，避免发过期 token）。 */
    suspend fun getWbSendDeviceToken(): Boolean =
        context.dataStore.data.first()[WB_SEND_DEVICE_TOKEN] ?: false

    suspend fun setWbSendDeviceToken(enabled: Boolean) {
        context.dataStore.edit { it[WB_SEND_DEVICE_TOKEN] = enabled }
    }

    // ---------- 命名 ----------

    /** 账号名续号：取现有"账号N"的最大 N+1，避免删除中间账号后重名。 */
    private fun nextName(names: List<String>): String {
        val max = names.mapNotNull {
            Regex("^账号(\\d+)$").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }.maxOrNull() ?: 0
        return "账号${max + 1}"
    }
}
