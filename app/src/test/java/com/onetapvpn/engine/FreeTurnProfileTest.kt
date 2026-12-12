package com.onetapvpn.engine

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnImportError
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.parser.LinkParser
import com.onetapvpn.profiles.CatalogProfile
import com.onetapvpn.profiles.CatalogResult
import com.onetapvpn.profiles.ProfileCatalog
import com.onetapvpn.profiles.ProfileCatalogCodec
import com.onetapvpn.ui.BYPASS_LABEL
import com.onetapvpn.ui.catalogDisplayName
import com.onetapvpn.ui.freeTurnModeLabel
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeTurnProfileTest {
    @Test fun directAndRelayEmitTheSameRestrictedLocalTransport() {
        for ((provider, call) in listOf("direct" to null, "vk" to "test_code")) {
            val config = parse(link("provider" to provider, "vk" to call)).coreConfig
            assertTrue(com.onetapvpn.parser.FreeTurnLocalTransport.isSafeTunnel(config, provider == "vk"))
            assertFalse(com.onetapvpn.parser.FreeTurnLocalTransport.isSafeTunnel(config, provider != "vk"))
        }
    }

    @Test fun catalogVariantsRetainTheNameAndPersistTheirOwnConnectionModes() {
        val profile = requireNotNull(LinkParser.detect(link("provider" to "vk", "vk" to "synthetic_call", "name" to "Original") + "#Nord%20Test"))
        val catalog = com.onetapvpn.profiles.ProfileCatalog.imported(listOf(profile))
        val (direct, relay) = catalog.entries
        val directMode = (direct.connectionConfig() as FreeTurnImport.Valid).profile.mode
        val relayMode = (relay.connectionConfig() as FreeTurnImport.Valid).profile.mode
        assertEquals(FreeTurnMode.DIRECT, directMode)
        assertEquals(FreeTurnMode.RELAY, relayMode)
        assertTrue(directMode.canConnect(false))
        assertFalse(relayMode.canConnect(false))
        assertEquals("Nord Test", direct.profile.label)
        assertEquals("Nord Test", relay.profile.label)
        assertEquals("Original", LinkParser.detect(link("name" to "Original"))?.label)
        assertTrue(com.onetapvpn.profiles.ProfileCatalog.imported(listOf(requireNotNull(LinkParser.detect(link()))))
            .entries.last().connectionConfig() is FreeTurnImport.RelayDraft)
        assertTrue(direct.id != relay.id)
        val codec = com.onetapvpn.profiles.ProfileCatalogCodec
        val saved = catalog.select(relay.id)
        assertEquals(com.onetapvpn.profiles.CatalogResult.Success(saved), codec.decode(codec.encode(saved)))
        val oldEntry = com.onetapvpn.profiles.CatalogProfile(relay.id, profile)
        val old = com.onetapvpn.profiles.ProfileCatalog(listOf(oldEntry), oldEntry.id)
        val migrated = (codec.decode(codec.encode(old)) as com.onetapvpn.profiles.CatalogResult.Success).value
        assertEquals(2, migrated.entries.size)
        assertEquals(FreeTurnMode.RELAY, migrated.selected?.freeTurnMode)
    }

    private val privateKey = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
    private val publicKey = Base64.getEncoder().encodeToString(ByteArray(32) { 2 })
    private val tunnel = """
        [Interface]
        PrivateKey = $privateKey
        Address = 192.0.2.2/32, 2001:db8::2/128
        DNS = 192.0.2.53, 2001:db8::53
        MTU = 1400

        [Peer]
        PublicKey = $publicKey
        AllowedIPs = 0.0.0.0/0, ::/0
        PersistentKeepalive = 25
    """.trimIndent()

    @Test fun freeTurnModeOverridesTheProviderWithoutChangingTheSourceProfile() {
        val link = link("provider" to "vk", "vk" to "test_code")
        val relay = FreeTurnLinkParser.parse(link, FreeTurnMode.RELAY) as FreeTurnImport.Valid
        val direct = FreeTurnLinkParser.parse(link, FreeTurnMode.DIRECT) as FreeTurnImport.Valid
        fun config(profile: FreeTurnImport.Valid) = Json.parseToJsonElement(profile.profile.coreConfig).jsonObject
        assertEquals(JsonPrimitive("vk"), config(relay)["provider"])
        assertEquals(listOf(JsonPrimitive("test_code")), config(relay).getValue("vk").jsonObject.getValue("links").jsonArray)
        assertEquals(JsonPrimitive("direct"), config(direct)["provider"])
        assertFalse(config(direct).getValue("vk").jsonObject.containsKey("links"))
        assertEquals(config(relay)["tunnel"], config(direct)["tunnel"])
        assertEquals(FreeTurnMode.DIRECT, parse(direct.link).mode)
        assertEquals(FreeTurnMode.RELAY, parse(link).mode)
        assertTrue(FreeTurnLinkParser.parse(link(), FreeTurnMode.RELAY) is FreeTurnImport.RelayDraft)
    }

    @Test fun directFalseForcesRelayAndPreservesLocationAndSelection() {
        val source = link("direct" to false, "name" to "🇫🇮 Финляндия", "vk" to "test_code")
        val forced = FreeTurnLinkParser.parse(source, FreeTurnMode.DIRECT) as FreeTurnImport.Valid
        assertFalse(forced.allowDirect)
        assertEquals(FreeTurnMode.RELAY, forced.profile.mode)
        assertEquals(FreeTurnMode.RELAY, parse(forced.link).mode)
        val sdkConfig = Json.parseToJsonElement(forced.profile.coreConfig).jsonObject
        assertEquals(JsonPrimitive("vk"), sdkConfig["provider"])
        assertFalse("direct" in sdkConfig)

        val catalog = ProfileCatalog.imported(listOf(requireNotNull(LinkParser.detect(source))))
        val entry = catalog.entries.single()
        assertEquals(entry.id, catalog.selected?.id)
        assertEquals(FreeTurnMode.RELAY, entry.freeTurnMode)
        assertEquals("🇫🇮 Финляндия", catalogDisplayName(entry, catalog.entries))
        assertEquals(BYPASS_LABEL, freeTurnModeLabel(entry))

        val stale = CatalogProfile(entry.id, entry.profile, FreeTurnMode.DIRECT)
        val saved = ProfileCatalog(listOf(stale), stale.id)
        assertEquals(CatalogResult.Success(catalog), ProfileCatalogCodec.decode(ProfileCatalogCodec.encode(saved)))
    }

    @Test fun directFalseWithoutACallRemainsRelayOnlyAfterCompletingTheDraft() {
        val draft = FreeTurnLinkParser.parse(link("direct" to false)) as FreeTurnImport.RelayDraft
        assertFalse(draft.allowDirect)
        assertTrue(draft.needsCall)
        val completed = FreeTurnLinkParser.complete(draft, "https://example.com/call/join/test_code", "") as FreeTurnImport.Valid
        assertFalse(completed.allowDirect)
        assertEquals(FreeTurnMode.RELAY, completed.profile.mode)
        assertError(FreeTurnImportError.VALUE, link("direct" to "false"))
        val directAllowed = FreeTurnLinkParser.parse(link("direct" to true)) as FreeTurnImport.Valid
        assertTrue(directAllowed.allowDirect)
        assertEquals(FreeTurnMode.DIRECT, directAllowed.profile.mode)
    }

    @Test fun onlyRelayRequiresVkSession() {
        assertFalse(FreeTurnMode.RELAY.canConnect(false))
        assertTrue(FreeTurnMode.RELAY.canConnect(true))
        assertTrue(FreeTurnMode.DIRECT.canConnect(false))
        assertTrue(FreeTurnMode.DIRECT.canConnect(true))
    }

    @Test fun vkDeepLinkTargetsOnlyTheOfficialApp() {
        assertTrue(com.onetapvpn.ui.isVkAppLink("vk", "com.vkontakte.android"))
        assertTrue(com.onetapvpn.ui.isVkAppLink("vkauthorize", null))
        assertFalse(com.onetapvpn.ui.isVkAppLink("vk", "example.app"))
        assertFalse(com.onetapvpn.ui.isVkAppLink("https", "com.vkontakte.android"))
    }

    @Test fun vkCookieDiagnosticNeverIncludesValuesOrUnknownKeys() {
        assertEquals(
            "remixsid,<other>,remixat",
            FreeTurnVkSession.diagnosticCookieKeys("remixsid=synthetic; unknown-secret=value; remixat=test")
        )
    }

    @Test fun vkLoginAllowsOnlyKnownHttpsOrigins() {
        for (host in listOf("id.vk.ru", "vk.com", "m.vk.com", "id.vk.com", "vk.ru", "login.vk.com", "oauth.vk.com")) {
            assertTrue(com.onetapvpn.ui.allowedVkLogin("https://$host/account/"))
        }
        assertFalse(com.onetapvpn.ui.allowedVkLogin("http://id.vk.ru/account/"))
        assertFalse(com.onetapvpn.ui.allowedVkLogin("https://id.vk.ru.example.com/account/"))
        assertFalse(com.onetapvpn.ui.allowedVkLogin("https://id.vk.ru@example.com/account/"))
        assertFalse(com.onetapvpn.ui.allowedVkLogin("https://id.vk.ru:8080/account/"))
    }

    @Test fun vkVerificationRequiresServerSuccessAndAToken() {
        assertTrue(VkSessionVerification.accepted("""{"type":"okay","data":{"access_token":"synthetic"}}"""))
        assertFalse(VkSessionVerification.accepted("""{"type":"okay","data":{"access_token":""}}"""))
        assertFalse(VkSessionVerification.accepted("""{"type":"okay","data":{}}"""))
        assertFalse(VkSessionVerification.accepted("""{"type":"error","data":{"access_token":"synthetic"}}"""))
        assertFalse(VkSessionVerification.accepted("<html>synthetic</html>"))
    }

    @Test fun vkSessionAcceptsModernAuthorizationCookieNames() {
        for (name in listOf("remixsid", "remixnsid", "remixstid", "remixat", "remixrt", "remixlg")) {
            assertEquals("$name=synthetic", FreeTurnVkSession.parse("$name=synthetic")?.cookies)
            assertNull(FreeTurnVkSession.parse("$name=; theme=dark"))
        }
        assertNull(FreeTurnVkSession.parse("remixlang=en; theme=dark"))
    }

    @Test fun vkSessionMergesDomainsAndAcceptsSdkJson() {
        val session = FreeTurnVkSession.merge(
            listOf("remixsid=; locale=en", "remixnsid=second; companion=abc==", "remixsid=first; locale=en"),
            "synthetic-agent"
        )
        assertEquals("locale=en; remixnsid=second; companion=abc==; remixsid=first", session?.cookies)
        assertEquals("synthetic-agent", session?.userAgent)
        val json = """{"cookies":"remixnsid=synthetic; theme=dark","ua":"example-agent"}"""
        assertEquals("remixnsid=synthetic; theme=dark", FreeTurnVkSession.parse(json)?.cookies)
        assertEquals("example-agent", FreeTurnVkSession.parse(json)?.userAgent)
        assertNull(FreeTurnVkSession.parse("""{"cookies":"theme=dark"}"""))
        assertNull(FreeTurnVkSession.parse("""{"cookies":["remixsid=synthetic"]}"""))
    }

    @Test fun vkSessionImportRequiresAValidCookieHeader() {
        val accepted = FreeTurnVkSession.parse("remixsid=synthetic; theme=dark", "example-agent")
        assertEquals("remixsid=synthetic; theme=dark", accepted?.cookies)
        assertEquals("example-agent", accepted?.userAgent)
        assertNull(FreeTurnVkSession.parse("theme=dark", ""))
        assertNull(FreeTurnVkSession.parse("remixsid=; theme=dark", ""))
        assertNull(FreeTurnVkSession.parse("remixsid=synthetic\r\nInvalid-Header: value", ""))
        assertNull(FreeTurnVkSession.parse("remixsid=synthetic; bad name=value", ""))
    }

    @Test fun `direct profile maps routes tunnel and dns without opening a host`() {
        val profile = parse(link("peer" to "[2001:db8::10]:65535", "dns" to "plain", "dnss" to "192.0.2.53, 2001:db8::53"))
        val json = Json.parseToJsonElement(profile.coreConfig).jsonObject
        assertEquals(FreeTurnMode.DIRECT, profile.mode)
        assertEquals(1400, profile.mtu)
        assertEquals(JsonPrimitive("wg"), json.getValue("tunnel").jsonObject["mode"])
        assertEquals(JsonPrimitive(tunnel), json.getValue("tunnel").jsonObject["config"])
        assertEquals(2, json.getValue("dns").jsonObject.getValue("servers").jsonArray.size)
        assertFalse(json.getValue("vk").jsonObject.containsKey("links"))
    }

    @Test fun `relay sends only the join code and ignores legacy captcha settings`() {
        val profile = parse(link("provider" to "vk", "vk" to "https://example.com/call/join/test_code?value=synthetic", "transport" to "tcp",
            "mcap" to true, "wg" to tunnel.replace("MTU = 1400", "MTU = 1400\nJc = 3")))
        val json = Json.parseToJsonElement(profile.coreConfig).jsonObject
        val vk = json.getValue("vk").jsonObject
        assertEquals(FreeTurnMode.RELAY, profile.mode)
        assertEquals(JsonPrimitive("awg"), json.getValue("tunnel").jsonObject["mode"])
        assertEquals(listOf(JsonPrimitive("test_code")), vk.getValue("links").jsonArray)
        assertNull(vk["manualCaptcha"])
        assertNull(vk["autoCaptcha"])
        assertFalse(profile.coreConfig.contains("example.com/call/"))
    }

    @Test fun `mixed import keeps order and reports unsupported FreeTurn inputs`() {
        val relay = link("provider" to "vk")
        val content = "\uFEFFtt://synthetic\r\nfreeturn://!,${link()},$relay\nhttps://example.com/call/join/test_code\nvless://00000000-0000-4000-8000-000000000001@example.com:443"
        val report = LinkParser.parseWithReport(content)
        assertEquals(listOf(Engine.TRUSTTUNNEL, Engine.FREETURN, Engine.FREETURN, Engine.MIHOMO), report.profiles.map { it.engine })
        assertEquals(listOf(FreeTurnImportError.FORMAT, FreeTurnImportError.MISSING), report.freeTurnErrors)
        assertEquals("", report.profiles[1].label)
        assertEquals("", report.profiles[2].label)
        assertNotNull(LinkParser.detect(relay))
    }

    @Test fun `damaged profiles give typed reasons without retaining the source`() {
        assertError(FreeTurnImportError.FORMAT, "freeturn://!")
        assertError(FreeTurnImportError.FORMAT, encoded(byteArrayOf(0xc3.toByte(), 0x28)))
        assertError(FreeTurnImportError.FORMAT, encoded("{broken".toByteArray()))
        assertError(FreeTurnImportError.VERSION, link("v" to 2))
        assertError(FreeTurnImportError.MISSING, link("peer" to ""))
        assertError(FreeTurnImportError.TUNNEL, link("wg" to "[Interface]"))
        assertError(FreeTurnImportError.OPTION, link("mode" to "tcp"))
        assertError(FreeTurnImportError.OPTION, link("listen" to "example.com:65535"))
        assertError(FreeTurnImportError.OPTION, link("provider" to "vk", "wg" to null, "mode" to "tcp"))
        assertError(FreeTurnImportError.OPTION, link("subUrl" to "https://example.com/sub"))
        assertError(FreeTurnImportError.VALUE, link("provider" to "vk", "vk" to "https://example.com/not-a-call"))
        assertError(FreeTurnImportError.VALUE, link("n" to "1"))
    }

    @Test fun `checks minimum and maximum ports and payload size`() {
        parse(link("peer" to "example.com:1"))
        parse(link("peer" to "example.com:65535"))
        assertError(FreeTurnImportError.VALUE, link("peer" to "example.com:0"))
        assertError(FreeTurnImportError.VALUE, link("peer" to "example.com:65536"))
        assertError(FreeTurnImportError.VALUE, link("peer" to "2001:db8::1:65535"))
        assertError(FreeTurnImportError.FORMAT, "freeturn://" + "a".repeat(256 * 1024 + 1))
    }

    @Test fun `only missing keepalive is filled for tunnel startup`() {
        val withoutKeepalive = tunnel.substringBefore("\nPersistentKeepalive")
        val profile = parse(link("wg" to withoutKeepalive))
        assertTrue(profile.wireGuard.contains("PersistentKeepalive = 15"))
        val disabled = "$withoutKeepalive\nPersistentKeepalive = off"
        assertEquals(disabled, parse(link("wg" to disabled)).wireGuard)
    }

    @Test fun `both release ARM ABIs use the same availability policy as debug`() {
        assertNull(freeTurnUnavailable("arm64-v8a"))
        assertNull(freeTurnUnavailable("armeabi-v7a"))
        assertEquals(FreeTurnError.ABI, freeTurnUnavailable("x86_64"))
        assertEquals(FreeTurnError.ABI, freeTurnUnavailable(null))
    }

    @Test fun `relay drafts only request missing fields and completion is revalidated`() {
        val missingCall = FreeTurnLinkParser.parse(link("provider" to "vk")) as FreeTurnImport.RelayDraft
        assertTrue(missingCall.needsCall)
        assertFalse(missingCall.needsTunnel)
        val missingTunnel = FreeTurnLinkParser.parse(link("provider" to "vk", "vk" to "test_code", "wg" to null))
            as FreeTurnImport.RelayDraft
        assertFalse(missingTunnel.needsCall)
        assertTrue(missingTunnel.needsTunnel)
        val missingBoth = FreeTurnLinkParser.parse(link("provider" to "vk", "wg" to null)) as FreeTurnImport.RelayDraft
        assertTrue(missingBoth.needsCall)
        assertTrue(missingBoth.needsTunnel)
        assertEquals(FreeTurnImport.Invalid(FreeTurnImportError.TUNNEL), FreeTurnLinkParser.complete(missingBoth, "test_code", "[Interface]"))
        assertEquals(FreeTurnImport.Invalid(FreeTurnImportError.VALUE), FreeTurnLinkParser.complete(missingCall, "http://example.com/call/join/test_code", ""))
        val filled = FreeTurnLinkParser.complete(missingBoth, "test_code", tunnel) as FreeTurnImport.Valid
        assertEquals(filled.profile.coreConfig, parse(filled.link).coreConfig)
        assertEquals(filled.profile.coreConfig, parse(link("provider" to "vk", "vk" to "test_code")).coreConfig)
        assertEquals(filled.profile.coreConfig, (FreeTurnLinkParser.complete(missingTunnel, "ignored", tunnel) as FreeTurnImport.Valid).profile.coreConfig)
        assertEquals(filled.profile.coreConfig, (FreeTurnLinkParser.complete(missingCall, "test_code", "ignored") as FreeTurnImport.Valid).profile.coreConfig)
        assertError(FreeTurnImportError.MISSING, link("wg" to null))
        assertError(FreeTurnImportError.MISSING, link("provider" to "vk", "peer" to null))
    }

    @Test fun `service ticket is single use expiring and never carries the profile label`() {
        var now = 100L
        val tickets = FreeTurnProfileTickets { now }
        val source = ServerProfile(Engine.FREETURN, link(), "sensitive-test-label")
        val first = tickets.issue(source)
        assertFalse(first.contains(source.rawLink))
        assertEquals("FreeTurn", tickets.take(first)?.label)
        assertNull(tickets.take(first))
        val second = tickets.issue(source)
        now += FreeTurnProfileTickets.TTL_MILLIS
        assertNull(tickets.take(second))
        val discarded = tickets.issue(source)
        tickets.discard(discarded)
        assertNull(tickets.take(discarded))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `an incomplete Relay ticket cannot stop the active tunnel`() = runTest {
        var stops = 0
        val active = object : PreparedVpnSession {
            override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) = Unit
            override suspend fun disconnect(id: Long): StopResult {
                stops++
                return StopResult.RELEASED
            }
        }
        val controller = SessionController(backgroundScope, { candidate ->
            if (candidate.engine == Engine.FREETURN) requireFreeTurnProfile(candidate.rawLink)
            active
        })
        val owner = controller.attach()
        controller.connect(owner, ServerProfile(Engine.AMNEZIA_WG, "synthetic", "Active"))
        runCurrent()
        controller.connect(owner, ServerProfile(Engine.FREETURN, link("provider" to "vk", "wg" to null), "Relay"))
        runCurrent()
        assertEquals(0, stops)
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
        assertNotNull(owner.state.value.error)
    }

    private fun assertError(error: FreeTurnImportError, input: String) {
        assertEquals(FreeTurnImport.Invalid(error), FreeTurnLinkParser.parse(input))
    }

    private fun parse(input: String) = (FreeTurnLinkParser.parse(input) as FreeTurnImport.Valid).profile

    private fun link(vararg fields: Pair<String, Any?>): String {
        val values = fields.toMap()
        val json = buildJsonObject {
            for ((key, value) in mapOf("v" to 1, "peer" to "192.0.2.10:51820", "provider" to "direct", "wg" to tunnel) + values) {
                when (value) {
                    is Int -> put(key, value)
                    is Boolean -> put(key, value)
                    null -> Unit
                    else -> put(key, value.toString())
                }
            }
        }
        return encoded(json.toString().toByteArray())
    }

    private fun encoded(bytes: ByteArray) = "freeturn://" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
