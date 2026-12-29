package com.example.checkin.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    private fun releaseJson(
        tag: String,
        htmlUrl: String = "https://github.com/Mumeione/ai-credits-auto-checkin/releases/tag/$tag",
        assets: List<Pair<String, String>> = emptyList(),
        draft: Boolean = false,
        prerelease: Boolean = false,
    ): String {
        val obj = JSONObject()
            .put("tag_name", tag)
            .put("html_url", htmlUrl)
            .put("draft", draft)
            .put("prerelease", prerelease)
            .put("published_at", "2026-12-29T04:00:00Z")
        val arr = org.json.JSONArray()
        assets.forEach { (name, url) ->
            arr.put(JSONObject().put("name", name).put("browser_download_url", url))
        }
        obj.put("assets", arr)
        return obj.toString()
    }

    @Test fun isNewer_comparesNumericPartsAndMissingZeros() {
        assertTrue(UpdateChecker.isNewer("v1.7.0", "1.6.0"))
        assertTrue(UpdateChecker.isNewer("1.10.0", "1.9.9"))
        assertTrue(UpdateChecker.isNewer("1.6.1", "1.6"))
        assertTrue(UpdateChecker.isNewer("2.0", "1.99.99"))
        assertFalse(UpdateChecker.isNewer("1.6.0", "1.6.0"))
        assertFalse(UpdateChecker.isNewer("1.5.9", "1.6.0"))
        assertFalse(UpdateChecker.isNewer("abc", "1.6.0"))
        assertFalse(UpdateChecker.isNewer("1.7.0", "not-a-version"))
    }

    @Test fun cleanVersionText_stripsPrefixV() {
        assertEquals("1.7.0", UpdateChecker.cleanVersionText(" v1.7.0 "))
        assertEquals("1.7.0", UpdateChecker.cleanVersionText("1.7.0"))
    }

    @Test fun parseRelease_newerWithApkAssetPrefersReleaseApk() {
        val body = releaseJson(
            tag = "v1.7.0",
            assets = listOf(
                "Auto_Checkin-v1.7.0-debug.apk" to "https://example.com/debug.apk",
                "Auto_Checkin-v1.7.0-release.apk" to "https://example.com/release.apk",
                "notes.txt" to "https://example.com/notes.txt",
            ),
        )
        val result = UpdateChecker.parseRelease(200, body, "1.6.0")
        assertTrue(result is UpdateCheckResult.Available)
        val up = (result as UpdateCheckResult.Available).update
        assertEquals("1.7.0", up.latestVersion)
        assertEquals("1.6.0", up.currentVersion)
        assertEquals("https://example.com/release.apk", up.downloadUrl)
        assertEquals("https://github.com/Mumeione/ai-credits-auto-checkin/releases/tag/v1.7.0", up.releaseUrl)
    }

    @Test fun parseRelease_fallsBackToReleasePageWhenNoApkAsset() {
        val body = releaseJson(tag = "v1.8.0", assets = listOf("notes.txt" to "https://example.com/notes.txt"))
        val up = (UpdateChecker.parseRelease(200, body, "1.6.0") as UpdateCheckResult.Available).update
        assertEquals("https://github.com/Mumeione/ai-credits-auto-checkin/releases/tag/v1.8.0", up.downloadUrl)
    }

    @Test fun parseRelease_sameOrOlderIsUpToDate() {
        assertEquals(UpdateCheckResult.UpToDate, UpdateChecker.parseRelease(200, releaseJson("v1.6.0"), "1.6.0"))
        assertEquals(UpdateCheckResult.UpToDate, UpdateChecker.parseRelease(200, releaseJson("v1.5.2"), "1.6.0"))
    }

    @Test fun parseRelease_handlesHttpAndPayloadErrors() {
        assertTrue(UpdateChecker.parseRelease(403, "{}", "1.6.0") is UpdateCheckResult.Failed)
        assertTrue(UpdateChecker.parseRelease(500, "oops", "1.6.0") is UpdateCheckResult.Failed)
        assertTrue(UpdateChecker.parseRelease(200, "not-json", "1.6.0") is UpdateCheckResult.Failed)
        assertTrue(UpdateChecker.parseRelease(200, releaseJson("nightly"), "1.6.0") is UpdateCheckResult.Failed)
        assertTrue(UpdateChecker.parseRelease(200, releaseJson("v1.7.0", prerelease = true), "1.6.0") is UpdateCheckResult.Failed)
    }
}
