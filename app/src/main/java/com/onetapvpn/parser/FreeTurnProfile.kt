package com.onetapvpn.parser

import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal enum class FreeTurnMode(val provider: String, val label: String) {
    RELAY("vk", "FreeTurn Relay"), DIRECT("direct", "FreeTurn Direct");

    fun canConnect(hasVkSession: Boolean): Boolean = this == DIRECT || hasVkSession
}

internal enum class FreeTurnImportError(val message: String) {
    FORMAT("Повреждённая ссылка."), VERSION("Версия ссылки не поддерживается."),
    MISSING("В профиле отсутствуют обязательные поля."),
    OPTION("Параметр профиля не поддерживается."),
    VALUE("Недопустимое значение в профиле."),
    TUNNEL("Недопустимый конфиг туннеля.")
}

internal sealed interface FreeTurnImport {
    class Valid(val profile: FreeTurnProfile, val link: String, val allowDirect: Boolean) : FreeTurnImport
    class RelayDraft(
        internal val fields: JsonObject,
        val needsCall: Boolean,
        val needsTunnel: Boolean,
        val displayName: String?,
        val allowDirect: Boolean
    ) : FreeTurnImport
    data class Invalid(val error: FreeTurnImportError) : FreeTurnImport
}

internal class FreeTurnProfile(
    val mode: FreeTurnMode,
    val wireGuard: String,
    val mtu: Int,
    val coreConfig: String,
    val displayName: String?
)

internal object FreeTurnLinkParser {
    const val SCHEME = "freeturn://"
    private const val MAX_ENCODED = 256 * 1024
    private const val MAX_DECODED = 192 * 1024
    private val supportedFields = setOf(
        "v", "provider", "peer", "wg", "vk", "transport", "mode", "bond", "obf", "key", "timing",
        "n", "spc", "cid", "dns", "dnss", "mcap", "name", "direct"
    )
    private val encodedPattern = Regex("[A-Za-z0-9_-]+")
    private val joinCode = Regex("[A-Za-z0-9_-]{1,512}")
    private val callPath = Regex("/call/join/(${joinCode.pattern})/?")
    private val hostLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
    private val ipv6Literal = Regex("[0-9A-Fa-f:.]+")
    private val hexKey = Regex("[0-9A-Fa-f]{64}")

    fun parse(link: String, modeOverride: FreeTurnMode? = null): FreeTurnImport {
        if (!link.startsWith(SCHEME, ignoreCase = true) || link.substringBefore('#').length - SCHEME.length !in 1..MAX_ENCODED) {
            return FreeTurnImport.Invalid(FreeTurnImportError.FORMAT)
        }
        val encoded = link.substring(SCHEME.length).substringBefore('#')
        if (!encodedPattern.matches(encoded)) return FreeTurnImport.Invalid(FreeTurnImportError.FORMAT)

        val json = try {
            val bytes = Base64.getUrlDecoder().decode(encoded)
            if (bytes.size > MAX_DECODED) return FreeTurnImport.Invalid(FreeTurnImportError.FORMAT)
            val decoded = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
            Json.parseToJsonElement(decoded) as? JsonObject
                ?: return FreeTurnImport.Invalid(FreeTurnImportError.FORMAT)
        } catch (_: Exception) {
            return FreeTurnImport.Invalid(FreeTurnImportError.FORMAT)
        }

        return try {
            val allowDirect = json.flag("direct") != false
            val override = if (allowDirect) modeOverride else {
                val provider = json.requiredText("provider")
                if (FreeTurnMode.entries.none { it.provider == provider }) invalid(FreeTurnImportError.OPTION)
                FreeTurnMode.RELAY.takeUnless { provider == it.provider && modeOverride == null }
            }
            if (override == null) profile(json, link, allowDirect)
            else {
                val fields = buildJsonObject {
                    json.forEach { (key, value) ->
                        if (key != "vk" || override == FreeTurnMode.RELAY) put(key, value)
                    }
                    put("provider", override.provider)
                }
                val bytes = fields.toString().toByteArray(Charsets.UTF_8)
                if (bytes.size > MAX_DECODED) invalid(FreeTurnImportError.FORMAT)
                profile(fields, SCHEME + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), allowDirect)
            }
        } catch (e: InvalidOption) {
            FreeTurnImport.Invalid(e.error)
        }
    }

    fun isBareCall(link: String): Boolean = link.startsWith("https://") && callCode(link) != null

    fun complete(draft: FreeTurnImport.RelayDraft, call: String, wireGuard: String): FreeTurnImport {
        if ((draft.needsCall && call.length > MAX_ENCODED) ||
            (draft.needsTunnel && wireGuard.length > MAX_DECODED)
        ) return FreeTurnImport.Invalid(FreeTurnImportError.FORMAT)
        val fields = buildJsonObject {
            draft.fields.forEach { (name, value) -> put(name, value) }
            if (draft.needsCall) put("vk", call.trim())
            if (draft.needsTunnel) put("wg", wireGuard.trim().removePrefix("\uFEFF"))
        }
        val bytes = fields.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_DECODED) return FreeTurnImport.Invalid(FreeTurnImportError.FORMAT)
        return parse(SCHEME + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
    }

    private fun profile(json: JsonObject, link: String, allowDirect: Boolean): FreeTurnImport {
        val version = json.number("v", 0..Int.MAX_VALUE) ?: invalid(FreeTurnImportError.MISSING)
        if (version != 1) invalid(FreeTurnImportError.VERSION)
        if (!supportedFields.containsAll(json.keys)) invalid(FreeTurnImportError.OPTION)
        val provider = json.requiredText("provider")
        val mode = FreeTurnMode.entries.firstOrNull { it.provider == provider }
            ?: invalid(FreeTurnImportError.OPTION)
        val peer = json.requiredText("peer")
        if (!validEndpoint(peer)) invalid(FreeTurnImportError.VALUE)
        if ((json.text("mode") ?: "udp") != "udp" || json.flag("bond") == true) {
            invalid(FreeTurnImportError.OPTION)
        }

        val wireGuard = json.text("wg")?.takeIf { it.isNotBlank() }
        if (wireGuard == null && mode == FreeTurnMode.DIRECT) invalid(FreeTurnImportError.MISSING)
        val tunnel = wireGuard?.let { parseWireGuard(it) ?: invalid(FreeTurnImportError.TUNNEL) }
        val rawCall = json.text("vk")
        val call = if (mode == FreeTurnMode.RELAY) {
            rawCall?.trim()?.takeIf { it.isNotEmpty() }?.let {
                it.takeIf(joinCode::matches) ?: callCode(it) ?: invalid(FreeTurnImportError.VALUE)
            }
        } else {
            if (!rawCall.isNullOrEmpty()) invalid(FreeTurnImportError.OPTION)
            null
        }
        val transport = json.option("transport", setOf("udp", "tcp"))
        val streams = json.number("n", 1..64)
        val streamsPerCred = json.number("spc", 1..64)
        val dnsMode = json.option("dns", setOf("plain", "doh", "auto"))
        val dns = json.text("dnss")?.split(',')?.map(String::trim)
        if (dns != null && (dns.size > 8 || !dns.all(::isIpLiteral))) invalid(FreeTurnImportError.VALUE)
        val clientId = json.text("cid")
        if (clientId != null && !Regex("[0-9A-Fa-f]{32}").matches(clientId)) invalid(FreeTurnImportError.VALUE)
        val obf = json.option("obf", setOf("none", "rtpopus", "rtpopus2", "rtpopus3")) ?: "none"
        val key = json.text("key")
        val timing = json.number("timing", 0..60_000)
        if (obf == "none") {
            if (!key.isNullOrEmpty() || (timing ?: 0) != 0) invalid(FreeTurnImportError.VALUE)
        } else if (key == null || !(hexKey.matches(key) || isWgKey(key))) {
            invalid(FreeTurnImportError.VALUE)
        }
        val displayName = json.text("name")?.takeIf { it.isNotBlank() }
        if (mode == FreeTurnMode.RELAY && (call == null || tunnel == null)) {
            return FreeTurnImport.RelayDraft(
                json, needsCall = call == null, needsTunnel = tunnel == null, displayName = displayName,
                allowDirect = allowDirect
            )
        }
        checkNotNull(tunnel)

        val config = buildJsonObject {
            put("provider", mode.provider)
            put("peer", peer)
            putJsonObject("proxy") {
                put("mode", "udp")
                put("listen", FreeTurnLocalTransport.listenAddress)
            }
            clientId?.let { put("clientId", it) }
            putJsonObject("turn") {
                streams?.let { put("n", it) }
                transport?.let { put("transport", it) }
            }
            putJsonObject("vk") {
                if (call != null) putJsonArray("links") { add(call) }
                streamsPerCred?.let { put("streamsPerCred", it) }
                put("platform", "mobile")
            }
            putJsonObject("dns") {
                dnsMode?.let { put("mode", it) }
                dns?.let { putJsonArray("servers") { it.forEach { server -> add(server) } } }
            }
            putJsonObject("obf") {
                put("profile", obf)
                key?.let { put("key", it) }
                timing?.let { put("timingMs", it) }
            }
            putJsonObject("tunnel") {
                put("mode", if (tunnel.amnezia) "awg" else "wg")
                put("config", tunnel.config)
                put("mtu", tunnel.mtu)
            }
        }
        return FreeTurnImport.Valid(
            FreeTurnProfile(mode, tunnel.config, tunnel.mtu, config.toString(), displayName), link, allowDirect
        )
    }

    private fun callCode(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.userInfo != null || uri.port != -1 || uri.host == null) return null
        // Only the code reaches the SDK. A URL supplied by the profile is never opened.
        return callPath.matchEntire(uri.rawPath ?: "")?.groupValues?.get(1)
    }

    private fun validEndpoint(text: String): Boolean {
        val host = text.substringBeforeLast(':', "")
        val portText = text.substringAfterLast(':')
        if (portText.any { it !in '0'..'9' }) return false
        val port = portText.toIntOrNull()
        if (port == null || port !in 1..65535) return false
        if (host.startsWith('[') && host.endsWith(']')) {
            val address = host.substring(1, host.lastIndex)
            return ':' in address && isIpLiteral(address)
        }
        if (host.all { it.isDigit() || it == '.' }) return isIpLiteral(host)
        return host.length in 1..253 && host.removeSuffix(".").split('.').all(hostLabel::matches)
    }

    private fun isIpLiteral(text: String): Boolean {
        if (':' in text) {
            return ipv6Literal.matches(text) && runCatching { InetAddress.getByName(text) }.isSuccess
        }
        val parts = text.split('.')
        return parts.size == 4 && parts.all { part ->
            part.length in 1..3 && part.all { it in '0'..'9' } && part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    private fun isPrefix(text: String): Boolean {
        val ip = text.substringBefore('/')
        val prefix = text.substringAfter('/', "")
        val max = if (':' in ip) 128 else 32
        return isIpLiteral(ip) && ('/' !in text || prefix.toIntOrNull()?.let { it in 0..max } == true)
    }

    private val standardInterfaceKeys = setOf("privatekey", "address", "dns", "mtu", "listenport")
    private val amneziaKeys = setOf(
        "jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4",
        "i1", "i2", "i3", "i4", "i5", "headerprotectionkey", "contentpaddingaddition", "rekeyaftertime",
        "rekeytimeout", "rejectaftertime", "keepalivetimeout", "maxhandshakeattempts"
    )
    private val peerKeys = setOf("publickey", "presharedkey", "allowedips", "endpoint", "persistentkeepalive")

    private class Tunnel(val config: String, val mtu: Int, val amnezia: Boolean)

    private fun parseWireGuard(text: String): Tunnel? {
        val local = mutableMapOf<String, String>()
        val peers = mutableListOf<MutableMap<String, String>>()
        val peerStarts = mutableListOf<Int>()
        val lines = text.lines()
        var section: MutableMap<String, String>? = null
        for ((lineIndex, raw) in lines.withIndex()) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            when (line.lowercase(Locale.ROOT)) {
                "[interface]" -> {
                    if (section != null) return null
                    section = local
                }
                "[peer]" -> {
                    if (section == null || peers.size >= 32) return null
                    peerStarts.add(lineIndex)
                    section = mutableMapOf<String, String>().also(peers::add)
                }
                else -> {
                    val key = line.substringBefore('=').trim().lowercase(Locale.ROOT)
                    val value = line.substringAfter('=', "").trim()
                    if (section == null || value.isEmpty()) return null
                    if (section === local && key !in standardInterfaceKeys && key !in amneziaKeys) return null
                    if (section !== local && key !in peerKeys) return null
                    if (section.put(key, value) != null) return null
                }
            }
        }
        val mtu = local["mtu"]?.let { it.toIntOrNull() ?: return null } ?: 1280
        if (mtu !in 576..1500 || !isWgKey(local["privatekey"]) ||
            local["address"]?.split(',')?.all { isPrefix(it.trim()) } != true || peers.isEmpty()) return null
        if (local["dns"]?.split(',')?.all { isIpLiteral(it.trim()) } == false) return null
        if (peers.any { peer ->
                !isWgKey(peer["publickey"]) || peer["presharedkey"]?.let { !isWgKey(it) } == true ||
                    peer["allowedips"]?.split(',')?.all { isPrefix(it.trim()) } != true ||
                    peer["endpoint"]?.let { !validEndpoint(it) } == true
            }) return null
        val addKeepalive = peerStarts.filterIndexed { index, _ -> "persistentkeepalive" !in peers[index] }.toSet()
        val config = if (addKeepalive.isEmpty()) text else lines.mapIndexed { index, line ->
            if (index in addKeepalive) "$line\nPersistentKeepalive = 15" else line
        }.joinToString("\n")
        return Tunnel(config, mtu, local.keys.any { it in amneziaKeys })
    }

    private fun isWgKey(value: String?): Boolean = value != null && value.length == 44 && value.endsWith('=') &&
        runCatching { Base64.getDecoder().decode(value).size == 32 }.getOrDefault(false)

    private class InvalidOption(val error: FreeTurnImportError) : Exception()
    private fun invalid(error: FreeTurnImportError): Nothing = throw InvalidOption(error)
    private fun JsonObject.requiredText(key: String) = text(key)?.takeIf { it.isNotBlank() }
        ?: invalid(FreeTurnImportError.MISSING)
    private fun JsonObject.text(key: String): String? = get(key)?.let {
        (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: invalid(FreeTurnImportError.VALUE)
    }
    private fun JsonObject.number(key: String, range: IntRange): Int? = get(key)?.let {
        (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.content?.toIntOrNull()?.takeIf { n -> n in range }
            ?: invalid(FreeTurnImportError.VALUE)
    }
    private fun JsonObject.flag(key: String): Boolean? = get(key)?.let {
        (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.content?.toBooleanStrictOrNull()
            ?: invalid(FreeTurnImportError.VALUE)
    }
    private fun JsonObject.option(key: String, values: Set<String>): String? = text(key)?.also {
        if (it !in values) invalid(FreeTurnImportError.OPTION)
    }
}
