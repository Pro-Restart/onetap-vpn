package com.onetapvpn.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileDisplayNameTest {
    @Test fun keepsNamesFromSubscriptions() {
        assertEquals("🇫🇮 Финляндия Helsinki", profileDisplayName("🇫🇮 Финляндия Helsinki"))
        assertEquals("🇫🇮  Финляндия-Hysteria2-Mobilka(RUS)", profileDisplayName(" 🇫🇮  Финляндия-Hysteria2-Mobilka(RUS) "))
        assertEquals("🇫🇮 Хельсинки (Дом)", profileDisplayName("🇫🇮 Хельсинки\r\n(Дом)"))
        assertEquals("Стокгольм (Дом)", profileDisplayName("Стокгольм (Дом)"))
        assertEquals("Tokyo 2", profileDisplayName("Tokyo 2"))
    }

    @Test fun onlyBlankAndHashOnlyLabelsAreMissing() {
        assertEquals("Mihomo · VLESS 3", profileDisplayName("Mihomo · VLESS 3"))
        assertEquals("TrustTunnel", profileDisplayName("TrustTunnel"))
        assertEquals("Oslo-adc9", profileDisplayName("Oslo-adc9"))
        assertEquals("2026", profileDisplayName("2026"))
        assertNull(profileDisplayName("adc9"))
        assertNull(profileDisplayName("00000000-0000-4000-8000-000000000001"))
        assertNull(profileDisplayName(" \t "))
    }
}
