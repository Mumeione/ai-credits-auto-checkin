package com.example.checkin.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AccountIdentityTest {

    private fun jwt(payload: String): String {
        fun enc(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
        return enc("{\"alg\":\"RS256\"}") + "." + enc(payload) + ".sig"
    }

    private fun wbToken(sub: String, phone: String = "13800001111", suffix: String = "1") = jwt(
        """{"sub":"$sub","preferred_username":"$phone","nickname":"昵称$suffix","jti":"$suffix"}"""
    )

    private fun traeToken(uid: String, suffix: String = "1") = jwt(
        """{"data":{"id":"$uid","source":"refresh_token"},"iat":$suffix}"""
    )

    @Test
    fun workBuddy_refreshedToken_matchesBySub() {
        val old = AccountIdentity.wbKeys(wbToken("uid-aaa", suffix = "1"))
        val new = AccountIdentity.wbKeys(wbToken("uid-aaa", suffix = "2"))
        assertTrue(AccountIdentity.matches(old, new))
        assertTrue(new.contains("wb:uid:uid-aaa"))
    }

    @Test
    fun workBuddy_metadataUid_matchesTokenSub() {
        val imported = AccountIdentity.wbKeys(wbToken("uid-aaa", suffix = "1"))
        val tokenWithoutSubButMetadata = AccountIdentity.wbKeys(jwt("""{"jti":"x"}"""), uid = "uid-aaa")
        assertTrue(AccountIdentity.matches(imported, tokenWithoutSubButMetadata))
    }

    @Test
    fun workBuddy_differentAccounts_doNotMatch() {
        val a = AccountIdentity.wbKeys(wbToken("uid-aaa", phone = "13800001111"))
        val b = AccountIdentity.wbKeys(wbToken("uid-bbb", phone = "13800002222"))
        assertFalse(AccountIdentity.matches(a, b))
    }

    @Test
    fun legacyEncryptedWrapper_isDetectedAndDoesNotMatchRealToken() {
        val legacy = "{\"\$wbEncrypted\":1,\"envelope\":\"abc\"}"
        assertTrue(AccountIdentity.isLegacyInvalidToken(legacy))
        assertFalse(AccountIdentity.matches(
            AccountIdentity.wbKeys(legacy),
            AccountIdentity.wbKeys(wbToken("uid-aaa")),
        ))
    }

    @Test
    fun trae_refreshedToken_matchesByDataId() {
        val old = AccountIdentity.traeKeys(traeToken("9000000000000001", suffix = "1"))
        val new = AccountIdentity.traeKeys(traeToken("9000000000000001", suffix = "2"))
        assertTrue(AccountIdentity.matches(old, new))
        assertTrue(new.contains("trae:uid:9000000000000001"))
    }

    @Test
    fun trae_metadataUserId_matchesTokenDataId() {
        val fromToken = AccountIdentity.traeKeys(traeToken("9000000000000001"))
        val fromMetadata = AccountIdentity.traeKeys("not-a-jwt", userId = "9000000000000001")
        assertTrue(AccountIdentity.matches(fromToken, fromMetadata))
    }

    @Test
    fun trae_differentAccounts_doNotMatch() {
        val a = AccountIdentity.traeKeys(traeToken("9000000000000001"))
        val b = AccountIdentity.traeKeys(traeToken("1111111111111111"))
        assertFalse(AccountIdentity.matches(a, b))
    }

    @Test
    fun display_prefersNicknameAndPhoneTail() {
        val d = AccountIdentity.wbDisplay("账号1", "示例昵称A", "1234")
        assertEquals("示例昵称A", d.title)
        assertEquals("尾号1234", d.hint)
        assertEquals("示例昵称A · 尾号1234", d.fullLabel)
    }

    @Test
    fun display_fallsBackToGeneratedNameAndTraeHint() {
        val noNickname = AccountIdentity.wbDisplay("账号2", "", "5678")
        assertEquals("账号2", noNickname.title)
        assertEquals("尾号5678", noNickname.hint)

        val trae = AccountIdentity.traeDisplay("账号3", "示例用户A", "138**88", "9000000000000001")
        assertEquals("示例用户A", trae.title)
        assertEquals("138**88", trae.hint)

        val traeNoPhone = AccountIdentity.traeDisplay("账号4", "", "", "9000000000000001")
        assertEquals("账号4", traeNoPhone.title)
        assertEquals("ID 0001", traeNoPhone.hint)
    }

    @Test
    fun profile_derivesNicknameAndTailFromWorkBuddyJwt() {
        val profile = AccountIdentity.wbProfileFromToken(wbToken("uid-aaa", phone = "13800001111"))
        assertEquals("昵称1", profile.nickname)
        assertEquals("1111", profile.phoneTail)
    }


    @Test
    fun workBuddy_keys_hashPreferredUsernameAndNeverStoreRawPhone() {
        val token = wbToken("uid-aaa", phone = "13800001111", suffix = "1")
        val keys = AccountIdentity.wbKeys(token)
        assertTrue(keys.any { it.startsWith("wb:user:") })
        assertFalse(keys.any { it.contains("13800001111") })
    }

    @Test
    fun workBuddy_samePhoneMatchesEvenIfSubChanges() {
        val a = AccountIdentity.wbKeys(jwt("""{"sub":"uid-a","preferred_username":"13800001111"}"""))
        val b = AccountIdentity.wbKeys(jwt("""{"sub":"uid-b","preferred_username":"13800001111"}"""))
        assertTrue(AccountIdentity.matches(a, b))
    }

    @Test
    fun firstMatch_findsIndexByAnyOverlappingKey() {
        val existing = listOf(
            listOf("wb:uid:uid-a"),
            listOf("wb:uid:uid-b", "wb:user:hash-b"),
        )
        assertEquals(1, AccountIdentity.firstMatch(existing, listOf("trae:none", "wb:user:hash-b")))
        assertEquals(-1, AccountIdentity.firstMatch(existing, listOf("wb:uid:uid-c")))
    }


    @Test
    fun summarizeToday_ignoresOtherDatesAndCountsUnknown() {
        val summary = summarizeToday(
            listOf(
                "2026-12-27" to true,
                "2026-12-27" to false,
                "2026-12-27" to null,
                "2026-12-26" to true,
            ),
            today = "2026-12-27",
        )
        assertEquals(4, summary.total)
        assertEquals(1, summary.signed)
        assertEquals(1, summary.confirmedUnsigned)
        assertEquals(2, summary.unknown)
    }

    @Test
    fun jsonObjectSanity_forUnitTestRuntime() {
        assertEquals("x", JSONObject("{\"a\":\"x\"}").optString("a"))
    }
}
