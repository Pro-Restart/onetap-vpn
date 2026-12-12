package com.onetapvpn.update

import org.junit.Assert.*
import org.junit.Test

class AppUpdatesTest {
    @Test fun prefersKyssnetAssetAndStillAcceptsOlderAssetNames() {
        val tag = "v1.0.7"
        val legacy = requireNotNull(parseAppRelease(response(tag)))
        val branded = requireNotNull(parseAppRelease(response(tag).replace("OneTapVPN-", "Kyssnet-")))
        val both = legacy.copy(assets = legacy.assets + branded.assets)
        assertEquals("Kyssnet-$tag.apk", both.apkFor(listOf("arm64-v8a"))?.name)
        assertEquals("Kyssnet-$tag-armeabi-v7a.apk", both.apkFor(listOf("armeabi-v7a"))?.name)
        assertEquals("OneTapVPN-$tag.apk", legacy.apkFor(listOf("arm64-v8a"))?.name)
    }

    @Test fun forksArePublicSortedByPushTimeAndAvailableFromMemory() {
        var requests = 0
        var fail = false
        val forks = UpdateForks(request = {
            requests++
            check(!fail)
            """[
                {"full_name":"old/project","private":false,"pushed_at":"2026-01-01T10:00:00Z"},
                {"full_name":"private/project","private":true,"pushed_at":"2026-11-01T10:00:00Z"},
                {"full_name":"new/project","private":false,"pushed_at":"2026-06-01T10:00:00Z"},
                {"full_name":"other/project","private":false,"visibility":"internal"},
                {"full_name":"bad/project/extra","private":false},
                {"full_name":"pro-restart/onetap-vpn","private":false}
            ]"""
        }, clock = { 1 })
        val sorted = listOf(UpdateSource.PRIMARY, "new/project", "old/project", "saved/project")
        assertEquals(sorted, forks.repositories("saved/project"))
        assertEquals(sorted, forks.repositories("saved/project"))
        assertEquals(1, requests)
        fail = true
        assertEquals(sorted, forks.repositories("saved/project", force = true))
        assertEquals(2, requests)
        assertEquals(listOf(UpdateSource.PRIMARY, "saved/project"),
            UpdateForks(request = { error("Offline") }).repositories("saved/project"))
    }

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

    @Test fun changingRepositoryOrChannelInvalidatesTheEntireCheckCache() {
        val stable = UpdateCache(body = response("v1.10.0"), lastCheck = 10, retryAt = 20, rateLimitUntil = 30)
        assertEquals("v1.10.0", stable.latest()?.tag)
        assertSame(stable, stable.withSource(UpdateSource.DEFAULT))

        val fork = requireNotNull(UpdateSource.parse(" Example_Org/onetap.vpn ", false))
        val changed = stable.withSource(fork)
        assertEquals("https://api.github.com/repos/Example_Org/onetap.vpn/releases/latest", fork.endpoint.toString())
        assertEquals(UpdateCache(source = fork), changed)
        assertNull(parseAppRelease(response("v1.10.0"), fork))
        val forkResponse = response("v1.10.0").replace(UpdateSource.PRIMARY, fork.repository)
        assertNotNull(parseAppRelease(forkResponse, fork)?.apkFor(listOf("arm64-v8a")))
        val foreignAsset = forkResponse.replace("/${fork.repository}/releases/download/", "/Other/app/releases/download/")
        assertTrue(requireNotNull(parseAppRelease(foreignAsset, fork)).assets.isEmpty())
        val channel = requireNotNull(UpdateSource.parse(fork.repository, true))
        assertEquals(UpdateCache(source = channel), changed.copy(body = forkResponse, lastCheck = 10).withSource(channel))
        assertEquals("https://api.github.com/repos/Example_Org/onetap.vpn/releases?per_page=20", channel.endpoint.toString())
    }

    @Test fun validatesForkAndFindsNewestEligiblePrerelease() {
        for (invalid in listOf("", "org", "org/name/extra", "https://github.com/org/name", "org/%2e", "../name",
            "org/..", "org/name?query=1", "org /name", "org/@name", "org/name#tag")) {
            assertNull(invalid, UpdateSource.parse(invalid, true))
        }
        assertEquals(UpdateSource.DEFAULT, UpdateSource.parse("pro-restart/ONETAP-VPN", false))
        val channel = requireNotNull(UpdateSource.parse(UpdateSource.PRIMARY, true))
        fun rc(tag: String) = response(tag).replace("\"prerelease\":false", "\"prerelease\":true")
        val draft = response("v3.0.0").replace("\"draft\":false", "\"draft\":true")
        val list = listOf(rc("v2.0.0-rc.2"), draft, rc("v2.0.0-rc.10"), response("v1.9.9")).joinToString(",", "[", "]")
        val candidate = requireNotNull(parseReleaseResponse(list, channel))
        assertEquals("v2.0.0-rc.10", candidate.tag)
        assertTrue(candidate.isNewerThan("1.9.9"))
        assertTrue(candidate.isNewerThan("2.0.0-rc.2"))
        assertFalse(candidate.isNewerThan("2.0.0"))
        assertFalse(candidate.isNewerThan("2.0.0-rc.11"))
        assertNull(parseAppRelease(rc("v2.0.0-rc.10")))
        assertNull(parseReleaseResponse("[$draft]", channel))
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
