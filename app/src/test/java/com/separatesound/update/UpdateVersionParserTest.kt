package com.separatesound.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateVersionParserTest {

    @Test
    fun versionComparisonOrdersPrereleasesAndStableCorrectly() {
        assertTrue(UpdateVersionParser.isNewerVersion("v1.0.0-beta.2", "1.0.0-beta.1"))
        assertTrue(UpdateVersionParser.isNewerVersion("1.0.0-rc.1", "1.0.0-beta.2"))
        assertTrue(UpdateVersionParser.isNewerVersion("1.0.0", "1.0.0-beta.2"))
        assertTrue(UpdateVersionParser.isNewerVersion("1.0.0", "1.0.0-rc.1"))
        assertTrue(UpdateVersionParser.isNewerVersion("1.0.1-beta.1", "1.0.0"))
        assertTrue(UpdateVersionParser.isNewerVersion("1.0.1", "1.0.1-beta.2"))
        assertTrue(UpdateVersionParser.isNewerVersion("v1.1.0", "1.0.9"))

        assertFalse(UpdateVersionParser.isNewerVersion("1.0.0", "1.0.0"))
        assertFalse(UpdateVersionParser.isNewerVersion("v1.0.0-beta.2", "1.0.0"))
        assertFalse(UpdateVersionParser.isNewerVersion("1.0.0-alpha.9", "1.0.0-beta.1"))
    }

    @Test
    fun selectBestReleaseRespectsChannelAndSkipsDraftsOrNoApk() {
        val releases = JSONArray()
            .put(
                releaseJson(
                    tag = "v1.2.0",
                    prerelease = false,
                    draft = true,
                    apkName = "SeparateAppSound-v1.2.0.apk"
                )
            )
            .put(
                releaseJson(
                    tag = "v1.1.0-beta.1",
                    prerelease = true,
                    draft = false,
                    apkName = "SeparateAppSound-v1.1.0-beta.1.apk"
                )
            )
            .put(
                releaseJson(
                    tag = "v1.0.1",
                    prerelease = false,
                    draft = false,
                    apkName = "SeparateAppSound-v1.0.1.apk"
                )
            )
            .put(
                JSONObject().apply {
                    put("tag_name", "v1.0.2")
                    put("prerelease", false)
                    put("draft", false)
                    put("assets", JSONArray())
                }
            )
            .toString()

        val stablePick = UpdateVersionParser.selectBestRelease(releases, UpdateChannel.STABLE)
        assertNotNull(stablePick)
        assertEquals("v1.0.1", stablePick!!.tagName)
        assertEquals("https://github.com/Ziadzero0/SeparateAppSound/releases/tag/v1.0.1", stablePick.htmlUrl)
        assertFalse(stablePick.isPrerelease)

        val betaPick = UpdateVersionParser.selectBestRelease(releases, UpdateChannel.BETA)
        assertNotNull(betaPick)
        assertEquals("v1.1.0-beta.1", betaPick!!.tagName)
        assertTrue(betaPick.isPrerelease)
    }

    private fun releaseJson(
        tag: String,
        prerelease: Boolean,
        draft: Boolean,
        apkName: String
    ): JSONObject {
        val assets = JSONArray().put(
            JSONObject().apply {
                put("name", apkName)
                put("browser_download_url", "https://github.com/Ziadzero0/SeparateAppSound/releases/download/$tag/$apkName")
            }
        )
        return JSONObject().apply {
            put("tag_name", tag)
            put("prerelease", prerelease)
            put("draft", draft)
            put("body", "Notes for $tag")
            put("html_url", "https://github.com/Ziadzero0/SeparateAppSound/releases/tag/$tag")
            put("assets", assets)
        }
    }
}
