package com.example.checkin.worker

import com.example.checkin.data.AuthStatus
import com.example.checkin.data.scheduledRunStatus
import com.example.checkin.network.HttpResult
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkBuddyAuthErrorTest {

    @Test
    fun refreshTokenRevoked_mapsToTokenFamilyReason() {
        val r = callRefresh(401, """{"code":12153,"msg":"12153:refresh token failed:idsvc token: invalid_grant: refresh token revoked (http 401)"}""")
        assertTrue(r is WbRefreshResult.SessionRevoked)
        r as WbRefreshResult.SessionRevoked
        assertEquals(WbRevokeReason.REFRESH_TOKEN_REVOKED, r.reason)
        val msg = WorkBuddyApi.revokedMessageFor(r.reason, r.code, r.rawMsg)
        assertTrue(msg.contains("顶用或轮换"))
        assertTrue(msg.contains("重新授权"))
    }

    @Test
    fun realLocalSessionRevokedPayload_isRecognizedSpecifically() {
        // 本机 12-28 真实抓到的返回原文：msg 里是 session revoked 而不是 refresh token revoked
        val body = """{"code":12153,"msg":"12153:refresh token failed:idsvc token: invalid_grant: session revoked (http 401)"}"""
        val r = callRefresh(401, body)
        assertTrue(r is WbRefreshResult.SessionRevoked)
        r as WbRefreshResult.SessionRevoked
        assertEquals(WbRevokeReason.SESSION_REVOKED, r.reason)
        val msg = WorkBuddyApi.revokedMessageFor(r.reason, r.code, r.rawMsg)
        assertTrue(msg.contains("已被注销或吊销"))
        assertTrue(msg.contains("12153"))
        assertTrue(msg.contains("重新授权"))
        assertFalse(msg.trim() == "Token 失效")
    }

    @Test
    fun sessionNotFoundAndExpiredAndStringCode_areDistinguished() {
        val nf = callRefresh(401, """{"code":12153,"msg":"refresh token failed: Offline user session not found"}""")
        assertEquals(WbRevokeReason.SESSION_NOT_FOUND, (nf as WbRefreshResult.SessionRevoked).reason)

        val exp = callRefresh(401, """{"code":"12153","msg":"refresh token expired"}""")
        assertTrue(exp is WbRefreshResult.SessionRevoked)
        assertEquals(WbRevokeReason.SESSION_EXPIRED, (exp as WbRefreshResult.SessionRevoked).reason)

        val other = callRefresh(401, """{"code":12153,"msg":"custom revoke reason"}""")
        assertEquals(WbRevokeReason.OTHER, (other as WbRefreshResult.SessionRevoked).reason)
        assertTrue(WorkBuddyApi.revokedMessageFor(other.reason, other.code, other.rawMsg).contains("custom revoke reason"))
    }

    @Test
    fun http401Html_isRejectedNotConfirmedRevoked() {
        val r = callRefresh(401, "<html><title>401 Authorization Required</title></html>")
        assertTrue(r is WbRefreshResult.Rejected)
    }

    @Test
    fun wwwAuthenticateRevokedHeader_isRecognized() {
        val r = callRefresh(
            401,
            """{"error":"invalid_token"}""",
            headers = mapOf("www-authenticate" to """Bearer realm="copilot", error="invalid_token", error_description="Session has been revoked, please login again""""),
        )
        assertTrue(r is WbRefreshResult.SessionRevoked)
        assertEquals(WbRevokeReason.SESSION_REVOKED, (r as WbRefreshResult.SessionRevoked).reason)
    }

    @Test
    fun server5xxAndTimeout_areTransientAndTimeoutNeverResendsOldRt() {
        val r503 = callRefresh(503, "bad gateway")
        assertTrue(r503 is WbRefreshResult.Transient)

        var calls = 0
        val rTimeout = WorkBuddyApi.refreshToken("RT_OLD", http = { _, _, _, _, _, _ ->
            calls++
            throw SocketTimeoutException("read timeout")
        }, sleeper = {})
        assertTrue(rTimeout is WbRefreshResult.Transient)
        assertEquals("读超时绝不能拿同一枚旧 RT 立即重发", 1, calls)
    }

    @Test
    fun preConnectFailure_retriesOnceOnly() {
        var calls = 0
        val r = WorkBuddyApi.refreshToken("RT_OLD", http = { _, _, _, _, _, _ ->
            calls++
            throw ConnectException("connection refused")
        }, sleeper = {})
        assertTrue(r is WbRefreshResult.Transient)
        assertEquals(2, calls)

        var calls2 = 0
        val ok = WorkBuddyApi.refreshToken("RT_OLD", http = { _, _, _, _, _, _ ->
            calls2++
            if (calls2 == 1) throw UnknownHostException("dns") else HttpResult(200, """{"code":0,"data":{"accessToken":"AT2"}}""")
        }, sleeper = {})
        assertTrue(ok is WbRefreshResult.Success)
        assertEquals(2, calls2)
        // refreshToken 未返回时沿用旧 RT，绝不让 RT 链断成空串
        assertEquals("RT_OLD", (ok as WbRefreshResult.Success).refresh)
    }

    @Test
    fun missingRefreshToken_returnsDedicatedState() {
        val r = WorkBuddyApi.refreshToken("")
        assertTrue(r is WbRefreshResult.MissingRefreshToken)
        assertTrue(WorkBuddyApi.renewFailureText(r).contains("重新授权"))
    }

    @Test
    fun isAuthFailure_regressionsStillHold() {
        assertTrue(WorkBuddyApi.isAuthFailure(HttpResult(200, """{"code":401,"msg":"token expired"}"""), WorkBuddyApi.parseJson("""{"code":401}""")))
        assertFalse(WorkBuddyApi.isAuthFailure(HttpResult(200, """{"code":0,"msg":"今日已签到活动登录奖励"}"""), WorkBuddyApi.parseJson("""{"code":0,"msg":"今日已签到活动登录奖励"}""")))
        assertTrue(WorkBuddyApi.isAuthFailure(HttpResult(401, """{"code":12153}"""), WorkBuddyApi.parseJson("""{"code":12153}""")))
    }

    @Test
    fun isolationRuleOnlySkipsConfirmedDeadChains_andDoesNotFailScheduledRun() {
        assertTrue(AuthStatus.isAutoSkipped(AuthStatus.REVOKED))
        assertTrue(AuthStatus.isAutoSkipped(AuthStatus.EXPIRED))
        assertFalse("非 12153 的 NEEDS_REAUTH 不永久屏蔽自动签到", AuthStatus.isAutoSkipped(AuthStatus.NEEDS_REAUTH))
        assertTrue(AuthStatus.needsAttention(AuthStatus.NEEDS_REAUTH))

        val attempts = listOf(
            Attempt(CheckinOutcome.OK, "ok", "已签到"),
            Attempt(CheckinOutcome.FATAL, "need", "会话已吊销", authIsolated = true),
        )
        val active = attempts.filterNot { it.authIsolated }
        val status = scheduledRunStatus(
            allOk = active.all { it.outcome == CheckinOutcome.OK },
            retryable = active.any { it.outcome == CheckinOutcome.RETRYABLE },
            finalAttempt = true,
        )
        assertEquals("只有死链坏掉时不能触发平台 FAILED / 首日补签", com.example.checkin.data.RunStatus.SUCCESS, status)

        // 若健康号因限流未签成，FAILED 仍然成立，OpenCatchup 照常兜底
        val mixed = attempts + Attempt(CheckinOutcome.RETRYABLE, "busy", "9074")
        val active2 = mixed.filterNot { it.authIsolated }
        val st2 = scheduledRunStatus(
            allOk = active2.all { it.outcome == CheckinOutcome.OK },
            retryable = active2.any { it.outcome == CheckinOutcome.RETRYABLE },
            finalAttempt = true,
        )
        assertEquals(com.example.checkin.data.RunStatus.FAILED, st2)
    }

    private fun callRefresh(code: Int, body: String, headers: Map<String, String> = emptyMap()): WbRefreshResult =
        WorkBuddyApi.refreshToken("RT_TEST", http = { _, _, _, _, _, _ -> HttpResult(code, body, headers) }, sleeper = {})
}
