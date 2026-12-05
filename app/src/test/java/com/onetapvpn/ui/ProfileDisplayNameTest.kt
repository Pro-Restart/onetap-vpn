package com.onetapvpn.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileDisplayNameTest {
    @Test fun keepsNamesFromSubscriptions() {
        assertEquals("🇫🇮 Финляндия Helsinki", profileDisplayName("🇫🇮 Финляндия Helsinki"))
    }

    @Test fun replacesGeneratedLabelsIncludingPreviouslySavedProfiles() {
        assertEquals("Сервер 3", profileDisplayName("Mihomo · VLESS 3"))
        assertEquals("Сервер 2", profileDisplayName("Mihomo · Hysteria2 2"))
        assertEquals("Сервер 4", profileDisplayName("Mihomo · Mieru 4"))
        assertEquals("Сервер 13ab", profileDisplayName("TRUSTTUNNEL · 13ab"))
        assertEquals(BYPASS_LABEL, profileDisplayName("FreeTurn Direct"))
        assertEquals("$BYPASS_LABEL · требуется настройка", profileDisplayName("FreeTurn Relay · требуется настройка"))
    }
}
