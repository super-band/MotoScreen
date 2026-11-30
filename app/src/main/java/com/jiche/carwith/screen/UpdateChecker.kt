package com.jiche.carwith.screen

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * GitHub Release 检查（走 gh-proxy）。
 *
 * 只查 latest。仓库的 Release tag 固定是 `latest`，真正的版本号在
 * Release 标题和 APK 文件名里，所以版本提取优先看资产文件名。
 */
data class UpdateRelease(
    val version: String,
    val title: String,
    val notes: String,
    val pageUrl: String,
    val apkUrl: String?,
    val apkSize: Long,
) {
    fun sizeText(): String {
        if (apkSize <= 0) return ""
        val mb = apkSize / 1048576.0
        return if (mb >= 1) String.format("%.1f MB", mb) else "${apkSize / 1024} KB"
    }
}

sealed interface UpdateCheckResult {
    data class Newer(val release: UpdateRelease) : UpdateCheckResult
    data class Current(val release: UpdateRelease?) : UpdateCheckResult
    data class Failed(val message: String) : UpdateCheckResult
}

object UpdateChecker {
    private const val OWNER = "super-band"
    private const val REPO = "MotoScreen"
    private const val API = "https://gh-proxy.com/https://api.github.com/repos/$OWNER/$REPO/releases/latest"
    private const val RELEASES_PAGE = "https://github.com/$OWNER/$REPO/releases"
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 8000

    private data class Asset(
        val name: String,
        val url: String,
        val size: Long,
    )

    private data class ParsedVersion(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val beta: Int?,
    )

    fun check(currentVersion: String): UpdateCheckResult {
        val conn = try {
            (URL(API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "MotoScreen/$currentVersion")
            }
        } catch (e: IOException) {
            return UpdateCheckResult.Failed("连不上更新服务器：${e.message ?: "网络不可用"}")
        }

        try {
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_NOT_FOUND -> return UpdateCheckResult.Current(null)
                403, 429 -> return UpdateCheckResult.Failed("GitHub 访问太频繁，过几分钟再试")
                HttpURLConnection.HTTP_OK -> Unit
                else -> return UpdateCheckResult.Failed("更新服务器返回 $code")
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val release = parse(json)
                ?: return UpdateCheckResult.Failed("这个 Release 里没有可识别的 APK")
            return if (isNewer(release.version, currentVersion)) {
                UpdateCheckResult.Newer(release)
            } else {
                UpdateCheckResult.Current(release)
            }
        } catch (e: SocketTimeoutException) {
            return UpdateCheckResult.Failed("检查更新超时。车机热点通常没有外网，换到有网的 Wi-Fi 再试")
        } catch (e: IOException) {
            return UpdateCheckResult.Failed("连不上更新服务器：${e.message ?: "网络不可用"}")
        } catch (e: Exception) {
            return UpdateCheckResult.Failed("更新信息解析失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(json: JSONObject): UpdateRelease? {
        val assets = json.optJSONArray("assets") ?: return null
        val apkAssets = ArrayList<Asset>()
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            val url = asset.optString("browser_download_url")
            if (url.isBlank()) continue
            apkAssets += Asset(name, proxyUrl(url), asset.optLong("size"))
        }
        val apk = apkAssets.firstOrNull { asset ->
            asset.name.contains("release", ignoreCase = true) &&
                !asset.name.contains("debug", ignoreCase = true) &&
                !asset.name.contains("unsigned", ignoreCase = true)
        } ?: apkAssets.firstOrNull { asset ->
            !asset.name.contains("debug", ignoreCase = true) &&
                !asset.name.contains("unsigned", ignoreCase = true)
        } ?: apkAssets.firstOrNull() ?: return null

        val title = json.optString("name").ifBlank { json.optString("tag_name") }
        val tag = json.optString("tag_name")
        val version = extractVersion(apk.name)
            ?: extractVersion(title)
            ?: extractVersion(tag)
            ?: return null
        return UpdateRelease(
            version = version,
            title = title.ifBlank { version },
            notes = json.optString("body"),
            pageUrl = json.optString("html_url").ifBlank { RELEASES_PAGE },
            apkUrl = apk.url,
            apkSize = apk.size,
        )
    }

    private fun proxyUrl(url: String): String =
        if (url.startsWith("https://github.com/")) "https://gh-proxy.com/$url" else url

    private fun extractVersion(raw: String): String? {
        val match = Regex("""(\d+)\.(\d+)(?:\.(\d+))?(?:-beta(\d+))?""", RegexOption.IGNORE_CASE)
            .find(raw) ?: return null
        return match.value
    }

    private fun parseVersion(raw: String): ParsedVersion? {
        val match = Regex("""(\d+)\.(\d+)(?:\.(\d+))?(?:-beta(\d+))?""", RegexOption.IGNORE_CASE)
            .find(raw) ?: return null
        return ParsedVersion(
            major = match.groupValues[1].toIntOrNull() ?: return null,
            minor = match.groupValues[2].toIntOrNull() ?: return null,
            patch = match.groupValues[3].toIntOrNull() ?: 0,
            beta = match.groupValues[4].toIntOrNull(),
        )
    }

    private fun isNewer(candidate: String, current: String): Boolean {
        val a = parseVersion(candidate) ?: return false
        val b = parseVersion(current) ?: return false
        if (a.major != b.major) return a.major > b.major
        if (a.minor != b.minor) return a.minor > b.minor
        if (a.patch != b.patch) return a.patch > b.patch
        return when {
            a.beta == null && b.beta == null -> false
            a.beta == null -> true
            b.beta == null -> false
            else -> a.beta > b.beta
        }
    }

    fun summary(raw: String, limit: Int = 360): String {
        val text = raw
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("!\\[[^]]*]\\([^)]*\\)"), " ")
            .replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")
            .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
            .replace(Regex("[*_>`|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (text.length <= limit) text else text.take(limit).trimEnd() + "…"
    }
}
