package com.onetapvpn.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileDisplayNameTest {
    @Test fun keepsNamesFromSubscriptions() {
        assertEquals("🇫🇮 Финляндия Helsinki", profileDisplayName("🇫🇮 Финляндия Helsinki"))
        assertEquals("🇫🇮 Финляндия", profileDisplayName(" 🇫🇮  Финляндия-Hysteria2-Mobilka(RUS) "))
        assertEquals("🇫🇮 Хельсинки", profileDisplayName("\u200B🇫🇮 Хельсинки\r\n · [id:adc9]"))
        assertEquals("Стокгольм (Дом)", profileDisplayName("Стокгольм (Дом)"))
        assertEquals("Tokyo 2", profileDisplayName("Tokyo 2"))
    }

    @Test fun replacesGeneratedLabelsIncludingPreviouslySavedProfiles() {
        assertEquals("Сервер 3", profileDisplayName("Mihomo · VLESS 3"))
        assertEquals("Сервер 2", profileDisplayName("Mihomo · Hysteria2 2"))
        assertEquals("Сервер 4", profileDisplayName("Mihomo · Mieru 4"))
        assertEquals(TRUST_TUNNEL_LABEL, profileDisplayName("TRUSTTUNNEL · 13ab"))
        assertEquals(FAST_WIREGUARD_LABEL, profileDisplayName("FreeTurn Direct"))
        assertEquals(BYPASS_LABEL, profileDisplayName("FreeTurn Relay · требуется настройка"))
    }
}
