package com.example.data

import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

/**
 * Checks GitHub Releases API for updates across Stable and Beta (pre-release) channels.
 * Opens the release URL in the browser via Intent.ACTION_VIEW (no REQUEST_INSTALL_PACKAGES).
 */
class UpdateChecker(
    private val repositorySlug: String = "Ziadzero0/SeparateAppSound",
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    suspend fun checkForUpdates(channel: UpdateChannel): UpdateCheckState =
        withContext(Dispatchers.IO) {
            val currentVersion = BuildConfig.VERSION_NAME
            val url = "https://api.github.com/repos/$repositorySlug/releases?per_page=10"
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "SeparateSound-Android/$currentVersion")
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext UpdateCheckState.Error(
                            "GitHub returned HTTP ${response.code}. Try again later.",
                        )
                    }
                    val body = response.body?.string().orEmpty()
                    val releases = JSONArray(body)
                    if (releases.length() == 0) {
                        return@withContext UpdateCheckState.UpToDate(
                            currentVersion = currentVersion,
                            latestTag = "v$currentVersion",
                            channel = channel,
                        )
                    }

                    // Filter releases by chosen channel (stable ignores prereleases; beta includes all)
                    var bestTag: String? = null
                    var bestNotes = ""
                    var bestUrl = "https://github.com/$repositorySlug/releases"
                    var bestPrerelease = false

                    for (i in 0 until releases.length()) {
                        val rel = releases.optJSONObject(i) ?: continue
                        val draft = rel.optBoolean("draft", false)
                        if (draft) continue
                        val isPre = rel.optBoolean("prerelease", false)
                        if (channel == UpdateChannel.STABLE && isPre) continue

                        bestTag = rel.optString("tag_name").takeIf { it.isNotBlank() } ?: continue
                        bestNotes = rel.optString("body").take(320)
                        bestUrl = rel.optString("html_url").ifBlank { bestUrl }
                        bestPrerelease = isPre
                        break
                    }

                    if (bestTag == null) {
                        return@withContext UpdateCheckState.UpToDate(
                            currentVersion = currentVersion,
                            latestTag = "v$currentVersion",
                            channel = channel,
                        )
                    }

                    val normalizedLatest = bestTag.removePrefix("v").removePrefix("V")
                    if (compareSemver(normalizedLatest, currentVersion) > 0) {
                        UpdateCheckState.UpdateAvailable(
                            currentVersion = currentVersion,
                            latestTag = bestTag,
                            releaseNotes = bestNotes,
                            releaseUrl = bestUrl,
                            isPrerelease = bestPrerelease,
                        )
                    } else {
                        UpdateCheckState.UpToDate(
                            currentVersion = currentVersion,
                            latestTag = bestTag,
                            channel = channel,
                        )
                    }
                }
            } catch (t: Throwable) {
                UpdateCheckState.Error(t.message ?: "Unable to reach GitHub Releases.")
            }
        }

    private fun compareSemver(remote: String, local: String): Int {
        val rParts = remote.substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val lParts = local.substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r != l) return r.compareTo(l)
        }
        return 0
    }
}
