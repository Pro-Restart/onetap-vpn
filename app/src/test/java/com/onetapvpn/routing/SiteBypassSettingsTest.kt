package com.onetapvpn.routing

import org.junit.Assert.*
import org.junit.Test

class SiteBypassSettingsTest {
    @Test fun normalizesUrlsAndInternationalNames() {
        assertEquals("example.com", normalizeBypassDomain(" HTTPS://Example.COM:443/path?q=1 "))
        assertEquals("xn--e1afmkfd.xn--p1ai", normalizeBypassDomain("пример.рф"))
        for (input in listOf("https://account@example.com", "127.0.0.1", "ftp://example.com", "*.example.com")) {
            assertNull(input, normalizeBypassDomain(input))
        }
    }

    @Test fun addsAndRemovesACustomDomainIndependentlyOfAutomaticRules() {
        val settings = SiteBypassSettings(automatic = false)
        val added = requireNotNull(settings.withDomain("https://example.com/path"))
        assertEquals(setOf("example.com"), added.customDomains)
        assertEquals(added, added.withDomain("EXAMPLE.COM"))
        assertEquals(listOf("DOMAIN-SUFFIX,example.com,DIRECT", "MATCH,PROXY"), added.mihomoRules)
        assertEquals(settings, added.withoutDomain("example.com"))
        assertTrue(added.trustTunnelPrefixes.isEmpty())
    }

    @Test fun disabledChildWinsOverTheRuSuffix() {
        val settings = SiteBypassSettings().withBaseDomain("ozone.ru", false)
        val rules = settings.mihomoRules
        assertTrue(rules.indexOf("DOMAIN-SUFFIX,ozone.ru,PROXY") in 0 until rules.indexOf("DOMAIN-SUFFIX,ru,DIRECT"))
        assertTrue("DOMAIN-SUFFIX,wbstatic.net,DIRECT" in rules)
        assertTrue("DOMAIN-SUFFIX,yastatic.net,DIRECT" in rules)
        assertTrue("DOMAIN-SUFFIX,ozone.ru,DIRECT" in requireNotNull(settings.withDomain("ozone.ru")).mihomoRules)
    }
}
