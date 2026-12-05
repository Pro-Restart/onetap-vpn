package com.onetapvpn.ui

import com.onetapvpn.engine.trustTunnelProbeEndpoints
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.profiles.CatalogProfile
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class ProfileCategoriesTest {
    @Test fun trustTunnelProbeReadsAddressesFromTomlAndKeepsExplicitPorts() {
        val endpoints = trustTunnelProbeEndpoints("""
            [[something_else]]
            addresses = ["other.example.com:443"]

            [endpoint]
            upstream_protocol = "http3"
            addresses = [
                "bad.example.com",
                "relay.example.com:8443",
                '[2001:db8::1]:9443',
            ]
        """.trimIndent())
        assertEquals(listOf("relay.example.com" to 8443, "2001:db8::1" to 9443),
            endpoints.map { it.hostString to it.port })
    }

    @Test fun helpMatchesTheIndividualProfileVariant() {
        val entry = CatalogProfile(UUID.randomUUID(), ServerProfile(Engine.FREETURN, "", "Sample"))
        assertEquals(ProfileCategory.BYPASS, profileCategory(entry.copy(freeTurnMode = FreeTurnMode.RELAY)))
        assertEquals(ProfileCategory.WIREGUARD, profileCategory(entry.copy(freeTurnMode = FreeTurnMode.DIRECT)))
        assertTrue(ProfileCategory.WIREGUARD.description.contains("Вход в VK не нужен"))
        assertTrue(ProfileCategory.BYPASS.description.contains("звонок VK"))
        assertEquals("Sample", catalogDisplayName(entry))
        assertEquals(setOf("WireGuard", "Обход белых списков", "VLESS", "Hysteria2", "Mieru", "TrustTunnel"),
            ProfileCategory.entries.map { it.title }.toSet())
    }
}
