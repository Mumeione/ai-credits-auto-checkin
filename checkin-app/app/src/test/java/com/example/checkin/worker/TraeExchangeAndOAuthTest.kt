package com.example.checkin.worker

import com.example.checkin.oauth.TraeDeviceProof
import java.security.Signature
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TraeExchangeAndOAuthTest {

    @Test
    fun stringErrorMetadata_isParsedWithoutCrashOrFalseSuccess() {
        val r20101 = TraeExchangeParser.parse(
            401,
            """{"ResponseMetadata":{"Error":{"Code":"20101","Message":"Token 无效：refresh token is invalid.","StandardCode":"040012"}}}""",
        )
        assertTrue(r20101 is TraeExchangeResult.Revoked)
        assertEquals(20101, (r20101 as TraeExchangeResult.Revoked).code)

        val r20405 = TraeExchangeParser.parse(
            400,
            """{"ResponseMetadata":{"Error":{"Code":"20405","Message":"Device proof required"}}}""",
        )
        assertTrue(r20405 is TraeExchangeResult.NeedDeviceProof)

        val r10101 = TraeExchangeParser.parse(
            400,
            """{"ResponseMetadata":{"Error":{"Code":"10101","Message":"无效参数"}}}""",
        )
        assertTrue(r10101 is TraeExchangeResult.Rejected)
    }

    @Test
    fun successAndMissingRefresh_cases() {
        val ok = TraeExchangeParser.parse(200, """{"Result":{"Token":"TRAEE_AT","RefreshToken":"TRAEE_RT"}}""")
        assertEquals(TraeExchangeResult.Success("TRAEE_AT", "TRAEE_RT"), ok)

        val noRt = TraeExchangeParser.parse(200, """{"Result":{"Token":"ONLY_AT"}}""")
        assertTrue("缺 RefreshToken 必须拒绝，不能断掉续期链", noRt is TraeExchangeResult.Rejected)

        val html = TraeExchangeParser.parse(503, "<html>bad</html>")
        assertTrue(html is TraeExchangeResult.Transient)
    }

    @Test
    fun deviceProofBody_signsExactPathMessage_andSendsEmptyCloudideHeader() = runBlocking {
        val (priv, pub) = TraeDeviceProof.generateKeyPairPem()
        assertNotNull(TraeDeviceProof.parsePrivateKey(priv))
        assertNotNull(TraeDeviceProof.parsePublicKey(pub))

        val body = TraeExchangeParser.buildRefreshBodyWithProof(
            refreshToken = "RT_SIGN",
            clientId = "ono9krqynydwx5",
            appVersion = "3.4.45",
            identity = TraeDeviceInfoInput("2179703765488332", "a".repeat(32), pub, priv),
            timestampSec = 1767000000L,
            nonce = "0123456789abcdef0123456789abcdef",
        )
        val proof = body.getJSONObject("DeviceProof")
        val msg = TraeDeviceProof.buildRefreshMessage(
            "POST", TraeExchangeParser.EXCHANGE_PATH, "ono9krqynydwx5", "RT_SIGN", 1767000000L,
            "0123456789abcdef0123456789abcdef",
        )
        val verifier = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(TraeDeviceProof.parsePublicKey(pub))
            update(msg.toByteArray(Charsets.UTF_8))
        }
        assertTrue("生成的 DeviceProof 必须能被对应公钥验签通过", verifier.verify(Base64.getDecoder().decode(proof.getString("Signature"))))

        val headers = TraeExchangeParser.exchangeHeaders("2179703765488332", "3.4.45", true)
        assertTrue("必须显式携带 x-cloudide-token 头", headers.containsKey("x-cloudide-token"))
        assertEquals("", headers["x-cloudide-token"])
    }

    @Test
    fun traeApiExchangeTokenDetailed_mapsResultsCorrectly() = runBlocking {
        val r = TraeApi.exchangeTokenDetailed(
            refreshToken = "FAKE_RT",
            deviceId = "",
            postFn = { url, _, _ ->
                assertTrue(url.contains("/cloudide/api/v3/trae/oauth/ExchangeToken"))
                com.example.checkin.network.HttpResult(
                    401,
                    """{"ResponseMetadata":{"Error":{"Code":"20101","Message":"refresh token is invalid"}}}""",
                )
            },
        )
        assertTrue(r is TraeExchangeResult.Revoked)
        val msg = TraeAuthService.renewText(r)
        assertTrue(msg.contains("20101"))
        assertTrue(msg.contains("重新授权"))
    }
}
