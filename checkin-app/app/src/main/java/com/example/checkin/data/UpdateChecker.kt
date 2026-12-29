package com.example.checkin.data

import com.example.checkin.network.ApiClient
import org.json.JSONObject

/** GitHub Release 解析出的可用更新信息。 */
data class AppUpdate(
    /** 去掉前缀 v 的版本号，如 1.7.0。 */
    val latestVersion: String,
    val currentVersion: String,
    /** GitHub Release 页面（查看更新说明）。 */
    val releaseUrl: String,
    /** 优先为 Release 附件里的 APK 直链；没有附件时回退为 Release 页面。 */
    val downloadUrl: String,
    val publishedAt: String = "",
)

sealed class UpdateCheckResult {
    object UpToDate : UpdateCheckResult()
    data class Available(val update: AppUpdate) : UpdateCheckResult()
    data class Failed(val reason: String) : UpdateCheckResult()
}

/**
 * App 版本更新检查（只检查，不自动下载/安装）：
 * - 版本源固定为 GitHub 仓库 Releases 的 `releases/latest`（自动排除 draft / prerelease）；
 * - 纯解析/比较逻辑与网络分开，方便离线单测；
 * - 接口失败、限流、非版本 tag 一律返回 [UpdateCheckResult.Failed]，绝不把未知当「有新版本」。
 */
object UpdateChecker {
    const val REPO_SLUG = "Mumeione/ai-credits-auto-checkin"
    const val LATEST_RELEASE_API =
        "https://api.github.com/repos/Mumeione/ai-credits-auto-checkin/releases/latest"
    const val RELEASES_PAGE =
        "https://github.com/Mumeione/ai-credits-auto-checkin/releases/latest"

    /** 去掉首尾空白与开头的 v/V；其余保持原样（如 1.7.0）。 */
    fun cleanVersionText(raw: String): String = raw.trim().trimStart('v', 'V')

    /** 宽松解析版本号：支持 1 / 1.7 / 1.7.0 / v1.7.0 / 1.7.0-beta.1；解析失败返回 null。 */
    fun versionParts(raw: String): List<Int>? {
        val cleaned = cleanVersionText(raw)
        val m = Regex("^(\\d+(?:\\.\\d+){0,3})(?:[-+].*)?$").matchEntire(cleaned) ?: return null
        return m.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
    }

    /** candidate 是否严格新于 current（缺位补 0；任一无法解析都视为「不是更新」）。 */
    fun isNewer(candidate: String, current: String): Boolean {
        val c = versionParts(candidate) ?: return false
        val b = versionParts(current) ?: return false
        val size = maxOf(c.size, b.size)
        for (i in 0 until size) {
            val x = c.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /**
     * 解析 GitHub `releases/latest` 的响应。
     * 有新版本时优先选附件里的 APK：优先文件名含 `release` 的 `.apk`，否则任意 `.apk`，最后回退 Release 页面。
     */
    fun parseRelease(
        httpCode: Int,
        body: String,
        currentVersion: String,
        fallbackReleaseUrl: String = RELEASES_PAGE,
    ): UpdateCheckResult {
        if (httpCode == 403 || httpCode == 429) return UpdateCheckResult.Failed("GitHub 接口限流，请稍后再试")
        if (httpCode == 404) return UpdateCheckResult.Failed("未找到发布版本")
        if (httpCode != 200) return UpdateCheckResult.Failed("HTTP $httpCode")
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            return UpdateCheckResult.Failed("响应不是合法 JSON")
        }
        if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
            return UpdateCheckResult.Failed("暂无正式版本")
        }
        val tag = json.optString("tag_name").trim()
        if (tag.isEmpty() || versionParts(tag) == null) return UpdateCheckResult.Failed("版本号无法识别")
        val latest = cleanVersionText(tag)
        if (!isNewer(latest, currentVersion)) return UpdateCheckResult.UpToDate

        val htmlUrl = json.optString("html_url").trim().ifBlank { fallbackReleaseUrl }
        var apkUrl = ""
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            val candidates = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
                .filter { it.optString("name").endsWith(".apk", ignoreCase = true) }
            val apk = candidates.firstOrNull { it.optString("name").contains("release", ignoreCase = true) }
                ?: candidates.firstOrNull()
            apkUrl = apk?.optString("browser_download_url")?.trim().orEmpty()
        }
        return UpdateCheckResult.Available(
            AppUpdate(
                latestVersion = latest,
                currentVersion = cleanVersionText(currentVersion),
                releaseUrl = htmlUrl,
                downloadUrl = apkUrl.ifBlank { htmlUrl },
                publishedAt = json.optString("published_at"),
            )
        )
    }

    /** 联网查询最新 Release（超时 10 秒；所有异常收敛为 Failed，不抛出）。 */
    fun fetchLatest(currentVersion: String): UpdateCheckResult {
        return try {
            val resp = ApiClient.getRaw(
                LATEST_RELEASE_API,
                mapOf(
                    "Accept" to "application/vnd.github+json",
                    "User-Agent" to "AutoCheckin/${cleanVersionText(currentVersion)}",
                ),
                connectTimeoutSec = 10,
                readTimeoutSec = 10,
            )
            parseRelease(resp.code, resp.body, currentVersion)
        } catch (e: Exception) {
            UpdateCheckResult.Failed("网络异常：${e.message ?: "无法连接"}")
        }
    }
}
