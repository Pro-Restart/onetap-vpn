package com.onetapvpn.routing

import org.junit.Assert.*
import org.junit.Test

class AdvancedRoutingTest {
    @Test fun validatesDnsAndSources() {
        val defaults = RoutingOptions()
        val remote = requireNotNull(defaults.withDns(false, DnsType.DoH, "https://dns.example.com"))
        assertEquals("https://dns.example.com/dns-query", remote.remoteDns)
        assertEquals("1.1.1.1", remote.withDns(true, DnsType.UDP, "1.1.1.1")?.localDns)
        assertNull(defaults.withDns(true, DnsType.UDP, "256.0.0.1"))
        assertNull(defaults.withSource(RuleSource.GEOIP, "file:///test"))
        val custom = requireNotNull(defaults.withSource(RuleSource.GEOSITE, "https://example.com/mrs"))
        assertEquals("https://example.com/mrs/epicgames.mrs", RoscomRuleSets.url("epic-games", custom))
    }

    @Test fun movesDomainsAndCategories() {
        val sites = requireNotNull(SiteBypassSettings().setDomain("https://ozonusercontent.com/", RouteTarget.BLOCK))
            .setCategory("github", RouteTarget.DIRECT)
        val rules = RoscomRuleSets.rules(sites, setOf("github", "category-ru"))
        assertTrue(rules.indexOf("DOMAIN-SUFFIX,ozonusercontent.com,REJECT") in 0 until
            rules.indexOf("RULE-SET,category-ru,DIRECT"))
        assertTrue("RULE-SET,github,DIRECT" in rules)
        assertFalse("RULE-SET,github,PROXY" in rules)
        assertTrue("DOMAIN-SUFFIX,wbbasket.ru,DIRECT" in rules)
    }

    @Test fun choosesWhenIpRulesMayResolveDomains() {
        fun rules(strategy: DomainStrategy): List<String> = RoscomRuleSets.rules(
            SiteBypassSettings(routing = RoutingOptions(strategy = strategy)), setOf("direct-ips")
        )
        assertTrue(rules(DomainStrategy.AsIs).contains("RULE-SET,direct-ips,DIRECT,no-resolve"))
        val ifNeeded = rules(DomainStrategy.IPIfNonMatch)
        assertTrue(ifNeeded.indexOf("RULE-SET,direct-ips,DIRECT") > ifNeeded.indexOf("DOMAIN-SUFFIX,ru,DIRECT"))
        assertEquals("RULE-SET,direct-ips,DIRECT", rules(DomainStrategy.IPOnDemand).first())
    }
}
