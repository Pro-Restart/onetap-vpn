package com.onetapvpn.parser

import com.onetapvpn.engine.SingboxConfig
import com.onetapvpn.engine.buildSingboxConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxImportTest {
    private val keyBytes = byteArrayOf(0xfb.toByte(), 0xff.toByte(), 0xf6.toByte()) + ByteArray(29) { 7 }
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(keyBytes)
    private val vless = "vless://text%2Bid@example.com:443?security=reality&pbk=$key" +
        "&sid=01ab&sni=example.net&fp=firefox&flow=xtls-rprx-vision&type=tcp&spx=%2Fdemo" +
        "&support-x25519mlkem768=true&future=1#One%20+"
    private val hysteria = "hysteria2://demo%3Apass@[2001:db8::1]?obfs=salamander" +
        "&obfs-password=synthetic%2Btest&alpn=h3,hq&sni=example.org#Two"

    @Test fun realityAcceptsXrayCompatibilityParametersWithoutWarningsOrConfigChanges() {
        val result = valid(vless)
        assertEquals("One +", result.label)
        assertEquals("/demo", result.spiderX)
        assertTrue(result.warnings.isEmpty())
        val json = result.outbound
        val tls = json.getValue("tls").jsonObject
        assertEquals("text+id", json.getValue("uuid").jsonPrimitive.content)
        assertEquals("xtls-rprx-vision", json.getValue("flow").jsonPrimitive.content)
        assertEquals("firefox", tls.getValue("utls").jsonObject.getValue("fingerprint").jsonPrimitive.content)
        assertEquals("example.net", tls.getValue("server_name").jsonPrimitive.content)
        assertEquals(key, tls.getValue("reality").jsonObject.getValue("public_key").jsonPrimitive.content)
        assertEquals("01ab", tls.getValue("reality").jsonObject.getValue("short_id").jsonPrimitive.content)
        assertFalse(json.containsKey("future"))
        val withoutExtras = vless.replace("&spx=%2Fdemo&support-x25519mlkem768=true", "")
        assertEquals(valid(withoutExtras).outbound, json)
        assertTrue(decodeSubscription(vless.toByteArray()).singboxWarnings.isEmpty())
    }

    @Test fun vlessTransportOptionsAndKnownInvalidModesAreChecked() {
        val ws = valid("vless://demo@example.com:443?type=ws&security=tls&host=example.net&path=%2Fws")
        val transport = ws.outbound.getValue("transport").jsonObject
        assertEquals("/ws", transport.getValue("path").jsonPrimitive.content)
        assertEquals("example.net", transport.getValue("headers").jsonObject.getValue("Host").jsonPrimitive.content)
        assertEquals(SingboxLinkError.INVALID, invalid("vless://example.com:443"))
        assertEquals(SingboxLinkError.INVALID, invalid(vless.replace("sid=01ab", "sid=1")))
        assertEquals(SingboxLinkError.INVALID, invalid(vless.replace("pbk=$key", "pbk=bad")))
        assertEquals(SingboxLinkError.INVALID, invalid(vless.replace(":443?", ":65536?")))
        assertEquals(SingboxLinkError.UNSUPPORTED, invalid(vless.replace("type=tcp", "type=xhttp")))
        assertEquals(SingboxLinkError.INVALID, invalid(vless.replace("type=tcp", "type=tcp&type=raw")))
        assertEquals(SingboxLinkError.INVALID, invalid(vless.replace("text%2Bid", "%FF")))
    }

    @Test fun realityUriAndClashProduceTheSameCompleteVisionOutbound() {
        val uri = "vless://synthetic-id@example.com:443?encryption=none&flow=xtls-rprx-vision" +
            "&fp=chrome&pbk=${key.replace("-", "%2D").replace("_", "%5F")}&security=reality&sid=0012&sni=example%2Enet" +
            "&spx=%2Fdemo&support-x25519mlkem768=true&type=tcp&packet_encoding=packetaddr"
        val yaml = """
            proxies:
              - name: Synthetic Reality
                type: vless
                server: example.com
                port: 443
                uuid: synthetic-id
                network: tcp
                flow: xtls-rprx-vision
                servername: example.net
                client-fingerprint: Chrome
                packet-encoding: packetaddr
                reality-opts: {public-key: '$key', short-id: 0012, support-x25519mlkem768: true}
        """.trimIndent()
        val yamlUri = decodeSubscription(yaml.toByteArray()).profiles.single().rawLink
        val expected = Json.parseToJsonElement("""
            {
                "type": "vless",
                "tag": "proxy",
                "server": "example.com",
                "server_port": 443,
                "uuid": "synthetic-id",
                "flow": "xtls-rprx-vision",
                "tls": {
                    "enabled": true,
                    "server_name": "example.net",
                    "utls": {"enabled": true, "fingerprint": "chrome"},
                    "reality": {"enabled": true, "public_key": "$key", "short_id": "0012"}
                },
                "domain_resolver": "bootstrap"
            }
        """.trimIndent())
        for (link in listOf(uri, yamlUri)) {
            val config = buildSingboxConfig(valid(link)) as SingboxConfig.Ready
            val json = Json.parseToJsonElement(config.json).jsonObject
            assertEquals(expected, json.getValue("outbounds").jsonArray.single())
            assertEquals(Json.parseToJsonElement("""{"level":"warn","timestamp":false}"""), json.getValue("log"))
        }
    }

    @Test fun sixClashNodesKeepTheirOwnEndpointCredentialsAndTlsFields() {
        // Distinct final sextets also catch accidental decode/re-encode normalization.
        fun publicKey(i: Int) = "-_0123456789".repeat(3) + "ABCDEF" + "BCD"[i / 2]
        val yaml = buildString {
            appendLine("proxies:")
            for (i in 0 until 6) {
                appendLine("  - name: node-$i")
                appendLine("    server: node-$i.example.com")
                appendLine("    port: ${3000 + i}")
                if (i % 2 == 0) {
                    appendLine("    type: hysteria2")
                    appendLine("    password: secret-$i")
                    appendLine("    obfs: salamander")
                    appendLine("    obfs-password: obfs-$i")
                    appendLine("    sni: mask-$i.example.net")
                    appendLine("    alpn: [h3]")
                } else {
                    appendLine("    type: vless")
                    appendLine("    uuid: user-$i")
                    appendLine("    servername: mask-$i.example.net")
                    appendLine("    reality-opts:")
                    val indent = " ".repeat(5 + i)
                    appendLine("${indent}public-key: '${publicKey(i)}'")
                    appendLine("${indent}short-id: 000$i")
                }
            }
        }
        val profiles = decodeSubscription(yaml.toByteArray()).profiles
        assertEquals(6, profiles.size)
        profiles.forEachIndexed { i, profile ->
            val config = buildSingboxConfig(valid(profile.rawLink)) as SingboxConfig.Ready
            val out = Json.parseToJsonElement(config.json).jsonObject.getValue("outbounds").jsonArray.single().jsonObject
            val tls = out.getValue("tls").jsonObject
            assertEquals("node-$i.example.com", out.getValue("server").jsonPrimitive.content)
            assertEquals((3000 + i).toString(), out.getValue("server_port").jsonPrimitive.content)
            assertEquals("mask-$i.example.net", tls.getValue("server_name").jsonPrimitive.content)
            if (i % 2 == 0) {
                assertFalse(tls.containsKey("reality"))
                assertEquals("secret-$i", out.getValue("password").jsonPrimitive.content)
                assertEquals("obfs-$i", out.getValue("obfs").jsonObject.getValue("password").jsonPrimitive.content)
            } else {
                assertEquals(setOf("enabled", "server_name", "utls", "reality"), tls.keys)
                assertEquals("user-$i", out.getValue("uuid").jsonPrimitive.content)
                val reality = tls.getValue("reality").jsonObject
                assertEquals(publicKey(i), reality.getValue("public_key").jsonPrimitive.content)
                assertEquals("000$i", reality.getValue("short_id").jsonPrimitive.content)
            }
        }
    }

    @Test fun realityNormalizesBase64AndHexWithoutDoubleDecoding() {
        val standardKey = Base64.getEncoder().encodeToString(keyBytes)
        assertTrue(key.startsWith("-__2"))
        assertTrue(standardKey.startsWith("+//2"))
        for (encodedKey in listOf(key, "$key=", standardKey, standardKey.replace("+", "%2B"))) {
            val link = "vless://synthetic@example.com:443?security=reality&pbk=$encodedKey" +
                "&sid=%2000AB%20&sni=example.net"
            val tls = valid(link).outbound.getValue("tls").jsonObject
            val reality = tls.getValue("reality").jsonObject
            assertEquals(key, reality.getValue("public_key").jsonPrimitive.content)
            assertEquals("00ab", reality.getValue("short_id").jsonPrimitive.content)
        }
        assertEquals(SingboxLinkError.INVALID, invalid(vless.replace("pbk=$key", "pbk=%252D${key.drop(1)}")))
    }

    @Test fun realityDefaultsServerNameAndFingerprintWhenTheProfileLeavesThemBlank() {
        val uri = "vless://synthetic@example.com:443?security=reality&pbk=$key&sni=&fp="
        val yaml = """
            proxies:
              - {name: Reality, type: vless, server: example.com, port: 443, uuid: synthetic,
                 reality-opts: {public-key: $key}}
        """.trimIndent()
        for (link in listOf(uri, decodeSubscription(yaml.toByteArray()).profiles.single().rawLink)) {
            val tls = valid(link).outbound.getValue("tls").jsonObject
            assertEquals("example.com", tls.getValue("server_name").jsonPrimitive.content)
            assertEquals("chrome", tls.getValue("utls").jsonObject.getValue("fingerprint").jsonPrimitive.content)
        }
    }

    @Test fun hysteriaSupportsBothAliasesAndFailClosedDerPin() {
        val result = valid(hysteria)
        assertEquals(result.outbound, valid(hysteria.replace("hysteria2:", "hy2:")).outbound)
        val json = result.outbound
        assertEquals("2001:db8::1", json.getValue("server").jsonPrimitive.content)
        assertEquals("443", json.getValue("server_port").jsonPrimitive.content)
        assertEquals("demo:pass", json.getValue("password").jsonPrimitive.content)
        val obfs = json.getValue("obfs").jsonObject
        assertEquals("salamander", obfs.getValue("type").jsonPrimitive.content)
        assertEquals("synthetic+test", obfs.getValue("password").jsonPrimitive.content)
        val tls = json.getValue("tls").jsonObject
        assertEquals("example.org", tls.getValue("server_name").jsonPrimitive.content)
        assertEquals("false", tls.getValue("insecure").jsonPrimitive.content)
        assertEquals(listOf("h3", "hq"), tls.getValue("alpn").jsonArray.map { it.jsonPrimitive.content })
        val defaultTls = valid(hysteria.replace("&alpn=h3,hq", "")).outbound.getValue("tls").jsonObject
        assertEquals(listOf("h3"), defaultTls.getValue("alpn").jsonArray.map { it.jsonPrimitive.content })
        val pinned = valid(hysteria.replace("#Two", "&insecure=1&pinSHA256=${List(32) { "AB" }.joinToString(":")}"))
        assertEquals("ab".repeat(32), pinned.certificatePin)
        assertEquals(setOf(SingboxWarning.CERTIFICATE_PIN, SingboxWarning.INSECURE_TLS), pinned.warnings)
        assertEquals(SingboxConfig.Error.CERTIFICATE_PIN_UNAVAILABLE, buildSingboxConfig(pinned))
        assertEquals(SingboxLinkError.INVALID, invalid(hysteria.replace("&obfs-password=synthetic%2Btest", "")))
    }

    @Test fun configsRouteTunAndDnsThroughTheSelectedOutbound() {
        for (profile in listOf(valid(vless), valid(hysteria))) {
            val result = buildSingboxConfig(profile) as SingboxConfig.Ready
            val json = Json.parseToJsonElement(result.json).jsonObject
            val tun = json.getValue("inbounds").jsonArray.single().jsonObject
            assertEquals("tun", tun.getValue("type").jsonPrimitive.content)
            assertEquals(listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126"),
                tun.getValue("address").jsonArray.map { it.jsonPrimitive.content })
            assertEquals("hijack", tun.getValue("dns_mode").jsonPrimitive.content)
            assertEquals("true", tun.getValue("auto_route").jsonPrimitive.content)
            assertEquals("gvisor", tun.getValue("stack").jsonPrimitive.content)
            val route = json.getValue("route").jsonObject
            assertEquals("true", route.getValue("auto_detect_interface").jsonPrimitive.content)
            assertEquals("proxy", route.getValue("final").jsonPrimitive.content)
            val (sniff, hijack) = route.getValue("rules").jsonArray.map { it.jsonObject }
            assertEquals("53", sniff.getValue("port").jsonPrimitive.content)
            assertEquals("sniff", sniff.getValue("action").jsonPrimitive.content)
            assertEquals("dns", sniff.getValue("sniffer").jsonPrimitive.content)
            assertEquals("tun-in", hijack.getValue("inbound").jsonPrimitive.content)
            assertEquals("dns", hijack.getValue("protocol").jsonPrimitive.content)
            assertEquals("hijack-dns", hijack.getValue("action").jsonPrimitive.content)
            val dns = json.getValue("dns").jsonObject
            assertEquals("tunnel-dns", dns.getValue("final").jsonPrimitive.content)
            val (bootstrap, doh) = dns.getValue("servers").jsonArray.map { it.jsonObject }
            assertEquals("local", bootstrap.getValue("type").jsonPrimitive.content)
            assertEquals("bootstrap", bootstrap.getValue("tag").jsonPrimitive.content)
            assertFalse(bootstrap.containsKey("detour"))
            assertEquals("https", doh.getValue("type").jsonPrimitive.content)
            assertEquals("1.1.1.1", doh.getValue("server").jsonPrimitive.content)
            assertEquals("/dns-query", doh.getValue("path").jsonPrimitive.content)
            assertEquals("proxy", doh.getValue("detour").jsonPrimitive.content)
            assertFalse(doh.containsKey("domain_resolver"))
            assertEquals("bootstrap", json.getValue("outbounds").jsonArray.single().jsonObject.getValue("domain_resolver").jsonPrimitive.content)
        }
    }

    @Test fun base64AndPlainTextPreserveOrderFragmentsAndCommas() {
        val input = "\uFEFF# ???\r\n \r\n$vless\r\n$hysteria\r\nvless://broken\r\ntt://synthetic#Three+%2B"
        val bytes = input.toByteArray()
        val wrapped = Base64.getEncoder().encodeToString(bytes).chunked(39).joinToString(" \r\n\t")
        val urlSafe = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        for (body in listOf(bytes, wrapped.toByteArray(), urlSafe.toByteArray())) {
            val report = decodeSubscription(body)
            assertEquals(listOf("One +", "Two", "Three++"), report.profiles.map { it.label })
            assertEquals(1, report.unrecognized)
            assertTrue(report.singboxWarnings.isEmpty())
            assertEquals(hysteria, report.profiles[1].rawLink)
        }
        val file = LinkParser.parseWithReport("tt://synthetic,$hysteria,$vless")
        assertEquals(listOf(hysteria, vless), file.profiles.drop(1).map { it.rawLink })
        assertEquals(SubscriptionError.INVALID_BODY, failure { decodeSubscription(byteArrayOf(0xff.toByte())) })
        assertEquals(SubscriptionError.INVALID_BODY, failure { decodeSubscription("!!".toByteArray()) })
        assertEquals(SubscriptionError.TOO_LARGE, failure { decodeSubscription(bytes, limit = bytes.size - 1) })
    }

    @Test fun urlSafeBase64WithUnderscoreAndMissingPadding() {
        val plain = "#???\ntt://synthetic#Test"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(plain.toByteArray())
        assertTrue(encoded.contains('_'))
        assertFalse(encoded.contains('='))
        assertEquals("Test", decodeSubscription(encoded.toByteArray()).profiles.single().label)
    }

    @Test fun threeXUiSingleLineBase64ImportsAllSixProfiles() = runTest {
        val name = "%F0%9F%87%AB%F0%9F%87%AE%20%D0%A4%D0%B8%D0%BD%D0%BB%D1%8F%D0%BD%D0%B4%D0%B8%D1%8F"
        val links = (1..3).flatMap { index ->
            listOf(
                "hysteria2://test-user@example.com:33307?alpn=h3&obfs=salamander" +
                    "&obfs-password=synthetic&security=tls&sni=example.com#$name-Hysteria2-$index%28RUS%29",
                "vless://00000000-0000-4000-8000-00000000000$index@example.net:32947" +
                    "?encryption=none&flow=xtls-rprx-vision&fp=chrome&pbk=$key&security=reality" +
                    "&sid=b4f9&sni=example.org&spx=%2Fsynthetic&support-x25519mlkem768=true" +
                    "&type=tcp#$name-Xray-$index(RUS)"
            )
        }
        val encoded = Base64.getEncoder().encodeToString(links.joinToString("\n").toByteArray())
        val url = "https://example.com/subscription(test)?label=(test)"
        val withBom = Base64.getEncoder().encodeToString(
            ("\uFEFF # comment\r\n\r\n" + links.joinToString(" \r\n")).toByteArray()
        )
        val importer = SubscriptionImporter(SubscriptionTransport { uri ->
            assertEquals(url, uri.toString())
            SubscriptionExchange.Body("$encoded\n".toByteArray(), SubscriptionResponseMetadata(200))
        })
        val expectedLabels = (1..3).flatMap {
            listOf("🇫🇮 Финляндия-Hysteria2-$it(RUS)", "🇫🇮 Финляндия-Xray-$it(RUS)")
        }
        val wrapped = "\r\n \uFEFF " + withBom.chunked(79).joinToString(" \u00a0\r\n") + "\r\n"
        for (report in listOf(importer.load("$url#local(RUS)", false), decodeSubscription(wrapped.toByteArray()))) {
            assertEquals(links, report.profiles.map { it.rawLink })
            assertEquals(0, report.unrecognized)
            assertTrue(report.singboxErrors.isEmpty())
            assertEquals(expectedLabels, report.profiles.map { it.label })
        }
    }

    @Test fun invalidBodyHasStatusByteCountAndStructuralPrefixInBothImportPaths() = runTest {
        val url = "https://example.com/subscription?token=synthetic-url-token"
        val payloads = listOf(
            "{\"synthetic-token\":\"synthetic-value\"}".toByteArray() to "JSON ({…})",
            Base64.getEncoder().encode("synthetic-not-a-uri".toByteArray()) to "Base64-подобный",
            Base64.getEncoder().encode(byteArrayOf(0xff.toByte())) to "Base64-подобный",
            byteArrayOf() to "пустой"
        )
        for ((body, prefix) in payloads) {
            val code = if (body.isEmpty()) 204 else 200
            val metadata = SubscriptionResponseMetadata(code, "Text/Plain; charset=utf-8", "GZIP")
            val importer = SubscriptionImporter(SubscriptionTransport { SubscriptionExchange.Body(body, metadata) })
            val error = runCatching { importer.load(url, false) }.exceptionOrNull() as SubscriptionFailure
            assertEquals(SubscriptionError.INVALID_BODY, error.reason)
            val expected = "${SubscriptionError.INVALID_BODY.message} (HTTP $code, ${body.size} байт, " +
                "Content-Type: text/plain, Content-Encoding: gzip, префикс: $prefix)"
            assertEquals(expected, error.message)
            assertEquals(listOf(expected), importer.loadFile(url) { false }.subscriptionErrorMessages)
        }
    }

    @Test fun diagnosticRedactsUriCredentialsAndUnknownHeaders() {
        val cases = listOf(
            ("vless://synth-user@host".toByteArray() + 0xff.toByte()) to "vless://***",
            "unknown://synth-user@example.com".let { it.toByteArray() + 0xff.toByte() } to "***",
            "synth-user@example.com?token=synthetic".toByteArray() to "***"
        )
        val metadata = SubscriptionResponseMetadata(200, "application/x-synthetic-token", "secret-token")
        for ((body, prefix) in cases) {
            val error = runCatching { decodeSubscription(body, metadata = metadata) }
                .exceptionOrNull() as SubscriptionFailure
            assertEquals(SubscriptionError.INVALID_BODY, error.reason)
            assertEquals(
                "${SubscriptionError.INVALID_BODY.message} (HTTP 200, ${body.size} байт, " +
                    "Content-Type: неизвестный, Content-Encoding: неизвестный, префикс: $prefix)",
                error.message
            )
        }
    }

    @Test fun importsClashRealityAndHysteria2InPlainAndBase64Responses() {
        val yaml = """
            # Synthetic Clash document
            port: 7890
            proxies:
              - name: "🇫🇮 Reality #1"
                type: vless
                server: example.com
                port: 32947
                uuid: synthetic-id
                network: tcp
                tls: true
                flow: xtls-rprx-vision
                servername: example.org
                client-fingerprint: chrome
                reality-opts: {public-key: $key, short-id: 0102}
              - {name: Ignored, type: trojan, server: example.com, port: 443}
              - {name: Invalid, type: hysteria2, server: 'bad host', port: 443, password: synthetic}
              - name: "Hysteria + Salamander"
                type: hysteria2
                server: "2001:db8::1"
                port: 33307
                password: "synthetic:@+#%"
                sni: example.net
                alpn: [h3, hq]
                obfs: salamander
                obfs-password: "synthetic#obfs"
                skip-cert-verify: true
                up: 30 Mbps
                down: 0.2 Gbps
        """.trimIndent().toByteArray()
        val metadata = SubscriptionResponseMetadata(200, "application/yaml")
        for (body in listOf(yaml, Base64.getEncoder().encode(yaml))) {
            val report = decodeSubscription(body, metadata = metadata)
            assertEquals(listOf("🇫🇮 Reality #1", "Hysteria + Salamander"), report.profiles.map { it.label })
            assertEquals(0, report.unrecognized)
            val (vless, hy2) = report.profiles.map { valid(it.rawLink).outbound }
            val realityTls = vless.getValue("tls").jsonObject
            assertEquals("example.org", realityTls.getValue("server_name").jsonPrimitive.content)
            assertEquals("0102", realityTls.getValue("reality").jsonObject.getValue("short_id").jsonPrimitive.content)
            assertEquals(key, realityTls.getValue("reality").jsonObject.getValue("public_key").jsonPrimitive.content)
            assertEquals("chrome", realityTls.getValue("utls").jsonObject.getValue("fingerprint").jsonPrimitive.content)
            assertEquals("synthetic-id", vless.getValue("uuid").jsonPrimitive.content)
            assertEquals("xtls-rprx-vision", vless.getValue("flow").jsonPrimitive.content)
            assertEquals("33307", hy2.getValue("server_port").jsonPrimitive.content)
            assertEquals("synthetic:@+#%", hy2.getValue("password").jsonPrimitive.content)
            assertEquals("synthetic#obfs", hy2.getValue("obfs").jsonObject.getValue("password").jsonPrimitive.content)
            assertEquals("30", hy2.getValue("up_mbps").jsonPrimitive.content)
            assertEquals("200", hy2.getValue("down_mbps").jsonPrimitive.content)
            val hysteriaTls = hy2.getValue("tls").jsonObject
            assertEquals("example.net", hysteriaTls.getValue("server_name").jsonPrimitive.content)
            assertEquals("true", hysteriaTls.getValue("insecure").jsonPrimitive.content)
            assertEquals(listOf("h3", "hq"), hysteriaTls.getValue("alpn").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(setOf(SingboxWarning.INSECURE_TLS), report.singboxWarnings)
        }
    }

    @Test fun importsClashWebSocketAndGrpcTransportOptions() {
        val yaml = """
            proxies:
              - name: WebSocket
                type: vless
                server: example.com
                port: 443
                uuid: synthetic
                network: ws
                tls: true
                ws-opts:
                  path: "/synthetic?key=a+b"
                  headers: {Host: example.net, X-Demo: synthetic}
                  max-early-data: 1024
                  early-data-header-name: Sec-WebSocket-Protocol
              - {name: gRPC, type: vless, server: example.com, port: 443, uuid: synthetic,
                 network: grpc, tls: true, grpc-opts: {grpc-service-name: SyntheticService}}
        """.trimIndent()
        val (ws, grpc) = decodeSubscription(yaml.toByteArray()).profiles.map {
            valid(it.rawLink).outbound.getValue("transport").jsonObject
        }
        assertEquals("/synthetic?key=a+b", ws.getValue("path").jsonPrimitive.content)
        assertEquals("1024", ws.getValue("max_early_data").jsonPrimitive.content)
        assertEquals("Sec-WebSocket-Protocol", ws.getValue("early_data_header_name").jsonPrimitive.content)
        assertEquals("example.net", ws.getValue("headers").jsonObject.getValue("Host").jsonPrimitive.content)
        assertEquals("synthetic", ws.getValue("headers").jsonObject.getValue("X-Demo").jsonPrimitive.content)
        assertEquals("SyntheticService", grpc.getValue("service_name").jsonPrimitive.content)
    }

    @Test fun clashWithoutSupportedProfilesKeepsItsOwnDiagnostic() {
        val yaml = ("# Synthetic Clash document\nport: 7890\nproxies:\n" +
            "  - {name: test, type: vmess, server: example.com, uuid: synthetic}\n" +
            "  - name: another\n    type: hysteria2\n    password: synthetic-password\n").toByteArray()
        val metadata = SubscriptionResponseMetadata(200, "application/yaml")
        for (body in listOf(yaml, Base64.getEncoder().encode(yaml))) {
            val error = runCatching { decodeSubscription(body, metadata = metadata) }
                .exceptionOrNull() as SubscriptionFailure
            assertEquals(SubscriptionError.CLASH_BODY, error.reason)
            assertTrue(error.message.contains("Content-Type: application/yaml, Content-Encoding: не указан, префикс: proxies:"))
            assertFalse(error.message.contains("synthetic"))
        }
    }

    @Test fun htmlStatusPagesHaveAnExplicitErrorBeforeParsingAnyUris() {
        for (prefix in listOf("\uFEFF \r\n<!DOCTYPE html>", " \t<HtMl lang=\"en\">")) {
            val status = "$prefix\n<body><title>3x-ui subscription status</title>\n$vless\n</body></html>"
            assertEquals(SubscriptionError.HTML_BODY, failure { decodeSubscription(status.toByteArray()) })
            val encoded = Base64.getEncoder().encode(status.toByteArray())
            assertEquals(SubscriptionError.HTML_BODY, failure { decodeSubscription(encoded) })
        }
    }

    @Test fun limitUsesActualBytesAfterDecompression() {
        val compressed = ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { it.write(ByteArray(512) { 65 }) }
        }.toByteArray()
        assertEquals(512, readSubscriptionBody(ByteArrayInputStream(compressed), "gzip", limit = 512).size)
        assertEquals(SubscriptionError.TOO_LARGE, failure {
            readSubscriptionBody(ByteArrayInputStream(compressed), null, limit = 511)
        })
    }

    @Test fun consentSameOriginDowngradeAndTimeoutAreEnforced() = runTest {
        val requests = mutableListOf<String>()
        val importer = SubscriptionImporter(SubscriptionTransport { uri ->
            requests.add(uri.toString())
            when (uri.path) {
                "/move" -> SubscriptionExchange.Redirect("/servers")
                "/down" -> SubscriptionExchange.Redirect("http://example.com/servers")
                "/cross" -> SubscriptionExchange.Redirect("https://example.net/servers")
                "/loop" -> SubscriptionExchange.Redirect("/loop")
                else -> SubscriptionExchange.Body(vless.toByteArray(), SubscriptionResponseMetadata(200))
            }
        })
        assertEquals(SubscriptionError.HTTP_CONFIRMATION_REQUIRED, failure {
            importer.load("http://example.com/servers", false)
        })
        assertTrue(requests.isEmpty())
        assertEquals(1, importer.load("http://example.com/servers", true).profiles.size)
        assertEquals(1, importer.load("https://example.com/move", false).profiles.size)
        for (path in listOf("/down", "/cross", "/loop")) {
            assertEquals(SubscriptionError.REDIRECT, failure { importer.load("https://example.com$path", false) })
        }
        assertEquals(SubscriptionError.INVALID_URL, failure {
            importer.load("https://synthetic@example.com/servers", false)
        })
        val slow = SubscriptionImporter(SubscriptionTransport { awaitCancellation() }, timeoutMillis = 15)
        assertEquals(SubscriptionError.TIMEOUT, failure { slow.load("https://example.com/servers", false) })
    }

    @Test fun explicitHttpTransportReadsChunkedGzipFromLoopback() = verifyChunkedSubscription("gzip")

    @Test fun explicitHttpTransportDetectsGzipWithoutContentEncoding() = verifyChunkedSubscription(null)

    @Test fun explicitHttpTransportReadsDeflate() = verifyChunkedSubscription("deflate")

    private fun verifyChunkedSubscription(encoding: String?) = runBlocking {
        val subscription = Base64.getEncoder().encode("$vless\n$hysteria\n".toByteArray())
        val payload = ByteArrayOutputStream().also { bytes ->
            val compressed = if (encoding == "deflate") DeflaterOutputStream(bytes) else GZIPOutputStream(bytes)
            compressed.use { it.write(subscription) }
        }.toByteArray()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val response = launch(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val request = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    assertEquals("GET /test?token=synthetic HTTP/1.1", request.readLine())
                    val headers = generateSequence { request.readLine()?.takeIf { it.isNotEmpty() } }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    assertEquals("sing-box/1.14.4", headers["user-agent"])
                    assertEquals("text/plain, */*", headers["accept"])
                    assertEquals("gzip, deflate", headers["accept-encoding"])
                    val encodingHeader = encoding?.let { "Content-Encoding: $it\r\n" }.orEmpty()
                    val output = socket.getOutputStream()
                    output.write(
                        ("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n$encodingHeader" +
                            "Connection: close\r\n\r\n${payload.size.toString(16)}\r\n").toByteArray()
                    )
                    output.write(payload)
                    output.write("\r\n0\r\n\r\n".toByteArray())
                }
            }
            val importer = SubscriptionImporter()
            val report = importer.load("http://127.0.0.1:${server.localPort}/test?token=synthetic", true)
            assertEquals(listOf("One +", "Two"), report.profiles.map { it.label })
            response.join()
        }
    }

    private fun valid(link: String) = SingboxLinkParser.parse(link) as SingboxLink.Valid
    private fun invalid(link: String) = (SingboxLinkParser.parse(link) as SingboxLink.Invalid).reason
    private inline fun failure(action: () -> Any): SubscriptionError =
        (runCatching(action).exceptionOrNull() as SubscriptionFailure).reason
}
