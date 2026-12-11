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
        assertEquals("Sample", catalogDisplayName(entry.copy(freeTurnMode = FreeTurnMode.DIRECT)))
        assertEquals("Sample", catalogDisplayName(entry.copy(freeTurnMode = FreeTurnMode.RELAY)))
        assertEquals("WireGuard · Самый быстрый", freeTurnModeLabel(entry.copy(freeTurnMode = FreeTurnMode.DIRECT)))
        assertEquals("Обход белых", freeTurnModeLabel(entry.copy(freeTurnMode = FreeTurnMode.RELAY)))
        assertEquals("Обход белых", ProfileCategory.BYPASS.title)
        assertTrue(ProfileCategory.BYPASS.description.contains("белых списков"))
    }

    @Test fun unnamedProfilesUseTheirCatalogPosition() {
        val first = CatalogProfile(UUID.randomUUID(), ServerProfile(Engine.MIHOMO, "", "🇫🇷 Франция-Hysteria2"))
        val second = CatalogProfile(UUID.randomUUID(), ServerProfile(Engine.MIHOMO, "", "adc9"))
        val third = CatalogProfile(UUID.randomUUID(), ServerProfile(Engine.MIHOMO, "", ""))
        val profiles = listOf(first, second, third)
        assertEquals(listOf("🇫🇷 Франция-Hysteria2", "Сервер 2", "Сервер 3"),
            profiles.map { catalogDisplayName(it, profiles) })
    }

    @Test fun trustTunnelTechnicalNamesBecomeReadableAndExplicitNamesStayIntact() {
        fun entry(label: String) = CatalogProfile(UUID.randomUUID(), ServerProfile(Engine.TRUSTTUNNEL, "", label))
        val first = entry("adc9")
        val second = entry("TRUSTTUNNEL · 15af")
        val named = entry("Финляндия · Дом")
        val profiles = listOf(first, second, named)
        assertEquals("TrustTunnel · Основной", catalogDisplayName(first, profiles))
        assertEquals("TrustTunnel · Основной 2", catalogDisplayName(second, profiles))
        assertEquals("TrustTunnel · Основной", catalogDisplayName(entry("")))
        assertEquals(named.profile.label, catalogDisplayName(named, profiles))
    }

    @Test fun helpCoversCurrentAndFutureProtocolsAndUnknownTypes() {
        val known = mapOf(
            "WireGuard" to "WireGuard", "vless" to "VLESS", "hy2" to "Hysteria2",
            "mieru" to "Mieru", "trusttunnel" to "TrustTunnel", "trojan" to "Trojan",
            "ss" to "Shadowsocks", "tuic" to "TUIC", "anytls" to "AnyTLS",
            "ssh" to "SSH", "naiveproxy" to "NaiveProxy"
        )
        for ((key, title) in known) {
            assertEquals(title, protocolCategoryForType(key).title)
        }
        assertEquals(ProfileCategory.OTHER, protocolCategoryForType("future"))
        assertEquals(ProfileCategory.OTHER, protocolCategoryForType(null))
        assertTrue(ProfileCategory.entries.all { it.description.isNotBlank() })
    }
}
