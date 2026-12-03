package com.onetapvpn.engine

import com.onetapvpn.ui.VkAutoPickup
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VkAccountSessionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun profileUsesPublicFieldsAndRejectsUnsafeAvatarUrls() {
        val account = VkSessionVerification.parseProfile(
            """{"response":[{"first_name":"Example","last_name":"User","screen_name":"synthetic","photo_200":"https://example.com/avatar.png"}]}"""
        )
        assertEquals(VkAccountProfile("Example User", "synthetic", "https://example.com/avatar.png"), account)
        assertNull(VkSessionVerification.parseProfile("""{"error":{"error_code":5}}"""))
        assertNull(VkAccountProfile.create("Example", "synthetic", "http://example.com/avatar.png")?.avatarUrl)
    }

    @Test fun accountSharesVerifiedRecordAndLogoutRemovesBothSdkAndProfileFiles() {
        val directory = temporary.newFolder("vk")
        val sdk = directory.resolve("sdk").apply { mkdir() }
        sdk.resolve("vk_session.json").writeText("synthetic")
        val file = directory.resolve("verified-session")
        val account = VkAccountProfile("Example User", "synthetic", null)
        val session = FreeTurnVkSession.Session("remixsid=synthetic", "test-agent", account)
        file.writeText(FreeTurnVkSession.encodeRecord(session))
        assertEquals(account, file.bufferedReader().use(FreeTurnVkSession::decodeRecord)?.account)
        assertNull("test-agent\nremixsid=synthetic".reader().buffered().use(FreeTurnVkSession::decodeRecord)?.account)
        assertTrue(FreeTurnVkSession.clearLocalData(directory))
        assertFalse(directory.exists())
    }

    @Test fun autoPickupIgnoresLoginPagesAndDuplicateEventsAndResetsOnAccountChange() {
        val gate = VkAutoPickup()
        val candidate = "remixsid=synthetic"
        assertFalse(gate.shouldVerify("https://id.vk.ru/auth", candidate))
        assertFalse(gate.shouldVerify("https://example.com/account/", candidate))
        assertTrue(gate.shouldVerify("https://id.vk.ru/account/", candidate))
        assertFalse(gate.shouldVerify("https://m.vk.com/", candidate))
        assertTrue(gate.shouldVerify("https://m.vk.com/", "remixsid=other"))
        gate.reset()
        assertTrue(gate.shouldVerify("https://m.vk.com/", candidate))
    }
}
