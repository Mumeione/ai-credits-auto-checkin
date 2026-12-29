package com.example.checkin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthImportParserTest {

    @Test
    fun legacyFlatJson_supportsBothPlatformsInOneObject() {
        val text = """{"trae_access":"TA","trae_refresh":"TR","trae_device":"1234567890123456","wb_token":"WA","wb_refresh":"WR","wb_domain":"www.workbuddy.cn"}"""
        val r = AuthImportParser.parse(text)
        assertEquals(1, r.trae.size)
        assertEquals(1, r.wb.size)
        assertTrue(r.errors.isEmpty())
        assertEquals("1234567890123456", r.trae[0].device)
    }

    @Test
    fun batchAccountsFormat_importsAllAndCollectsItemErrors() {
        val text = """
          {"accounts":[
            {"wb_token":"W1","wb_refresh":"R1","wb_uid":"u1"},
            {"trae_access":"T2","trae_refresh":"RT2","trae_device":"123","trae_device_priv":"PRIV","trae_device_pub":"PUB"},
            {"foo":"bar"}
          ]}
        """.trimIndent()
        val r = AuthImportParser.parse(text)
        assertEquals(1, r.wb.size)
        assertEquals(1, r.trae.size)
        assertEquals("PRIV", r.trae[0].devicePriv)
        assertEquals(1, r.errors.size)
    }

    @Test
    fun topLevelArrayAndEncryptedPlaceholderGuard_work() {
        val arr = """[{"wb_token":"W1"},{"wb_token":"{\"${'$'}wbEncrypted\":1}"}]"""
        val r = AuthImportParser.parse(arr)
        assertEquals(1, r.wb.size)
        assertEquals(1, r.errors.size)

        val empty = AuthImportParser.parse("")
        assertTrue(empty.isEmpty)
    }
}
