package com.onetapvpn.engine

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnImportError
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.parser.LinkParser
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeTurnProfileTest {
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

    @Test fun `relay sends only the join code and uses manual verification`() {
        val profile = parse(link("provider" to "vk", "vk" to "https://example.com/call/join/test_code?value=synthetic", "transport" to "tcp",
            "wg" to tunnel.replace("MTU = 1400", "MTU = 1400\nJc = 3")))
        val json = Json.parseToJsonElement(profile.coreConfig).jsonObject
        val vk = json.getValue("vk").jsonObject
        assertEquals(FreeTurnMode.RELAY, profile.mode)
        assertEquals(JsonPrimitive("awg"), json.getValue("tunnel").jsonObject["mode"])
        assertEquals(listOf(JsonPrimitive("test_code")), vk.getValue("links").jsonArray)
        assertEquals(JsonPrimitive(true), vk["manualCaptcha"])
        assertEquals(JsonPrimitive(false), vk["autoCaptcha"])
        assertFalse(profile.coreConfig.contains("example.com/call/"))
    }

    @Test fun `mixed import keeps order and reports unsupported FreeTurn inputs`() {
        val content = "\uFEFFtt://synthetic\r\nfreeturn://!,${link()}\nhttps://example.com/call/join/test_code\nvless://00000000-0000-4000-8000-000000000001@proxy.example.invalid:443"
        val report = LinkParser.parseWithReport(content)
        assertEquals(listOf(Engine.TRUSTTUNNEL, Engine.FREETURN, Engine.MIHOMO), report.profiles.map { it.engine })
        assertEquals(listOf(FreeTurnImportError.FORMAT, FreeTurnImportError.MISSING), report.freeTurnErrors)
        assertEquals("FreeTurn Direct", report.profiles[1].label)
    }

    @Test fun `damaged profiles give typed reasons without retaining the source`() {
        assertError(FreeTurnImportError.FORMAT, "freeturn://!")
        assertError(FreeTurnImportError.FORMAT, encoded(byteArrayOf(0xc3.toByte(), 0x28)))
        assertError(FreeTurnImportError.FORMAT, encoded("{broken".toByteArray()))
        assertError(FreeTurnImportError.VERSION, link("v" to 2))
        assertError(FreeTurnImportError.MISSING, link("peer" to ""))
        assertError(FreeTurnImportError.MISSING, link("provider" to "vk"))
        assertError(FreeTurnImportError.TUNNEL, link("wg" to "[Interface]"))
        assertError(FreeTurnImportError.OPTION, link("mode" to "tcp"))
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

    @Test fun `only Direct on ARM starts in debug with this archive`() {
        assertNull(freeTurnUnavailable(FreeTurnMode.DIRECT, "arm64-v8a", debug = true))
        assertNull(freeTurnUnavailable(FreeTurnMode.DIRECT, "armeabi-v7a", debug = true))
        assertEquals(FreeTurnError.ABI, freeTurnUnavailable(FreeTurnMode.DIRECT, "x86_64", debug = true))
        assertEquals(FreeTurnError.RELAY_UNVERIFIED, freeTurnUnavailable(FreeTurnMode.RELAY, "arm64-v8a", debug = true))
        assertEquals(FreeTurnError.RELEASE_UNVERIFIED, freeTurnUnavailable(FreeTurnMode.DIRECT, "arm64-v8a", debug = false))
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

    private fun assertError(error: FreeTurnImportError, input: String) {
        assertEquals(FreeTurnImport.Invalid(error), FreeTurnLinkParser.parse(input))
    }

    private fun parse(input: String) = (FreeTurnLinkParser.parse(input) as FreeTurnImport.Valid).profile

    private fun link(vararg fields: Pair<String, Any>): String {
        val values = fields.toMap()
        val json = buildJsonObject {
            for ((key, value) in mapOf("v" to 1, "peer" to "192.0.2.10:51820", "provider" to "direct", "wg" to tunnel) + values) {
                if (value is Int) put(key, value) else put(key, value.toString())
            }
        }
        return encoded(json.toString().toByteArray())
    }

    private fun encoded(bytes: ByteArray) = "freeturn://" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
