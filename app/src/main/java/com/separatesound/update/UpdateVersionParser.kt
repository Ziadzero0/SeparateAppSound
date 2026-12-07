package com.separatesound.update

import org.json.JSONArray
import org.json.JSONObject

data class ParsedVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRank: Int,
    val preNum: Int
) : Comparable<ParsedVersion> {
    override fun compareTo(other: ParsedVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (preRank != other.preRank) return preRank.compareTo(other.preRank)
        return preNum.compareTo(other.preNum)
    }
}

internal object UpdateVersionParser {
    private val CORE_REGEX = Regex("^(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?")
    private val TRAILING_DIGITS = Regex("(\\d+)$")

    fun parseVersion(raw: String): ParsedVersion? {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        if (cleaned.isEmpty()) return null

        val hyphenIdx = cleaned.indexOf('-')
        val corePart = if (hyphenIdx >= 0) cleaned.substring(0, hyphenIdx) else cleaned
        val coreMatch = CORE_REGEX.find(corePart) ?: return null

        val major = coreMatch.groupValues[1].toIntOrNull() ?: return null
        val minor = coreMatch.groupValues[2].toIntOrNull() ?: 0
        val patch = coreMatch.groupValues[3].toIntOrNull() ?: 0

        if (hyphenIdx < 0) {
            return ParsedVersion(major = major, minor = minor, patch = patch, preRank = 4, preNum = 0)
        }

        val prePart = cleaned.substring(hyphenIdx + 1).lowercase()
        val preRank = when {
            prePart.startsWith("alpha") -> 1
            prePart.startsWith("beta") -> 2
            prePart.startsWith("rc") -> 3
            else -> 0
        }
        val preNum = TRAILING_DIGITS.find(prePart)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return ParsedVersion(major = major, minor = minor, patch = patch, preRank = preRank, preNum = preNum)
    }

    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        val remote = parseVersion(remoteVersion) ?: return false
        val current = parseVersion(currentVersion) ?: return false
        return remote > current
    }

    fun parseReleaseObject(obj: JSONObject): AvailableUpdate? {
        if (obj.optBoolean("draft", false)) return null
        val tagName = obj.optString("tag_name").trim()
        if (tagName.isEmpty()) return null

        val assets = obj.optJSONArray("assets") ?: return null
        var hasApk = false
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name").trim()
            val url = asset.optString("browser_download_url").trim()
            if (name.endsWith(".apk", ignoreCase = true) && url.isNotEmpty()) {
                hasApk = true
                break
            }
        }
        if (!hasApk) return null

        val versionName = tagName.removePrefix("v").removePrefix("V")
        val htmlUrl = obj.optString("html_url").trim().ifEmpty { UpdateConfig.RELEASES_PAGE_URL }
        return AvailableUpdate(
            versionName = versionName,
            tagName = tagName,
            isPrerelease = obj.optBoolean("prerelease", false),
            releaseNotes = obj.optString("body").trim(),
            htmlUrl = htmlUrl
        )
    }

    fun selectBestRelease(releasesJson: String, channel: UpdateChannel): AvailableUpdate? {
        val trimmed = releasesJson.trim()
        if (trimmed.isEmpty()) return null

        val candidates = ArrayList<AvailableUpdate>()
        if (trimmed.startsWith("[")) {
            val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseReleaseObject(obj)?.let { candidates.add(it) }
            }
        } else {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            parseReleaseObject(obj)?.let { candidates.add(it) }
        }

        val filtered = if (channel == UpdateChannel.STABLE) {
            candidates.filter { !it.isPrerelease }
        } else {
            candidates
        }

        var best: AvailableUpdate? = null
        var bestParsed: ParsedVersion? = null
        for (item in filtered) {
            val parsed = parseVersion(item.versionName) ?: continue
            if (bestParsed == null || parsed > bestParsed) {
                bestParsed = parsed
                best = item
            }
        }
        return best
    }
}
