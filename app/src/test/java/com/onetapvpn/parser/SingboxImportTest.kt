package com.onetapvpn.parser

import com.onetapvpn.engine.SingboxConfig
import com.onetapvpn.engine.buildSingboxConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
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
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
    private val vless = "vless://text%2Bid@example.com:443?security=reality&pbk=$key" +
        "&sid=01ab&sni=example.net&fp=firefox&flow=xtls-rprx-vision&type=tcp&spx=%2Fdemo&future=1#One%20+"
    private val mihomoVless = vless.replace("text%2Bid", "00000000-0000-4000-8000-000000000001")
    private val hysteria = "hysteria2://demo%3Apass@[2001:db8::1]?obfs=salamander" +
        "&obfs-password=synthetic%2Btest&alpn=h3,hq&sni=example.org#Two"

    @Test fun realityUsesTheOriginalNonUuidAndReadsSpiderXWithoutPuttingItInTheConfig() {
        val result = valid(vless)
        assertEquals("One +", result.label)
        assertEquals("/demo", result.spiderX)
        assertEquals(setOf(SingboxWarning.SPIDER_X), result.warnings)
        val json = result.outbound
        val tls = json.getValue("tls").jsonObject
        assertEquals("text+id", json.getValue("uuid").jsonPrimitive.content)
        assertEquals("xtls-rprx-vision", json.getValue("flow").jsonPrimitive.content)
        assertEquals("firefox", tls.getValue("utls").jsonObject.getValue("fingerprint").jsonPrimitive.content)
        assertEquals("example.net", tls.getValue("server_name").jsonPrimitive.content)
        assertEquals(key, tls.getValue("reality").jsonObject.getValue("public_key").jsonPrimitive.content)
        assertEquals("01ab", tls.getValue("reality").jsonObject.getValue("short_id").jsonPrimitive.content)
        assertFalse(json.containsKey("future"))
        assertFalse(json.toString().contains("spx"))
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
        val pinned = valid(hysteria.replace("#Two", "&insecure=1&pinSHA256=${List(32) { "AB" }.joinToString(":")}"))
        assertEquals("ab".repeat(32), pinned.certificatePin)
        assertEquals(setOf(SingboxWarning.CERTIFICATE_PIN, SingboxWarning.INSECURE_TLS), pinned.warnings)
        assertEquals(SingboxConfig.Error.CERTIFICATE_PIN_UNAVAILABLE, buildSingboxConfig(pinned, "192.0.2.53"))
        assertEquals(SingboxLinkError.INVALID, invalid(hysteria.replace("&obfs-password=synthetic%2Btest", "")))
    }

    @Test fun configsRouteTunAndDnsThroughTheSelectedOutbound() {
        for (profile in listOf(valid(vless), valid(hysteria))) {
            val result = buildSingboxConfig(profile, "192.0.2.53") as SingboxConfig.Ready
            val json = Json.parseToJsonElement(result.json).jsonObject
            val tun = json.getValue("inbounds").jsonArray.single().jsonObject
            assertEquals("tun", tun.getValue("type").jsonPrimitive.content)
            assertEquals(2, tun.getValue("address").jsonArray.size)
            assertEquals("hijack", tun.getValue("dns_mode").jsonPrimitive.content)
            assertEquals("proxy", json.getValue("route").jsonObject.getValue("final").jsonPrimitive.content)
            val dns = json.getValue("dns").jsonObject
            assertEquals("tunnel-dns", dns.getValue("final").jsonPrimitive.content)
            assertEquals("proxy", dns.getValue("servers").jsonArray.last().jsonObject.getValue("detour").jsonPrimitive.content)
            assertEquals("bootstrap", json.getValue("outbounds").jsonArray.single().jsonObject.getValue("domain_resolver").jsonPrimitive.content)
        }
    }

    @Test fun mixedFileImportsUrisEmbeddedSubscriptionsAndClashYamlInOrder() = runBlocking {
        val relayDraft = """{"v":1,"peer":"192.0.2.10:51820","provider":"vk"}"""
        val freeTurn = "freeturn://" + Base64.getUrlEncoder().withoutPadding().encodeToString(relayDraft.toByteArray())
        val embedded = "https://example.com/sub"
        val cleartext = "http://example.net/sub"
        val input = """
            tt://synthetic#First
            $freeTurn
            $mihomoVless
            $hysteria
            mieru://demo:synthetic@example.org:443?protocol=TCP
            $embedded

            proxies:
              - {name: "YAML profile", type: hysteria2, server: example.org, port: 443, password: synthetic}
            $cleartext
        """.trimIndent()
        val fetched = mutableListOf<String>()
        val importer = SubscriptionImporter(SubscriptionTransport { uri ->
            fetched += uri.toString()
            SubscriptionExchange.Body("tt://synthetic#${uri.host}".toByteArray())
        })
        try {
            importer.loadFile(input.toByteArray())
            fail("Expected cleartext confirmation")
        } catch (failure: SubscriptionFailure) {
            assertEquals(SubscriptionError.HTTP_CONFIRMATION_REQUIRED, failure.reason)
        }
        assertTrue(fetched.isEmpty())
        for (bytes in listOf(input.toByteArray(), Base64.getEncoder().encode(input.toByteArray()))) {
            val report = importer.loadFile(bytes, httpConfirmed = true)
            assertEquals(0, report.unrecognized)
            assertEquals(
                listOf("TRUSTTUNNEL", "FREETURN", "MIHOMO", "MIHOMO", "MIHOMO", "TRUSTTUNNEL", "MIHOMO", "TRUSTTUNNEL"),
                report.profiles.map { it.engine.name }
            )
            assertEquals(listOf("example.com", "YAML profile", "example.net"), report.profiles.takeLast(3).map { it.label })
        }
        assertEquals(listOf(embedded, cleartext, embedded, cleartext), fetched)
    }

    @Test fun base64AndPlainTextPreserveOrderFragmentsAndCommas() {
        val input = "\uFEFF$mihomoVless\r\n$hysteria\r\nvless://broken\r\ntt://synthetic#Three+%2B"
        val bytes = input.toByteArray()
        val wrapped = Base64.getEncoder().encodeToString(bytes).chunked(39).joinToString("\r\n")
        val urlSafe = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        for (body in listOf(bytes, wrapped.toByteArray(), urlSafe.toByteArray())) {
            val report = decodeSubscription(body)
            assertEquals(listOf("One +", "Two", "Three++"), report.profiles.map { it.label })
            assertEquals(1, report.unrecognized)
            assertEquals(1, report.mihomoRejected)
            assertTrue(report.profiles[1].rawLink.contains("hq"))
        }
        val file = LinkParser.parseWithReport("tt://synthetic,$hysteria,$mihomoVless")
        assertEquals(listOf("Two", "One +"), file.profiles.drop(1).map { it.label })
        assertEquals(SubscriptionError.INVALID_BODY, failure { decodeSubscription(byteArrayOf(0xff.toByte())) })
        assertEquals(SubscriptionError.INVALID_BODY, failure { decodeSubscription("!!".toByteArray()) })
        assertEquals(SubscriptionError.TOO_LARGE, failure { decodeSubscription(bytes, limit = bytes.size - 1) })
    }

    @Test fun uriFragmentsKeepFlagsParenthesesAndLiteralPunctuation() {
        val input = "${mihomoVless.substringBefore('#')}#🇫🇮 Финляндия-Xray_in (Дом)\n" +
            "${hysteria.substringBefore('#')}#%F0%9F%87%AB%F0%9F%87%B7%20Франция-Hysteria2%20%28Ночь%29\n" +
            "tt://synthetic#🇫🇮 Хельсинки, A+B (Резерв)"
        assertEquals(listOf("🇫🇮 Финляндия-Xray_in (Дом)", "🇫🇷 Франция-Hysteria2 (Ночь)", "🇫🇮 Хельсинки, A+B (Резерв)"),
            decodeSubscription(Base64.getEncoder().encode(input.toByteArray())).profiles.map { it.label })
    }

    @Test fun limitUsesActualBytesAfterDecompression() {
        val compressed = ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { it.write(ByteArray(512) { 65 }) }
        }.toByteArray()
        assertEquals(512, readSubscriptionBody(ByteArrayInputStream(compressed), "gzip", limit = 512).size)
        assertEquals(SubscriptionError.TOO_LARGE, failure {
            readSubscriptionBody(ByteArrayInputStream(compressed), "gzip", limit = 511)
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
                else -> SubscriptionExchange.Body(mihomoVless.toByteArray())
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

    @Test fun subscriptionTimeoutAllowsColdServerResponseAndStillBoundsTotalDownload() = runTest {
        assertEquals(20_000, SUBSCRIPTION_CONNECT_TIMEOUT_MS)
        assertEquals(45_000, SUBSCRIPTION_READ_TIMEOUT_MS)
        assertTrue(SUBSCRIPTION_TOTAL_TIMEOUT_MS > SUBSCRIPTION_CONNECT_TIMEOUT_MS + SUBSCRIPTION_READ_TIMEOUT_MS)
        val importer = SubscriptionImporter(SubscriptionTransport { uri ->
            delay(if (uri.path == "/cold") 60_000L else 71_000L)
            SubscriptionExchange.Body(mihomoVless.toByteArray())
        })
        assertEquals(1, importer.load("https://example.com/cold", false).profiles.size)
        assertEquals(SubscriptionError.TIMEOUT, failure { importer.load("https://example.com/slow", false) })
    }

    @Test fun explicitHttpTransportReadsChunkedGzipFromLoopback() = runBlocking {
        val payload = ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { it.write(mihomoVless.toByteArray()) }
        }.toByteArray()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val response = launch(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val request = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    assertEquals("GET /test?token=synthetic HTTP/1.1", request.readLine())
                    while (!request.readLine().isNullOrEmpty()) Unit
                    val output = socket.getOutputStream()
                    output.write(
                        ("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Encoding: gzip\r\n" +
                            "Connection: close\r\n\r\n${payload.size.toString(16)}\r\n").toByteArray()
                    )
                    output.write(payload)
                    output.write("\r\n0\r\n\r\n".toByteArray())
                }
            }
            val importer = SubscriptionImporter()
            val report = importer.load("http://127.0.0.1:${server.localPort}/test?token=synthetic", true)
            assertEquals("One +", report.profiles.single().label)
            response.join()
        }
    }

    private fun valid(link: String) = SingboxLinkParser.parse(link) as SingboxLink.Valid
    private fun invalid(link: String) = (SingboxLinkParser.parse(link) as SingboxLink.Invalid).reason
    private inline fun failure(action: () -> Any): SubscriptionError =
        (runCatching(action).exceptionOrNull() as SubscriptionFailure).reason
}
