package com.example.checkin.worker

import com.example.checkin.network.HttpResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkBuddyBalanceTest {

    @Test
    fun fetch_usesCorrectPathAndVersionedUa() {
        var seenUrl = ""
        var seenBody = ""
        var seenHeaders = emptyMap<String, String>()
        val bal = WorkBuddyBalance.fetch(
            domain = "https://www.workbuddy.cn",
            accessToken = "AT_TEST",
            uid = "uid-123",
            postFn = { url, body, auth, headers, _, _ ->
                seenUrl = url
                seenBody = body
                assertEquals("", auth) // Authorization 由 headers 提供，不重复加
                seenHeaders = headers
                HttpResult(200, """{"code":0,"data":{"TotalCredits":"3051.96"}}""")
            },
        )
        assertEquals("https://www.workbuddy.cn/billing/meter/get-user-resource-summary", seenUrl)
        assertTrue(!seenUrl.contains("/v2/"))
        assertEquals("{}", seenBody)
        assertEquals("WorkBuddy/5.13.2", seenHeaders["User-Agent"])
        assertEquals("www.workbuddy.cn", seenHeaders["X-Domain"])
        assertEquals("uid-123", seenHeaders["X-User-Id"])
        assertEquals("Bearer AT_TEST", seenHeaders["Authorization"])
        assertEquals("3051.96", bal?.display)
    }

    @Test
    fun floatNoiseDecimals_areRoundedCleanlyWithoutInventingDigits() {
        // 本机实测 TotalCredits 真实返回值带浮点尾巴
        assertEquals("680.06", WorkBuddyBalance.parse(200, """{"code":0,"data":{"TotalCredits":"680.06000007"}}""")?.display)
        assertEquals("2971.61", WorkBuddyBalance.parse(200, """{"code":0,"data":{"TotalCredits":"2971.61000036"}}""")?.display)
        assertEquals("3000", WorkBuddyBalance.parse(200, """{"code":0,"data":{"TotalCredits":"3000"}}""")?.display)
        assertEquals("100", WorkBuddyBalance.parse(200, """{"code":0,"data":{"TotalCredits":100.0}}""")?.display)
    }

    @Test
    fun missingOrError_neverReturnsFakeZero() {
        assertNull(WorkBuddyBalance.parse(200, """{"code":0,"data":{}}"""))
        assertNull(WorkBuddyBalance.parse(200, """{"code":10085,"msg":"请求不合法"}"""))
        assertNull(WorkBuddyBalance.parse(403, "<html>403</html>"))
        assertNull(WorkBuddyBalance.parse(200, "<html>not json</html>"))
        assertNull(
            WorkBuddyBalance.fetch("https://www.workbuddy.cn", "AT", "u", postFn = { _, _, _, _, _, _ ->
                throw java.net.SocketTimeoutException("timeout")
            })
        )
    }
}
