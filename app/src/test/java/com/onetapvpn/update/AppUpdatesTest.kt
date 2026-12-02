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
        assertTrue(requireNotNull(parseAppRelease(body)).engineUpdated)
    }

    @Test fun snoozeExpiresAndDoesNotHideAnotherRelease() {
        val release = requireNotNull(parseAppRelease(response("v1.10.0")))
        val until = 100L + SNOOZE_INTERVAL
        assertFalse(release.visible("1.9.0", "v1.10.0", until, until - 1))
        assertTrue(release.visible("1.9.0", "v1.10.0", until, until))
        assertTrue(release.visible("1.9.0", "v1.9.1", until, until - 1))
        assertFalse(release.visible("1.10.0", null, 0, until))
    }

    private fun response(tag: String) = """
        {"tag_name":"$tag","draft":false,"prerelease":false,
        "html_url":"https://github.com/Pro-Restart/onetap-vpn/releases/tag/$tag",
        "body":"<!-- freeturn-updated: v6.0.0 -->"}
    """.trimIndent()
}
