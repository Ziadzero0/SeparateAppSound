package com.separatesound.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.separatesound.data.AppPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

internal class AppUpdateManager(
    private val prefs: AppPrefs
) {
    private val executor = Executors.newSingleThreadExecutor()

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    fun checkForUpdates(currentVersion: String, manual: Boolean) {
        if (!manual) {
            if (!prefs.autoCheckUpdates) return
            val elapsed = System.currentTimeMillis() - prefs.lastUpdateCheckMs
            if (elapsed in 0 until AUTO_CHECK_INTERVAL_MS) return
        }

        if (_state.value is UpdateState.Checking) return

        if (manual) {
            _state.value = UpdateState.Checking
        }

        executor.execute {
            runCheck(currentVersion = currentVersion, manual = manual)
        }
    }

    fun openReleasePage(context: Context, url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun skipVersion(tagName: String) {
        prefs.dismissedUpdateTag = tagName
    }

    fun shutdown() {
        executor.shutdown()
    }

    private fun runCheck(currentVersion: String, manual: Boolean) {
        val channel = prefs.updateChannel
        val apiUrl = if (channel == UpdateChannel.STABLE) {
            UpdateConfig.LATEST_RELEASE_API
        } else {
            UpdateConfig.ALL_RELEASES_API
        }

        var conn: HttpURLConnection? = null
        try {
            conn = openFollowingRedirects(apiUrl, currentVersion)
            val code = conn.responseCode
            if (code == 403 || code == 429) {
                if (manual) {
                    _state.value = UpdateState.Error("GitHub rate limit reached. Try again later.")
                }
                return
            }
            if (code !in 200..299) {
                if (manual) {
                    val msg = if (code == 404) {
                        "No release found for ${channel.name.lowercase()} channel"
                    } else {
                        "HTTP $code while checking updates"
                    }
                    _state.value = UpdateState.Error(msg)
                }
                return
            }

            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val candidate = UpdateVersionParser.selectBestRelease(body, channel)
            prefs.lastUpdateCheckMs = System.currentTimeMillis()

            if (candidate != null && UpdateVersionParser.isNewerVersion(candidate.versionName, currentVersion)) {
                if (manual && prefs.dismissedUpdateTag == candidate.tagName) {
                    prefs.dismissedUpdateTag = null
                }
                _state.value = UpdateState.Available(candidate)
            } else {
                _state.value = if (manual) {
                    UpdateState.UpToDate(System.currentTimeMillis())
                } else {
                    UpdateState.Idle
                }
            }
        } catch (t: Throwable) {
            if (manual) {
                _state.value = UpdateState.Error(t.message ?: "Unable to check for updates")
            }
        } finally {
            conn?.disconnect()
        }
    }

    private fun openFollowingRedirects(initialUrl: String, uaVersion: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) { hop ->
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", "SeparateAppSound/$uaVersion")
                if (hop == 0) {
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
            }
            val code = conn.responseCode
            if (code in REDIRECT_CODES) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    error("Redirect location missing (HTTP $code)")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        error("Too many redirects while connecting")
    }

    private companion object {
        const val AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 15_000
        const val MAX_REDIRECTS = 5
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
