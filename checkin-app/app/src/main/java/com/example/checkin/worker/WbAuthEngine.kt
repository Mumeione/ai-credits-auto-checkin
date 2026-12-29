package com.example.checkin.worker

import com.example.checkin.data.AuthStatus
import com.example.checkin.data.Jwt
import com.example.checkin.data.TokenStore
import com.example.checkin.data.WbAccount
import com.example.checkin.network.ApiClient

/**
 * WorkBuddy 续期统一入口（单飞 + 锁内二次读库确认 + 新 token 先落盘）。
 *
 * 锁顺序约定：外层若持有 [WbCheckinGate] 全局锁，才可再进入这里的账号级 wbLock；
 * 严禁在持有 wbLock 时再回头拿 WbCheckinGate。账号锁只在 refresh 这一段短暂持有，
 * 不包住 status / claim 请求，避免长流程互相卡死。
 */
class WbAuthService(private val store: TokenStore) {

    /**
     * 执行一次续期。返回 null 表示「未执行刷新」（例如排队等锁期间别人已换新写回，或无需刷新）；
     * 此时调用方应重新从 store 读取最新账号。无论是否返回非空结果，都可直接重读 store 拿最新凭据。
     */
    suspend fun renew(accountId: String, triggerRt: String): WbRefreshResult? {
        if (triggerRt.isBlank()) return WbRefreshResult.MissingRefreshToken
        val sendDeviceToken = store.getWbSendDeviceToken()
        val coord = coordinatedRenew(
            lock = AccountAuthGate.wbLock(accountId),
            triggerRt = triggerRt,
            currentRt = { store.getWbAccounts().firstOrNull { it.id == accountId }?.refresh },
        ) { rt ->
            val latest = store.getWbAccounts().firstOrNull { it.id == accountId }
            val dt = if (sendDeviceToken && latest != null) latest.deviceToken else ""
            val result = WorkBuddyApi.refreshToken(rt, deviceToken = dt)
            when (result) {
                is WbRefreshResult.Success -> {
                    // ★ 第一优先级：立刻原子写回新 AT/RT，再做任何业务校验
                    store.patchWbAccount(accountId) { cur ->
                        cur.copy(
                            token = result.access,
                            refresh = result.refresh.ifBlank { cur.refresh },
                            authState = AuthStatus.ACTIVE,
                            authErrorCode = 0,
                            authErrorMsg = "",
                        )
                    }
                }
                is WbRefreshResult.SessionRevoked -> {
                    store.patchWbAccount(accountId) { cur ->
                        cur.copy(
                            authState = if (result.reason == WbRevokeReason.SESSION_EXPIRED)
                                AuthStatus.EXPIRED else AuthStatus.REVOKED,
                            authErrorCode = result.code,
                            authErrorMsg = WorkBuddyApi.revokedMessageFor(result.reason, result.code, result.rawMsg),
                            lastAuthChangeAt = System.currentTimeMillis(),
                        )
                    }
                }
                WbRefreshResult.MissingRefreshToken, is WbRefreshResult.Rejected -> {
                    store.patchWbAccount(accountId) { cur ->
                        cur.copy(
                            authState = AuthStatus.NEEDS_REAUTH,
                            authErrorCode = (result as? WbRefreshResult.Rejected)?.code ?: 0,
                            authErrorMsg = WorkBuddyApi.renewFailureText(result),
                            lastAuthChangeAt = System.currentTimeMillis(),
                        )
                    }
                }
                is WbRefreshResult.Transient -> Unit // 网络瞬时错误绝不动 authState
            }
            result
        }
        return coord.result
    }

    /** 续期失败后：重读 store 得到最新账号对象，并生成对应的 Attempt 结果。 */
    internal suspend fun attemptForRenewFailure(acc: WbAccount, result: WbRefreshResult): Pair<WbAccount, Attempt> {
        val latest = store.getWbAccounts().firstOrNull { it.id == acc.id } ?: acc
        val text = WorkBuddyApi.renewFailureText(result)
        val title = if (result is WbRefreshResult.SessionRevoked) "WorkBuddy 需重新授权" else "WorkBuddy 签到失败"
        val outcome = if (result is WbRefreshResult.Transient) CheckinOutcome.RETRYABLE else CheckinOutcome.FATAL
        return latest to Attempt(
            outcome = outcome,
            title = title,
            message = text,
            checkedInToday = null,
            authIsolated = result is WbRefreshResult.SessionRevoked,
        )
    }

    /** 只读查询今日签到状态（绝不调用 daily-checkin 领取），复用同一套续期与错误文案。 */
    suspend fun queryStatusLine(acc: WbAccount): String {
        var current = store.getWbAccounts().firstOrNull { it.id == acc.id } ?: acc
        if (current.token.isBlank() || current.domain.isBlank()) return "WorkBuddy·${acc.display().fullLabel}：凭据为空"
        if (current.isAutoSkipped()) {
            val tip = current.authErrorMsg.ifBlank { WorkBuddyApi.revokedMessageFor(WbRevokeReason.OTHER, current.authErrorCode, "") }
            return "WorkBuddy·${current.display().fullLabel}：$tip"
        }
        val sendDt = store.getWbSendDeviceToken()
        suspend fun call(a: WbAccount) = ApiClient.postRaw(
            "${a.domain}/v2/billing/meter/checkin-activity-status", "{}", "Bearer ${a.token}",
            WorkBuddyApi.buildBizHeaders(a.domain, Jwt.wbSub(a.token).orEmpty(), a.enterpriseId, if (sendDt) a.deviceToken else ""),
            connectTimeoutSec = 15, readTimeoutSec = 20,
        )

        var resp = call(current)
        var json = WorkBuddyApi.parseJson(resp.body)
        if (WorkBuddyApi.isAuthFailure(resp, json)) {
            val rr = renew(current.id, current.refresh)
            // rr == null 表示排队期间别人已刷新并写回，直接重读库拿新 token 重试即可
            if (rr != null && rr !is WbRefreshResult.Success) {
                if (rr is WbRefreshResult.Transient) {
                    return "WorkBuddy·${current.display().fullLabel}：查询失败（续期暂时未完成）${rr.msg.take(60)}"
                }
                val latest = store.getWbAccounts().firstOrNull { it.id == acc.id } ?: current
                return "WorkBuddy·${latest.display().fullLabel}：" + WorkBuddyApi.renewFailureText(rr)
            }
            current = store.getWbAccounts().firstOrNull { it.id == current.id } ?: current
            resp = call(current)
            json = WorkBuddyApi.parseJson(resp.body)
        }

        if (json == null) return "WorkBuddy·${current.display().fullLabel}：查询失败 服务端响应不是合法 JSON（HTTP ${resp.code}）"
        val data = json.optJSONObject("data")
        val statusCode = json.optInt("code")
        val label = current.display().fullLabel
        return when {
            (statusCode == 0 || statusCode == 200) && data != null -> {
                val checked = data.optBoolean("today_checked_in")
                val todayStr = cnToday().toString()
                val bal = WorkBuddyBalance.fetch(current.domain, current.token, Jwt.wbSub(current.token).orEmpty())
                val reportedCredit = data.intOrNull("today_credit") ?: data.intOrNull("daily_credit")
                val period = data.intOrNull("total_credits")
                val creditNow: Int? = if (checked) reportedCredit else 0
                store.patchWbAccount(current.id) { c ->
                    c.copy(
                        lastResult = if (checked) "今日已签到" else "今日未签到",
                        checkedInDate = todayStr, checkedIn = checked,
                        // 结构化积分：查询成功即刷新；余额查不到时保留上次已知值，不当成 0
                        creditAt = System.currentTimeMillis(),
                        creditDate = todayStr,
                        todayCredit = creditNow ?: c.todayCredit?.takeIf { c.creditDate == todayStr },
                        balance = bal?.total ?: c.balance,
                        periodCredits = period ?: c.periodCredits,
                        authState = AuthStatus.ACTIVE, authErrorCode = 0, authErrorMsg = "",
                    )
                }
                val freshLabel = (store.getWbAccounts().firstOrNull { it.id == current.id } ?: current).display().fullLabel
                val suffix = bal?.let { "，剩余 ${it.display} 积分" } ?: ""
                withBalancePrefixSuffix(wbStatusLine(freshLabel, checked, data), suffix)
            }
            statusCode == 10001 -> "WorkBuddy·$label：今日已签到（或企业账号不支持个人签到，code=10001）"
            else -> "WorkBuddy·$label：查询失败 " +
                json.optString("msg").ifBlank { json.optString("message") }.ifBlank { "code=$statusCode" } +
                "（HTTP ${resp.code}）"
        }
    }

    private fun wbStatusLine(label: String, checkedToday: Boolean, data: org.json.JSONObject): String {
        val sb = StringBuilder("WorkBuddy·$label：今日${if (checkedToday) "已签到" else "未签到"}")
        (data.intOrNull("today_credit") ?: data.intOrNull("daily_credit"))?.let { sb.append("，今日 +$it") }
        val activity = data.optString("activity_name").ifBlank { "-" }
        data.intOrNull("streak_days")?.let { sb.append("\n    服务端本期累计 $it 天（活动：$activity）") } ?: sb.append("\n    活动：$activity")
        val extra = mutableListOf<String>()
        data.intOrNull("total_credits")?.let { extra.add("本期累计 $it 积分") }
        if (extra.isNotEmpty()) sb.append("\n    ").append(extra.joinToString(" · "))
        return sb.toString()
    }

    companion object {
        private const val ALREADY_CODE = 10001

        /**
         * 单账号完整签到（智能续期=默认纯被动 401 才刷 → 查状态 → 未签领取）。
         * 供定时 Worker 与 App 单账号手动签到共同调用；手动是否通知由外层决定。
         */
        internal suspend fun signInOne(store: TokenStore, authService: WbAuthService, acc: WbAccount): Pair<WbAccount, Attempt> {
            val current = store.getWbAccounts().firstOrNull { it.id == acc.id } ?: acc
            if (current.isAutoSkipped()) {
                val tip = current.authErrorMsg.ifBlank { "登录会话已失效，请点击「重新授权」。" }
                return current to Attempt(CheckinOutcome.FATAL, "WorkBuddy 需重新授权", tip, authIsolated = true)
            }
            return runSignIn(store, authService, current, store.getWbSendDeviceToken())
        }

        private suspend fun runSignIn(
            store: TokenStore, authService: WbAuthService, start: WbAccount, sendDt: Boolean,
        ): Pair<WbAccount, Attempt> {
            var current = start
            var statusConfirmedNotSigned = false
            val pathStatus = "/v2/billing/meter/checkin-activity-status"
            val pathClaim = "/v2/billing/meter/daily-checkin"

            suspend fun doCall(path: String) = ApiClient.postRaw(
                "${current.domain}$path", "{}", "Bearer ${current.token}",
                WorkBuddyApi.buildBizHeaders(
                    current.domain, Jwt.wbSub(current.token).orEmpty(), current.enterpriseId,
                    if (sendDt) current.deviceToken else "",
                ),
                connectTimeoutSec = 15, readTimeoutSec = 20,
            )

            suspend fun doRenew(): WbRefreshResult? = authService.renew(current.id, current.refresh)

            /** 签到成功后查一次剩余积分，并把「余额/今日到账/查询时间」写回账号（失败不影响主结果）。 */
            suspend fun creditSuffixAndRemember(cur: WbAccount, credit: Int?, period: Int? = null): String {
                val bal = try {
                    WorkBuddyBalance.fetch(cur.domain, cur.token, Jwt.wbSub(cur.token).orEmpty())
                } catch (e: Exception) {
                    null
                }
                val todayStr = cnToday().toString()
                store.patchWbAccount(cur.id) { c ->
                    c.copy(
                        balance = bal?.total ?: c.balance,
                        periodCredits = period ?: c.periodCredits,
                        creditAt = System.currentTimeMillis(),
                        creditDate = todayStr,
                        todayCredit = credit ?: c.todayCredit?.takeIf { c.creditDate == todayStr },
                    )
                }
                return bal?.let { "，剩余 ${it.display} 积分" } ?: ""
            }

            return try {
                var resp = doCall(pathStatus)
                var statusJson = WorkBuddyApi.parseJson(resp.body)
                var renewedOnce = false

                suspend fun persistRevoked(msg: String) {
                    store.patchWbAccount(current.id) { c ->
                        c.copy(
                            authState = AuthStatus.REVOKED,
                            authErrorCode = 12153,
                            authErrorMsg = msg,
                            lastAuthChangeAt = System.currentTimeMillis(),
                        )
                    }
                }

                suspend fun finishClaimAuthFailure(json: org.json.JSONObject, confirmedNotSigned: Boolean): Attempt {
                    val dead = jsonHas12153(json)
                    val msg = if (dead) {
                        WorkBuddyApi.revokedMessageFor(WbRevokeReason.OTHER, 12153, json.optString("msg"))
                    } else "刷新后仍鉴权失败，请点击该账号「重新授权」。"
                    if (dead) persistRevoked(msg)
                    return Attempt(
                        CheckinOutcome.FATAL,
                        if (dead) "WorkBuddy 需重新授权" else "WorkBuddy 签到失败",
                        msg,
                        checkedInToday = if (confirmedNotSigned) false else null,
                        authIsolated = dead,
                    )
                }

                if (WorkBuddyApi.isAuthFailure(resp, statusJson)) {
                    val rr = doRenew()
                    // rr == null 表示别人已刷新写回，重读库拿新 token 重试
                    if (rr != null && rr !is WbRefreshResult.Success) {
                        return authService.attemptForRenewFailure(current, rr)
                    }
                    renewedOnce = true
                    current = store.getWbAccounts().firstOrNull { it.id == current.id } ?: current
                    resp = doCall(pathStatus)
                    statusJson = WorkBuddyApi.parseJson(resp.body)
                }

                val statusBody = statusJson ?: return current to Attempt(
                    CheckinOutcome.RETRYABLE, "WorkBuddy 签到失败", "状态接口响应不是合法 JSON",
                )
                val data = statusBody.optJSONObject("data")
                val statusCode = statusBody.optInt("code")
                if ((statusCode == 0 || statusCode == 200) && data != null) {
                    if (data.optBoolean("today_checked_in")) {
                        val credit = data.intOrNull("today_credit") ?: data.intOrNull("daily_credit") ?: 0
                        val period = data.intOrNull("total_credits")
                        val suffix = creditSuffixAndRemember(current, credit.takeIf { it > 0 }, period)
                        return current to Attempt(
                            CheckinOutcome.OK, "WorkBuddy 今日已签到", creditText(credit) + suffix, checkedInToday = true,
                        )
                    }
                    statusConfirmedNotSigned = true
                } else if (statusCode == ALREADY_CODE) {
                    val suffix = creditSuffixAndRemember(current, null)
                    return current to Attempt(CheckinOutcome.OK, "WorkBuddy 今日已签到", creditText(0) + suffix, checkedInToday = true)
                } else if (WorkBuddyApi.isAuthFailure(resp, statusBody)) {
                    val dead = jsonHas12153(statusBody)
                    val msg = if (dead) {
                        WorkBuddyApi.revokedMessageFor(WbRevokeReason.OTHER, 12153, statusBody.optString("msg"))
                    } else if (renewedOnce) {
                        "刷新后仍鉴权失败，请点击该账号「重新授权」。"
                    } else {
                        "鉴权失败，请检查该账号凭据。"
                    }
                    if (dead) persistRevoked(msg)
                    return current to Attempt(
                        CheckinOutcome.FATAL, "WorkBuddy 需重新授权", msg,
                        checkedInToday = if (statusConfirmedNotSigned) false else null,
                        authIsolated = dead,
                    )
                }

                var claimResp = doCall(pathClaim)
                var claimJson = WorkBuddyApi.parseJson(claimResp.body) ?: return current to Attempt(
                    CheckinOutcome.RETRYABLE, "WorkBuddy 签到失败", "领取接口响应不是合法 JSON",
                    checkedInToday = if (statusConfirmedNotSigned) false else null,
                )
                if (WorkBuddyApi.isAuthFailure(claimResp, claimJson)) {
                    if (renewedOnce) {
                        return current to finishClaimAuthFailure(claimJson, statusConfirmedNotSigned)
                    }
                    val rr = doRenew()
                    // rr == null 表示别人已刷新写回，重读库拿新 token 重试即可，不能当续期失败
                    if (rr != null && rr !is WbRefreshResult.Success) {
                        val pair = authService.attemptForRenewFailure(current, rr)
                        return pair.first to pair.second.copy(
                            checkedInToday = if (statusConfirmedNotSigned) false else null,
                        )
                    }
                    current = store.getWbAccounts().firstOrNull { it.id == current.id } ?: current
                    claimResp = doCall(pathClaim)
                    claimJson = WorkBuddyApi.parseJson(claimResp.body) ?: return current to Attempt(
                        CheckinOutcome.RETRYABLE, "WorkBuddy 签到失败", "领取接口响应不是合法 JSON",
                        checkedInToday = if (statusConfirmedNotSigned) false else null,
                    )
                    if (WorkBuddyApi.isAuthFailure(claimResp, claimJson)) {
                        return current to finishClaimAuthFailure(claimJson, statusConfirmedNotSigned)
                    }
                }

                val claimCode = claimJson.optInt("code")
                when {
                    claimCode == 0 || claimCode == 200 -> {
                        val credit = creditOf(claimJson)
                        val suffix = creditSuffixAndRemember(current, credit.takeIf { it > 0 })
                        current to Attempt(
                            CheckinOutcome.OK, "WorkBuddy 签到成功", creditText(credit) + suffix, checkedInToday = true,
                        )
                    }
                    claimCode == ALREADY_CODE -> {
                        val credit = creditOf(claimJson)
                        val suffix = creditSuffixAndRemember(current, credit.takeIf { it > 0 })
                        current to Attempt(
                            CheckinOutcome.OK, "WorkBuddy 今日已签到", creditText(credit) + suffix, checkedInToday = true,
                        )
                    }
                    else -> {
                        val msg = messageOf(claimJson).ifBlank { "code=$claimCode" }
                        val authFail = WorkBuddyApi.isAuthFailure(claimResp, claimJson)
                        val r12153 = jsonHas12153(claimJson)
                        val finalMsg = if (r12153) WorkBuddyApi.revokedMessageFor(WbRevokeReason.OTHER, 12153, msg) else msg
                        if (r12153) persistRevoked(finalMsg)
                        current to Attempt(
                            if (authFail) CheckinOutcome.FATAL else CheckinOutcome.RETRYABLE,
                            if (r12153) "WorkBuddy 需重新授权" else "WorkBuddy 签到失败",
                            finalMsg,
                            checkedInToday = if (statusConfirmedNotSigned) false else null,
                            authIsolated = r12153,
                        )
                    }
                }
            } catch (e: Exception) {
                current to Attempt(
                    CheckinOutcome.RETRYABLE, "WorkBuddy 签到失败", "网络异常：${e.message}",
                    checkedInToday = if (statusConfirmedNotSigned) false else null,
                )
            }
        }

        /** 把「剩余 N 积分」插到状态行第一行末尾，详细说明行放第二行。 */
        private fun withBalancePrefixSuffix(base: String, suffix: String): String {
            if (suffix.isBlank()) return base
            val nl = base.indexOf('\n')
            return if (nl >= 0) base.substring(0, nl) + suffix + base.substring(nl) else base + suffix
        }

        private fun jsonHas12153(j: org.json.JSONObject): Boolean = j.optInt("code") == 12153

        private fun creditText(credit: Int): String = if (credit > 0) "今日 +$credit 积分" else "今日已签到"

        private fun creditOf(json: org.json.JSONObject): Int {
            val data = json.optJSONObject("data")
            return listOf(
                json.optInt("credit", -1), json.optInt("today_credit", -1),
                data?.optInt("credit", -1) ?: -1, data?.optInt("today_credit", -1) ?: -1,
                data?.optInt("daily_credit", -1) ?: -1,
            ).filter { it > 0 }.maxOrNull() ?: 0
        }

        private fun messageOf(json: org.json.JSONObject): String =
            json.optString("msg").ifBlank { json.optString("message") }
    }
}
