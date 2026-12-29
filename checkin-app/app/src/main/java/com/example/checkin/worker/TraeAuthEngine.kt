package com.example.checkin.worker

import com.example.checkin.data.AccountIdentity
import com.example.checkin.data.AuthStatus
import com.example.checkin.data.TokenStore
import com.example.checkin.data.TraeAccount

/**
 * Trae 续期与签到共享引擎（单飞 + 二次读库防旧 RT 重放 + 结构化错误文案）。
 * 所有 Trae 刷新统一走这里，避免手动签到、定时签到、查询积分各自刷同一枚 RT。
 */
class TraeAuthService(private val store: TokenStore) {

    suspend fun renew(accountId: String, triggerRt: String): TraeExchangeResult? {
        // 没有 RT 表示「未执行刷新」（不是 20101 吊销）：调用方重读库重试后按缺 RT 提示重授，
        // 绝不能把老凭据永久标成 REVOKED 而被自动签到隔离。
        if (triggerRt.isBlank()) return null
        val coord = coordinatedRenew(
            lock = AccountAuthGate.traeLock(accountId),
            triggerRt = triggerRt,
            currentRt = { store.getTraeAccounts().firstOrNull { it.id == accountId }?.refresh },
        ) { rt ->
            val latest = store.getTraeAccounts().firstOrNull { it.id == accountId }
            val result = TraeApi.exchangeTokenDetailed(
                refreshToken = rt,
                deviceId = latest?.device.orEmpty(),
                machineId = latest?.machineId.orEmpty(),
                devicePub = latest?.devicePub.orEmpty(),
                devicePriv = latest?.devicePriv.orEmpty(),
                clientId = latest?.clientId.orEmpty().ifBlank { "ono9krqynydwx5" },
                appVersion = latest?.appVersion.orEmpty(),
                platformCode = latest?.platformCode.orEmpty().ifBlank { "IDE_PC" },
            )
            when (result) {
                is TraeExchangeResult.Success -> {
                    store.patchTraeAccount(accountId) { cur ->
                        cur.copy(
                            access = result.access,
                            refresh = result.refresh.ifBlank { cur.refresh },
                            authState = AuthStatus.ACTIVE,
                            authErrorCode = 0,
                            authErrorMsg = "",
                        )
                    }
                }
                is TraeExchangeResult.Revoked -> {
                    store.patchTraeAccount(accountId) { cur ->
                        cur.copy(
                            authState = AuthStatus.REVOKED,
                            authErrorCode = result.code,
                            authErrorMsg = renewText(result),
                            lastAuthChangeAt = System.currentTimeMillis(),
                        )
                    }
                }
                is TraeExchangeResult.NeedDeviceProof -> {
                    store.patchTraeAccount(accountId) { cur ->
                        cur.copy(
                            authState = AuthStatus.NEEDS_REAUTH,
                            authErrorCode = 20405,
                            authErrorMsg = renewText(result),
                            lastAuthChangeAt = System.currentTimeMillis(),
                        )
                    }
                }
                is TraeExchangeResult.Rejected -> {
                    store.patchTraeAccount(accountId) { cur ->
                        cur.copy(
                            authState = AuthStatus.NEEDS_REAUTH,
                            authErrorCode = result.code,
                            authErrorMsg = renewText(result),
                            lastAuthChangeAt = System.currentTimeMillis(),
                        )
                    }
                }
                is TraeExchangeResult.Transient -> Unit
            }
            result
        }
        return coord.result
    }

    internal suspend fun attemptForRenewFailure(acc: TraeAccount, result: TraeExchangeResult): Pair<TraeAccount, Attempt> {
        val latest = store.getTraeAccounts().firstOrNull { it.id == acc.id } ?: acc
        val text = renewText(result)
        val outcome = if (result is TraeExchangeResult.Transient) CheckinOutcome.RETRYABLE else CheckinOutcome.FATAL
        val title = if (result is TraeExchangeResult.Revoked) "Trae 需重新授权" else "Trae 签到失败"
        return latest to Attempt(
            // 续期失败只说明本次签到没做成，不代表已确认「今日未签到」（绝不能覆盖旧确认状态）
            outcome = outcome, title = title, message = text, checkedInToday = null,
            authIsolated = result is TraeExchangeResult.Revoked,
        )
    }

    /** 只读查询状态与余额（绝不 claim），返回格式化行文本。 */
    suspend fun queryStatusLine(acc: TraeAccount): String {
        var current = store.getTraeAccounts().firstOrNull { it.id == acc.id } ?: acc
        if (current.access.isBlank() || AccountIdentity.isLegacyInvalidToken(current.access)) return ""
        if (current.isAutoSkipped()) {
            return "Trae·${current.display().fullLabel}：" + current.authErrorMsg.ifBlank { "登录已失效，请点击「重新授权」" }
        }
        var api = TraeApi(current.access, current.device, current.appVersion)
        var status = api.status()
        if (status is TraeStatus.AuthFailed) {
            when (val rr = renew(current.id, current.refresh)) {
                is TraeExchangeResult.Success -> Unit
                null -> Unit // 别人已刷新写回
                is TraeExchangeResult.Transient -> {
                    val latest = store.getTraeAccounts().firstOrNull { it.id == acc.id } ?: current
                    return "Trae·${latest.display().fullLabel}：查询失败 " + renewText(rr)
                }
                else -> {
                    val latest = store.getTraeAccounts().firstOrNull { it.id == acc.id } ?: current
                    return "Trae·${latest.display().fullLabel}：" + renewText(rr)
                }
            }
            current = store.getTraeAccounts().firstOrNull { it.id == current.id } ?: current
            api = TraeApi(current.access, current.device, current.appVersion)
            status = api.status()
        }

        val label = current.display().fullLabel
        val todayStr = cnToday().toString()
        return when (status) {
            is TraeStatus.AuthFailed -> "Trae·$label：Token 鉴权失败（code=${status.code}），请点击「重新授权」"
            is TraeStatus.Failed -> "Trae·$label：查询失败 " + status.message.ifBlank { "code=${status.code}" }
            is TraeStatus.Ok -> {
                val json = status.json
                val checkedIn = json.optBoolean("checked_in")
                val usage = api.entUsage()
                val credits = json.optInt("credits", 0) + json.optInt("extra_credits", 0)
                store.patchTraeAccount(current.id) { c ->
                    c.copy(
                        lastResult = if (checkedIn) "今日已签到" else "今日未签到",
                        checkedInDate = todayStr, checkedIn = checkedIn,
                        // 结构化积分/额度：查询成功即刷新；额度查不到时保留上次已知值
                        creditAt = System.currentTimeMillis(),
                        creditDate = todayStr,
                        todayCredit = if (checkedIn) credits else 0,
                        quotaUsed = usage?.first ?: c.quotaUsed,
                        quotaTotal = usage?.second ?: c.quotaTotal,
                        authState = AuthStatus.ACTIVE, authErrorCode = 0, authErrorMsg = "",
                    )
                }
                val freshLabel = (store.getTraeAccounts().firstOrNull { it.id == current.id } ?: current).display().fullLabel
                val sb = StringBuilder("Trae·$freshLabel：今日${if (checkedIn) "已签到" else "未签到"}")
                if (checkedIn) sb.append("，今日 +$credits")
                usage?.let { sb.append("\n    额度已用 ${trimNum(it.first)} / ${trimNum(it.second)}") }
                sb.toString()
            }
        }
    }

    companion object {
        fun renewText(result: TraeExchangeResult?): String = when (result) {
            is TraeExchangeResult.Revoked ->
                "Trae refresh token 已失效或已被轮换（code=${result.code}）：${result.msg.take(90)}。请点击该账号「重新授权」。"
            is TraeExchangeResult.NeedDeviceProof ->
                "缺少设备密钥证明（${result.msg}）：请点击该账号「重新授权」以获取带设备证明的独立凭据。"
            is TraeExchangeResult.Rejected ->
                if (result.code == 10101 || result.code == 20403) {
                    "Trae 凭据与客户端/设备不匹配（code=${result.code}）：${result.msg.take(80)}。请点击该账号「重新授权」。"
                } else {
                    "Trae 续期被拒（code=${result.code}）：${result.msg.take(100)}"
                }
            is TraeExchangeResult.Transient -> result.msg.ifBlank { "网络波动，稍后重试" }
            else -> "自动刷新未完成"
        }

        private fun trimNum(v: Double): String =
            if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

        internal suspend fun signInOne(
            store: TokenStore,
            authService: TraeAuthService,
            acc: TraeAccount,
            manual: Boolean,
            attempt: Int,
        ): Pair<TraeAccount, Attempt> {
            var current = store.getTraeAccounts().firstOrNull { it.id == acc.id } ?: acc
            if (current.isAutoSkipped()) {
                val tip = current.authErrorMsg.ifBlank { "Trae 登录已失效，请点击「重新授权」。" }
                return current to Attempt(CheckinOutcome.FATAL, "Trae 需重新授权", tip, authIsolated = true)
            }
            var api = TraeApi(current.access, current.device, current.appVersion)
            var status = api.status()
            var renewedOnce = false

            if (status is TraeStatus.AuthFailed) {
                renewedOnce = true
                val rr = authService.renew(current.id, current.refresh)
                if (rr is TraeExchangeResult.Success || rr == null) {
                    current = store.getTraeAccounts().firstOrNull { it.id == current.id } ?: current
                    api = TraeApi(current.access, current.device, current.appVersion)
                    status = api.status()
                } else {
                    return authService.attemptForRenewFailure(current, rr)
                }
                if (status is TraeStatus.AuthFailed) {
                    return current to Attempt(
                        CheckinOutcome.FATAL, "Trae 签到失败",
                        if (current.refresh.isBlank()) "未导入 refreshToken，无法自动刷新，请点击「重新授权」"
                        else "刷新后仍鉴权失败（code=${status.code}），请点击「重新授权」",
                    )
                }
            }

            if (status is TraeStatus.Failed) {
                val base = status.message.ifBlank { "code=${status.code}" }
                return current to Attempt(
                    if (status.retryable) CheckinOutcome.RETRYABLE else CheckinOutcome.FATAL,
                    "Trae 签到失败",
                    if (status.retryable) retryableText(base, attempt, manual) else fatalText(base, status.code),
                )
            }

            val json = (status as TraeStatus.Ok).json
            val usage = api.entUsage()
            val usageText = usage?.let { "，已用 ${trimNum(it.first)} / ${trimNum(it.second)}" } ?: ""
            val todayStr = cnToday().toString()

            /** 把额度与今日到账写回账号（只改结构化字段，不影响调用方随后的 withAttempt 写 lastResult）。 */
            suspend fun rememberStats(credit: Int?) {
                store.patchTraeAccount(current.id) { c ->
                    c.copy(
                        quotaUsed = usage?.first ?: c.quotaUsed,
                        quotaTotal = usage?.second ?: c.quotaTotal,
                        creditAt = System.currentTimeMillis(),
                        creditDate = todayStr,
                        todayCredit = credit ?: c.todayCredit?.takeIf { c.creditDate == todayStr },
                    )
                }
            }

            if (json.optBoolean("checked_in")) {
                val credits = json.optInt("credits", 0) + json.optInt("extra_credits", 0)
                rememberStats(credits)
                return current to Attempt(
                    CheckinOutcome.OK, "Trae 今日已签到", "今日 +$credits 积分$usageText", checkedInToday = true,
                )
            }

            if (!json.optBoolean("enable", true)) {
                return current to Attempt(
                    CheckinOutcome.OK, "Trae 签到", "该账号未开放签到（enable=false），今日跳过", checkedInToday = false,
                )
            }

            val claim = api.claim()
            return when (claim) {
                is TraeClaim.Done -> {
                    rememberStats(claim.credits)
                    current to Attempt(
                        CheckinOutcome.OK, "Trae 签到成功",
                        (claim.credits?.let { "+$it 积分" } ?: claim.message) + usageText, checkedInToday = true,
                    )
                }
                is TraeClaim.Already -> {
                    rememberStats(null)
                    current to Attempt(
                        CheckinOutcome.OK, "Trae 今日已签到", claim.message, checkedInToday = true,
                    )
                }
                is TraeClaim.Busy -> current to Attempt(
                    CheckinOutcome.RETRYABLE, "Trae 签到失败",
                    retryableText(claim.message, attempt, manual), checkedInToday = false,
                )
                is TraeClaim.AuthFailed -> {
                    // 若 status 阶段没刷过而 claim 报了鉴权失败，补刷一次再试 claim（仍只重试一次）
                    if (!renewedOnce && !current.isAutoSkipped()) {
                        val rr = authService.renew(current.id, current.refresh)
                        if (rr is TraeExchangeResult.Success || rr == null) {
                            current = store.getTraeAccounts().firstOrNull { it.id == current.id } ?: current
                            val retryClaim = TraeApi(current.access, current.device, current.appVersion).claim()
                            return current to when (retryClaim) {
                                is TraeClaim.Done -> {
                                    rememberStats(retryClaim.credits)
                                    Attempt(
                                        CheckinOutcome.OK, "Trae 签到成功",
                                        retryClaim.credits?.let { "+$it 积分" } ?: retryClaim.message, checkedInToday = true,
                                    )
                                }
                                is TraeClaim.Already -> {
                                    rememberStats(null)
                                    Attempt(
                                        CheckinOutcome.OK, "Trae 今日已签到", retryClaim.message, checkedInToday = true,
                                    )
                                }
                                is TraeClaim.Busy -> Attempt(
                                    CheckinOutcome.RETRYABLE, "Trae 签到失败",
                                    retryableText(retryClaim.message, attempt, manual), checkedInToday = false,
                                )
                                is TraeClaim.Failed -> Attempt(
                                    if (retryClaim.retryable) CheckinOutcome.RETRYABLE else CheckinOutcome.FATAL,
                                    "Trae 签到失败",
                                    if (retryClaim.retryable) retryableText(retryClaim.message, attempt, manual)
                                    else fatalText(retryClaim.message, retryClaim.code),
                                    checkedInToday = false,
                                )
                                is TraeClaim.AuthFailed -> Attempt(
                                    CheckinOutcome.FATAL, "Trae 需重新授权",
                                    "Token 鉴权失效（code=${retryClaim.code}），请点击「重新授权」。", checkedInToday = false,
                                )
                            }
                        } else {
                            return authService.attemptForRenewFailure(current, rr)
                        }
                    }
                    current to Attempt(
                        CheckinOutcome.FATAL, "Trae 需重新授权",
                        "Token 鉴权失效（code=${claim.code}），请点击「重新授权」。", checkedInToday = false,
                    )
                }
                is TraeClaim.Failed -> current to Attempt(
                    if (claim.retryable) CheckinOutcome.RETRYABLE else CheckinOutcome.FATAL,
                    "Trae 签到失败",
                    if (claim.retryable) retryableText(claim.message, attempt, manual) else fatalText(claim.message, claim.code),
                    checkedInToday = false,
                )
            }
        }

        private fun retryableText(base: String, attempt: Int, manual: Boolean): String = when {
            manual -> "$base（当前被服务端限流，可稍后在 App 内重试，或到 Trae 客户端手动签到）"
            attempt >= DailySchedule.MAX_RUN_ATTEMPTS ->
                "$base（已自动尝试 ${DailySchedule.MAX_RUN_ATTEMPTS} 次仍未成功，请手动到 Trae 客户端签到）"
            else -> "$base（第 $attempt/${DailySchedule.MAX_RUN_ATTEMPTS} 次尝试，${DailySchedule.RETRY_DELAY_MINUTES} 分钟后自动重试）"
        }

        private fun fatalText(message: String, code: Int): String = when (code) {
            9004 -> "请求被拒（${message.ifBlank { "code=$code" }}），通常是设备号缺失——请重新授权或重新导入该账号凭据"
            9095 -> "本设备今日的签到名额已被用掉（一设备一天一次），该账号今天签不了——请明日再试，或为该账号单独授权专属设备号"
            else -> message.ifBlank { "code=$code" }
        }
    }
}
