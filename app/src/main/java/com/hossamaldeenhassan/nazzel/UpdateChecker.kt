package com.hossamaldeenhassan.nazzel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val latestVersion: String,
    val releaseName: String,
    val releaseUrl: String,
    val isNewer: Boolean
)

/**
 * Checks the project's GitHub Releases for a newer app version and hands
 * back the release page link. It never downloads or installs anything:
 * the user opens the page and decides. Only an https github.com URL under
 * this repository's releases path is accepted from the API response.
 */
object UpdateChecker {
    // The repository name really ends with a hyphen.
    private const val REPO_PATH = "/HossamAldeenHassan/Nazzel-"
    // The list endpoint, not /latest: Android builds so far are prereleases
    // (which /latest hides) and the same repo also carries desktop tags,
    // which must not be mistaken for an Android update.
    private const val API_URL =
        "https://api.github.com/repos/HossamAldeenHassan/Nazzel-/releases?per_page=30"

    suspend fun check(currentVersion: String): AppUpdateInfo = withContext(Dispatchers.IO) {
        val connection = (URL(API_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Nazzel-Android/" + currentVersion)
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw NazzelError(R.string.err_update_check, "GitHub HTTP $code")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val releases = JSONArray(body)
            var bestTag = ""
            var bestName = ""
            var bestUrl = ""
            var bestVersion = ""
            var bestPrerelease = true
            for (i in 0 until releases.length()) {
                val item = releases.optJSONObject(i) ?: continue
                if (item.optBoolean("draft")) continue
                val tag = item.optString("tag_name").trim()
                // Android tags look like v0.2.0 or v0.1.6-debug; desktop
                // tags (desktop-v...) and anything else are ignored.
                if (!tag.matches(Regex("v\\d+\\.\\d+\\.\\d+.*"))) continue
                val version = tag.removePrefix("v")
                    .substringBefore('-').substringBefore('+')
                val prerelease = item.optBoolean("prerelease")
                val cmp = if (bestVersion.isBlank()) 1
                    else compareVersions(version, bestVersion)
                if (cmp > 0 || (cmp == 0 && bestPrerelease && !prerelease)) {
                    val htmlUrl = item.optString("html_url").trim()
                    if (!isTrustedReleaseUrl(htmlUrl)) continue
                    bestTag = tag
                    bestName = item.optString("name").trim()
                    bestUrl = htmlUrl
                    bestVersion = version
                    bestPrerelease = prerelease
                }
            }
            if (bestTag.isBlank()) {
                throw NazzelError(R.string.err_update_check, "no Android release found")
            }
            val tag = bestTag
            val name = bestName
            val htmlUrl = bestUrl
            val latest = bestVersion
            AppUpdateInfo(
                latestVersion = latest,
                releaseName = name.ifBlank { tag },
                releaseUrl = htmlUrl,
                isNewer = compareVersions(latest, currentVersion) > 0
            )
        } catch (e: NazzelError) {
            throw e
        } catch (t: Throwable) {
            AppLog.error("UPDATE", "release check failed", t)
            throw NazzelError(R.string.err_update_check, t.message ?: t.javaClass.simpleName)
        } finally {
            connection.disconnect()
        }
    }

    private fun isTrustedReleaseUrl(raw: String): Boolean {
        val url = runCatching { URL(raw) }.getOrNull() ?: return false
        return url.protocol == "https" &&
            url.host.equals("github.com", ignoreCase = true) &&
            url.userInfo == null &&
            url.path.startsWith(REPO_PATH + "/releases")
    }
}
