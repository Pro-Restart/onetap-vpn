package com.onetapvpn.update

import org.junit.Assert.*
import org.junit.Test

class AppUpdatesTest {
    @Test fun comparesNumericComponentsAndStableVersions() {
        val release = requireNotNull(parseAppRelease(response("v1.10.0")))
        assertTrue(release.isNewerThan("1.9.9"))
        assertTrue(release.isNewerThan("1.10.0-rc.1"))
        assertFalse(release.isNewerThan("v1.10.0+build"))
        assertFalse(release.isNewerThan("2.0.0"))
        assertFalse(release.isNewerThan("invalid"))
    }

    @Test fun onlyAcceptsStableReleasesAtTheExpectedGitHubPage() {
        val body = response("v1.10.0")
        assertNull(parseAppRelease(body.replace("github.com", "example.invalid")))
        assertNull(parseAppRelease(body.replace("github.com/", "github.com@evil.invalid/")))
        assertNull(parseAppRelease(body.replace("Pro-Restart", "Other")))
        assertNull(parseAppRelease(body.replace("\"draft\":false", "\"draft\":true")))
        assertNull(parseAppRelease(response("v1.10.0-rc.1")))
        assertNull(parseAppRelease("{}"))
        assertNull(parseAppRelease(body.replace("\"draft\":false", "\"draft\":null")))
        assertNull(parseAppRelease(body.replace("\"draft\":false", "\"draft\":{}")))
        assertEquals("Исправления", requireNotNull(parseAppRelease(body)).notes)
    }

    @Test fun picksOnlyAnApkForAnAbiTheDeviceSupports() {
        val release = requireNotNull(parseAppRelease(response("v1.10.0")))
        assertEquals("OneTapVPN-v1.10.0.apk", release.apkFor(listOf("arm64-v8a", "armeabi-v7a"))?.name)
        assertEquals("OneTapVPN-v1.10.0-armeabi-v7a.apk", release.apkFor(listOf("armeabi-v7a"))?.name)
        assertEquals("2026-01-02T03:04:05Z", release.publishedAt)
        assertNull(release.apkFor(listOf("x86_64")))
        val arm32 = release.assets.filter { it.name.endsWith("-armeabi-v7a.apk") }
        assertNull(release.copy(assets = arm32).apkFor(listOf("arm64-v8a")))
        assertEquals(arm32.single(), release.copy(assets = arm32).apkFor(listOf("arm64-v8a", "armeabi-v7a")))
    }

    @Test fun rejectsAnAssetOutsideTheReleaseAndOversizedApks() {
        val body = response("v1.10.0")
        val wrongRepo = body.replace("/releases/download/v1.10.0/", "/releases/download/v2.0.0/")
        assertTrue(requireNotNull(parseAppRelease(wrongRepo)).assets.isEmpty())
        assertTrue(requireNotNull(parseAppRelease(body.replace("36000000", "999999999"))).assets.isEmpty())
    }

    private fun response(tag: String) = """
        {"tag_name":"$tag","draft":false,"prerelease":false,
        "html_url":"https://github.com/Pro-Restart/onetap-vpn/releases/tag/$tag",
        "published_at":"2026-01-02T03:04:05Z","body":"<!-- freeturn-updated: v6.0.0 -->\nИсправления",
        "assets":[
          {"name":"OneTapVPN-$tag.apk","size":36000000,"browser_download_url":"https://github.com/Pro-Restart/onetap-vpn/releases/download/$tag/OneTapVPN-$tag.apk"},
          {"name":"OneTapVPN-$tag-armeabi-v7a.apk","size":36000000,"browser_download_url":"https://github.com/Pro-Restart/onetap-vpn/releases/download/$tag/OneTapVPN-$tag-armeabi-v7a.apk"}
        ]}
    """.trimIndent()
}
