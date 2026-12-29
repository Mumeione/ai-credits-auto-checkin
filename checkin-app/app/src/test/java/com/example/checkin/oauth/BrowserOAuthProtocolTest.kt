package com.example.checkin.oauth

import com.example.checkin.network.HttpResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserOAuthProtocolTest {

    @Test
    fun wbStartSession_postsOfficialShapeAndDecoratesUrl() {
        var seenUrl = ""
        var seenHeaders = emptyMap<String, String>()
        val client = WbOAuthClient(
            postFn = { u, body, h ->
                seenUrl = u
                seenHeaders = h
                assertEquals("{}", body)
                HttpResult(200, """{"code":0,"data":{"state":"ST_9","authUrl":"https://www.workbuddy.cn/login?platform=workbuddy&state=ST_9"}}""")
            },
            getFn = { _, _ -> HttpResult(500, "") },
        )
        val session = client.startSession()
        assertEquals("https://copilot.tencent.com/v2/plugin/auth/state?platform=workbuddy", seenUrl)
        assertEquals("true", seenHeaders["X-No-Authorization"])
        assertEquals("true", seenHeaders["X-No-User-Id"])
        assertEquals("unknown", seenHeaders["X-Custom-Channel-Id"])
        assertEquals("www.workbuddy.cn", seenHeaders["X-Domain"])
        assertFalse("RPC 登录接口不能带浏览器 Origin", seenHeaders.containsKey("Origin"))

        assertTrue(session.authUrl.contains("platform=workbuddy"))
        assertTrue(session.authUrl.contains("state=ST_9"))
        assertTrue(session.authUrl.contains("version=5.13.2"))
        assertTrue(session.authUrl.contains("force_login=1"))
        assertTrue(session.authUrl.contains("loginSessionId="))
    }

    @Test
    fun wbPollOnce_handlesPendingFatalAndReady() {
        val session = WbAuthSession("ST", "https://example/login")
        val items = ArrayDeque(
            listOf(
                HttpResult(200, """{"code":11217,"msg":"login ing"}"""),
                HttpResult(200, """{"code":12005,"msg":"no seat"}"""),
                HttpResult(200, """{"code":0,"data":{"accessToken":"AT_A","refreshToken":"RT_B","domain":"www.workbuddy.cn"}}"""),
            )
        )
        val client2 = WbOAuthClient(
            postFn = { _, _, _ -> HttpResult(500, "") },
            getFn = { _, _ -> items.removeFirst() },
        )
        assertTrue(client2.pollOnce(session) is WbPollOutcome.Pending)
        val fatal = client2.pollOnce(session)
        assertTrue(fatal is WbPollOutcome.Fatal && fatal.code == 12005)
        val ready = client2.pollOnce(session)
        assertTrue(ready is WbPollOutcome.Ready)
        ready as WbPollOutcome.Ready
        assertEquals("https://www.workbuddy.cn", ready.domain)
        assertEquals("RT_B", ready.refresh)
        assertEquals("AT_A", ready.access)
    }

    @Test
    fun wbFetchAccount_pendingVsOk() {
        val seq = ArrayDeque(
            listOf(
                HttpResult(200, """{"code":12151,"msg":"pending"}"""),
                HttpResult(200, """{"code":0,"data":{"uid":"U-1","nickname":"小红","enterpriseId":""}}"""),
            )
        )
        val c = WbOAuthClient(
            postFn = { _, _, _ -> HttpResult(500, "") },
            getFn = { _, h ->
                assertEquals("Bearer AT", h["Authorization"])
                assertFalse("login/account 已带 Bearer，不应发 X-No-Authorization", h.containsKey("X-No-Authorization"))
                assertEquals("true", h["X-No-User-Id"])
                seq.removeFirst()
            },
        )
        assertTrue(c.fetchAccountOnce("AT", "S") is WbAccountFetch.Pending)
        val ok = c.fetchAccountOnce("AT", "S")
        assertTrue(ok is WbAccountFetch.Ok)
        assertEquals("U-1", (ok as WbAccountFetch.Ok).info.uid)
    }

    @Test
    fun traePkceAndAuthorizeUrl_areConsistent() {
        val identity = TraeWebOAuth.newIdentity()
        assertEquals(16, identity.deviceId.length)
        assertTrue(identity.deviceId.all { it.isDigit() })
        val (verifier, challenge) = TraeWebOAuth.pkcePair()
        assertTrue(verifier.length >= 43)
        val url = TraeWebOAuth.buildAuthorizeUrl(identity, challenge, port = 17388)
        assertTrue(url.startsWith("https://www.trae.cn/authorization?"))
        assertTrue(url.contains("client_id=ono9krqynydwx5"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("device_id=${identity.deviceId}"))
        assertTrue(url.contains("code_challenge=$challenge"))
    }

    @Test
    fun traeCallback_preservesPlusAndSupportsBothFlowsAndIgnoresProbes() {
        // authCodeInfo 里带 '+'，双重编码后仍必须保留 '+'
        val json = """{"AuthCode":"AC_+_99=="}"""
        val e1 = java.net.URLEncoder.encode(json, "UTF-8").replace("+", "%20")
        val e2 = java.net.URLEncoder.encode(e1, "UTF-8")
        val url = "http://127.0.0.1:17388/authorize?authCodeInfo=$e2&host=ignored"
        val parsed = TraeWebOAuth.parseCallback(url)
        assertTrue(parsed != null && parsed.authCode == "AC_+_99==")

        // 直传 refreshToken 形态
        val direct = TraeWebOAuth.parseCallback("http://127.0.0.1:17388/authorize?refreshToken=RT_DIRECT_1&userInfo=%7B%22UserID%22%3A%227711%22%7D")
        assertTrue(direct != null && direct.refreshToken == "RT_DIRECT_1" && direct.uid == "7711")

        // 在线探测不带凭据参数 → 返回 null（不误判成功）
        assertNull(TraeWebOAuth.parseCallback("http://127.0.0.1:17388/authorize"))
        assertTrue(TraeWebOAuth.isLoopbackCallbackUrl("http://127.0.0.1:17388/authorize?x=1"))
        assertFalse(TraeWebOAuth.isLoopbackCallbackUrl("https://www.trae.cn/login"))
    }

    @Test
    fun nonHttpSchemes_areDistinguishedForWebViewInterception() {
        assertTrue(TraeWebOAuth.isHttpOrHttps("https://www.trae.cn/login"))
        assertTrue(TraeWebOAuth.isHttpOrHttps("http://127.0.0.1:17388/authorize?x=1"))
        assertFalse(TraeWebOAuth.isHttpOrHttps("trae://login/callback"))
        assertFalse(TraeWebOAuth.isHttpOrHttps("intent://scan/#Intent;scheme=trae;end"))
    }
}
