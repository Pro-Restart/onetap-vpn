package com.onetapvpn.parser

import com.google.protobuf.CodedOutputStream
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

class MihomoProfilesTest {
    @Test fun cachedRoscomProvidersAreEmittedInRoutingOrder() {
        val raw = LinkParser.parse("hysteria2://synthetic@edge.example.invalid:443").single().rawLink
        val names = listOf("category-ads", "private", "category-ru", "github", "twitch", "twitch-ads", "direct-ips")
        val cached = names.associateWith { java.io.File("no_backup/roscomvpn-rules/$it.mrs") }
        val sites = com.onetapvpn.routing.SiteBypassSettings(customDomains = setOf("example.org"))
        val yaml = requireNotNull(MihomoProfiles.config(raw, sites, cached))
        val config = Load(LoadSettings.builder().build()).loadFromString(yaml) as Map<*, *>
        val providers = config["rule-providers"] as Map<*, *>
        val directIps = providers["direct-ips"] as Map<*, *>
        assertEquals("ipcidr", directIps["behavior"])
        assertEquals(86400, directIps["interval"])
        assertEquals(names.toSet(), providers.keys)
        val rules = config["rules"] as List<*>
        assertEquals("RULE-SET,category-ads,REJECT", rules.first())
        assertTrue(rules.indexOf("DOMAIN-SUFFIX,example.org,DIRECT") < rules.indexOf("RULE-SET,category-ru,DIRECT"))
        assertTrue(rules.indexOf("RULE-SET,twitch-ads,PROXY") < rules.indexOf("RULE-SET,twitch,DIRECT"))
        assertTrue(rules.indexOf("RULE-SET,direct-ips,DIRECT,no-resolve") < rules.indexOf("RULE-SET,github,PROXY"))
        assertEquals("MATCH,PROXY", rules.last())
        val fallback = Load(LoadSettings.builder().build())
            .loadFromString(requireNotNull(MihomoProfiles.config(raw, sites))) as Map<*, *>
        assertFalse("rule-providers" in fallback)
        assertTrue("DOMAIN-SUFFIX,ozon.ru,DIRECT" in (fallback["rules"] as List<*>))
    }

    @Test fun vlessRealityPreservesVisionAndHybridKeyExchange() {
        val link = "vless://00000000-0000-4000-8000-000000000001@edge.example.invalid:443" +
            "?security=reality&type=tcp&flow=xtls-rprx-vision&sni=front.example.invalid&fp=chrome" +
            "&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=0123&support-x25519mlkem768=1"
        val (config, proxy) = generated(LinkParser.parse(link).single())
        assertEquals("vless", proxy["type"])
        assertEquals("chrome", proxy["client-fingerprint"])
        assertEquals("front.example.invalid", proxy["servername"])
        assertEquals("xtls-rprx-vision", proxy["flow"])
        assertEquals(true, proxy["tls"])
        val reality = proxy["reality-opts"] as Map<*, *>
        assertEquals("0123", reality["short-id"])
        assertEquals(true, reality["support-x25519mlkem768"])
        val tun = config["tun"] as Map<*, *>
        assertEquals("gvisor", tun["stack"])
        assertEquals(false, tun["auto-route"])
        assertEquals(listOf("any:53"), tun["dns-hijack"])
        val dns = config["dns"] as Map<*, *>
        assertEquals(listOf("https://8.8.8.8/dns-query#PROXY"), dns["nameserver"])
        assertEquals(listOf("https://77.88.8.8/dns-query#DIRECT"), dns["proxy-server-nameserver"])
        val rules = config["rules"] as List<*>
        assertEquals("MATCH,PROXY", rules.last())
        for (domain in listOf("ozon.ru", "yandex.ru", "ya.ru", "ozone.ru", "wbstatic.net", "yastatic.net", "vkusercdn.net", "ru", "xn--p1ai")) {
            assertTrue("DOMAIN-SUFFIX,$domain,DIRECT" in rules.dropLast(1))
            assertEquals("https://77.88.8.8/dns-query#DIRECT", (dns["nameserver-policy"] as Map<*, *>)["+.$domain"])
        }
        assertTrue(rules.none { it.toString().startsWith("GEO") || it.toString().startsWith("RULE-SET") })
    }

    @Test fun hysteriaSalamanderKeepsEncodedCredentialsAndAlpn() {
        val link = "hysteria2://dummy%2Bauth@edge.example.invalid:8443" +
            "?obfs=salamander&obfs-password=dummy%2Cpass&sni=front.example.invalid&alpn=h3,hq"
        val report = LinkParser.parseWithReport("$link,tt://synthetic")
        assertEquals(listOf(Engine.MIHOMO, Engine.TRUSTTUNNEL), report.profiles.map { it.engine })
        val (_, proxy) = generated(report.profiles.first())
        assertEquals("hysteria2", proxy["type"])
        assertEquals(8443, proxy["port"])
        assertEquals("dummy+auth", proxy["password"])
        assertEquals("salamander", proxy["obfs"])
        assertEquals("dummy,pass", proxy["obfs-password"])
        assertEquals("front.example.invalid", proxy["sni"])
        assertEquals(listOf("h3", "hq"), proxy["alpn"])
    }

    @Test fun standardMieruExportDecodesEveryServerBinding() {
        val tcp = wire { writeInt32(1, 2660); writeEnum(2, 2) }
        val udp = wire { writeEnum(2, 1); writeString(3, "8000-8010") }
        val endpoint = wire {
            writeString(2, "edge.example.invalid")
            writeByteArray(3, tcp)
            writeByteArray(3, udp)
        }
        val profile = wire {
            writeString(1, "dummy-label")
            writeByteArray(2, wire { writeString(1, "dummy-user"); writeString(2, "dummy-pass") })
            writeByteArray(3, endpoint)
            writeByteArray(5, wire { writeEnum(1, 3) })
        }
        val encoded = Base64.getEncoder().encodeToString(wire { writeByteArray(1, profile) })
        val imported = LinkParser.parse("mieru://$encoded")
        assertEquals(2, imported.size)
        val proxies = imported.map { generated(it).second }
        assertEquals(listOf("TCP", "UDP"), proxies.map { it["transport"] })
        assertEquals(2660, proxies[0]["port"])
        assertEquals("8000-8010", proxies[1]["port-range"])
        assertEquals("dummy-user", proxies[1]["username"])
        assertEquals("dummy-pass", proxies[1]["password"])
        assertEquals("MULTIPLEXING_MIDDLE", proxies[1]["multiplexing"])
        assertFalse(imported.first().label.contains("dummy-label"))
    }

    @Test fun importsMieruFromYamlAndIgnoresDocumentSettings() {
        val report = LinkParser.parseWithReport("""
            log-level: debug
            external-controller: 0.0.0.0:9090
            proxies:
              - {name: dummy-label, type: mieru, server: edge.example.invalid, port-range: 8000-8010,
                 transport: UDP, username: dummy-user, password: dummy-pass, multiplexing: MULTIPLEXING_LOW}
              - {type: mieru, server: invalid.example.invalid, username: missing-password}
              - {type: socks5, server: unsupported.example.invalid, port: 1080}
        """.trimIndent())
        assertEquals(2, report.mihomoRejected)
        val (config, proxy) = generated(report.profiles.single())
        assertEquals("mieru", proxy["type"])
        assertEquals("8000-8010", proxy["port-range"])
        assertEquals("dummy-user", proxy["username"])
        assertEquals("dummy-pass", proxy["password"])
        assertEquals("MULTIPLEXING_LOW", proxy["multiplexing"])
        assertFalse(config.containsKey("external-controller"))
        assertEquals("silent", config["log-level"])
    }

    @Test fun subscriptionKeepsYamlNamesAndFallsBackForBlankOrMissingNames() {
        val yaml = """
            proxies:
              - {name: "🇫🇮 Финляндия-Xray_in", type: vless, server: example.com, port: 443, uuid: 00000000-0000-4000-8000-000000000001}
              - {name: '   ', type: hysteria2, server: example.net, port: 443, password: synthetic}
              - {type: hysteria2, server: example.org, port: 8443, password: synthetic}
        """.trimIndent()
        val profiles = decodeSubscription(yaml.toByteArray()).profiles
        assertEquals(listOf("🇫🇮 Финляндия-Xray_in", "Mihomo · Hysteria2 2", "Mihomo · Hysteria2 3"), profiles.map { it.label })
        assertEquals("onetap", generated(profiles.first()).second["name"])
    }

    @Test fun malformedSourcesHaveOnlyARejectionCount() {
        val report = LinkParser.parseWithReport("mieru://!dummy-secret\nvless://invalid\nvmess://ignored")
        assertTrue(report.profiles.isEmpty())
        assertEquals(3, report.mihomoRejected)
        assertFalse(report.toString().contains("dummy-secret"))
    }

    private fun generated(profile: ServerProfile): Pair<Map<*, *>, Map<*, *>> {
        assertEquals(Engine.MIHOMO, profile.engine)
        val yaml = checkNotNull(MihomoProfiles.config(profile.rawLink))
        val root = Load(LoadSettings.builder().build()).loadFromString(yaml) as Map<*, *>
        return root to ((root["proxies"] as List<*>).single() as Map<*, *>)
    }

    private fun wire(write: CodedOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().apply {
        CodedOutputStream.newInstance(this).apply(write).flush()
    }.toByteArray()
}
