package com.onetapvpn.engine

import com.adguard.trusttunnel.VpnServiceConfig
import com.akuleshov7.ktoml.TomlInputConfig
import com.akuleshov7.ktoml.parsers.TomlParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal val syntheticTrustTunnelEndpoint = """
    [endpoint]
    hostname = "tunnel.example.invalid"
    addresses = ["192.0.2.10:443", "[2001:db8::10]:443"]
    username = "test-user"
    password = "test-password"
    upstream_protocol = "http2"
""".trimIndent()

class TrustTunnelConfigTest {
    private val existingTun = """
        [listener.tun]
        included_routes = ["192.0.2.0/24"]
        excluded_routes = []
        mtu_size = 1400
    """.trimIndent()

    @Test fun mergesRouteExclusionsWithoutChangingOtherConfiguration() {
        val base = (buildTrustTunnelConfig(syntheticTrustTunnelEndpoint) as TrustTunnelConfigResult.Ready).toml
        val routes = listOf("192.0.2.0/24", "2001:db8::/32", "10.0.0.0/8")
        val merged = addTrustTunnelRouteExclusions(base, routes)
        val before = checkNotNull(VpnServiceConfig.parseToml(base))
        val after = checkNotNull(VpnServiceConfig.parseToml(merged))
        assertEquals((before.listener.tun.excludedRoutes + routes).distinct(), after.listener.tun.excludedRoutes)
        assertEquals(before.listener.tun.includedRoutes, after.listener.tun.includedRoutes)
        assertEquals(before.listener.tun.mtuSize, after.listener.tun.mtuSize)
        val parser = TomlParser(TomlInputConfig())
        assertEquals(
            parser.parseString(base).children.single { it.name == "endpoint" }.prettyStr(),
            parser.parseString(merged).children.single { it.name == "endpoint" }.prettyStr()
        )
        assertEquals(merged, addTrustTunnelRouteExclusions(merged, routes))
        assertEquals(base, addTrustTunnelRouteExclusions(base, emptyList()))
    }

    @Test
    fun addsDefaultsAndPreservesEndpointValues() {
        val completed = readyConfig(syntheticTrustTunnelEndpoint)
        val parsed = checkNotNull(VpnServiceConfig.parseToml(completed))
        assertEquals(listOf("0.0.0.0/0", "2000::/3"), parsed.listener.tun.includedRoutes)
        assertEquals(listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"), parsed.listener.tun.excludedRoutes)
        assertEquals(1350L, parsed.listener.tun.mtuSize)
        assertEquals(emptyList<String>(), parsed.endpoint.dnsUpstreams)
        assertEquals(1, completed.lineSequence().count { it == "[listener.tun]" })
        val parser = TomlParser(TomlInputConfig())
        val expectedEndpoint = parser.parseString(syntheticTrustTunnelEndpoint).children.single()
        val actualEndpoint = parser.parseString(completed).children.single { it.name == "endpoint" }
        assertEquals(expectedEndpoint.prettyStr(), actualEndpoint.prettyStr())
        assertTrue(completed.startsWith("vpn_mode = \"general\"\n"))
        assertFalse("dns_upstreams" in completed)
    }

    @Test
    fun preservesExistingModeAndTunByteForByte() {
        val input = "vpn_mode = 'selective'\n$syntheticTrustTunnelEndpoint\n$existingTun"
        val completed = readyConfig(input)
        assertEquals(input, completed)
        val parsed = checkNotNull(VpnServiceConfig.parseToml(completed))
        assertEquals(1400L, parsed.listener.tun.mtuSize)
        assertEquals(listOf("192.0.2.0/24"), parsed.listener.tun.includedRoutes)
        assertEquals(1, completed.lineSequence().count { it == "[listener.tun]" })
    }

    @Test
    fun addsOnlyTheMissingModeOrTun() {
        val withoutMode = "$syntheticTrustTunnelEndpoint\n$existingTun"
        assertEquals("vpn_mode = \"general\"\n$withoutMode", readyConfig(withoutMode))
        val completed = readyConfig("vpn_mode = 'selective'\n$syntheticTrustTunnelEndpoint")
        assertTrue(completed.startsWith("vpn_mode = 'selective'\n"))
        assertEquals(1, completed.lineSequence().count { it.startsWith("vpn_mode") })
        assertEquals(1350L, checkNotNull(VpnServiceConfig.parseToml(completed)).listener.tun.mtuSize)
    }

    @Test
    fun preservesExplicitDnsIncludingEmptyList() {
        val upstream = "tls://dns.example.invalid"
        val configured = readyConfig("$syntheticTrustTunnelEndpoint\ndns_upstreams = [\"$upstream\"]")
        assertEquals(listOf(upstream), checkNotNull(VpnServiceConfig.parseToml(configured)).endpoint.dnsUpstreams)
        val empty = readyConfig("$syntheticTrustTunnelEndpoint\ndns_upstreams = [] # explicit")
        assertTrue("dns_upstreams = [] # explicit" in empty)
        assertEquals(emptyList<String>(), checkNotNull(VpnServiceConfig.parseToml(empty)).endpoint.dnsUpstreams)
    }

    @Test
    fun rejectsEmptyAndMalformedInput() {
        assertEquals(TrustTunnelConfigResult.Invalid.EMPTY, buildTrustTunnelConfig(""))
        assertEquals(TrustTunnelConfigResult.Invalid.EMPTY, buildTrustTunnelConfig(" \r\n\t"))
        assertEquals(
            TrustTunnelConfigResult.Invalid.MALFORMED_TOML,
            buildTrustTunnelConfig("$syntheticTrustTunnelEndpoint\naddresses = [\"192.0.2.30:443\"")
        )
    }

    @Test
    fun rejectsIncompleteOrConflictingConfiguration() {
        val invalid = listOf(
            syntheticTrustTunnelEndpoint.lineSequence().filterNot { it.startsWith("password =") }.joinToString("\n"),
            "$syntheticTrustTunnelEndpoint\n[listener.tun]\nmtu_size = 1350",
            "$syntheticTrustTunnelEndpoint\n$existingTun\n[listener.tun]",
            "$syntheticTrustTunnelEndpoint\n$existingTun\n[listener.socks]\naddress = '192.0.2.1:1080'",
            "$syntheticTrustTunnelEndpoint\npassword = 'duplicate'",
            "listener = 'bad'\n$syntheticTrustTunnelEndpoint",
            "listener = {}\n$syntheticTrustTunnelEndpoint",
            "listener = { tun = { included_routes = [], excluded_routes = [], mtu_size = 1400 } }\n" +
                "$syntheticTrustTunnelEndpoint\n[listener.tun]",
            "vpn_mode = 7\n$syntheticTrustTunnelEndpoint",
            "$syntheticTrustTunnelEndpoint\ndns_upstreams = [4]",
            syntheticTrustTunnelEndpoint.replace("\"http2\"", "\"invalid\"")
        )
        invalid.forEachIndexed { index, input ->
            assertTrue("Invalid fixture $index", buildTrustTunnelConfig(input) is TrustTunnelConfigResult.Invalid)
        }
    }

    @Test
    fun addsTunToAnExistingOpenListenerTable() {
        val input = "\n[listener]\n# Reserved for settings\n$syntheticTrustTunnelEndpoint"
        val completed = readyConfig(input)
        assertTrue(input in completed)
        assertEquals(1350L, checkNotNull(VpnServiceConfig.parseToml(completed)).listener.tun.mtuSize)
    }

    @Test
    fun preservesDottedAndInlineTunTables() {
        val fields = "included_routes = ['192.0.2.0/24'], excluded_routes = [], mtu_size = 1400"
        val inline = "listener = { tun = { $fields } }\n$syntheticTrustTunnelEndpoint"
        val dotted = """
            listener.tun.included_routes = ["192.0.2.0/24"]
            listener.tun.excluded_routes = []
            listener.tun.mtu_size = 1400
            $syntheticTrustTunnelEndpoint
        """.trimIndent()

        for (input in listOf(inline, dotted)) {
            val completed = readyConfig(input)
            assertEquals("vpn_mode = \"general\"\n$input", completed)
            assertEquals(1400L, checkNotNull(VpnServiceConfig.parseToml(completed)).listener.tun.mtuSize)
        }
    }

    @Test
    fun ignoresTableMarkersInsideCommentsAndMultilineValues() {
        val extension = """
            # [listener.tun]
            certificate = '''
            [listener.tun]
            [listener.tun]
            '''
        """.trimIndent()
        val input = "$syntheticTrustTunnelEndpoint\n$extension"
        val completed = readyConfig(input)
        assertTrue(input in completed)
        assertEquals(1350L, checkNotNull(VpnServiceConfig.parseToml(completed)).listener.tun.mtuSize)
    }

    private fun readyConfig(input: String): String =
        (buildTrustTunnelConfig(input) as TrustTunnelConfigResult.Ready).toml
}
