package com.onetapvpn.parser

import java.net.URI
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class SingboxLinkError(val message: String) {
    INVALID("Некорректная ссылка VLESS или Hysteria2"),
    UNSUPPORTED("Этот режим VLESS или Hysteria2 пока не поддерживается")
}

internal enum class SingboxWarning(val message: String) {
    CERTIFICATE_PIN("Проверка pinSHA256 Hysteria2 недоступна в этой сборке"),
    INSECURE_TLS("В профиле Hysteria2 отключена стандартная проверка сертификата")
}

internal sealed interface SingboxLink {
    class Valid(
        val label: String,
        val outbound: JsonObject,
        val spiderX: String?,
        val certificatePin: String?,
        val warnings: Set<SingboxWarning>
    ) : SingboxLink

    class Invalid(val reason: SingboxLinkError) : SingboxLink
}

internal object SingboxLinkParser {
    fun recognizes(link: String): Boolean =
        listOf("vless://", "hy2://", "hysteria2://").any { link.startsWith(it, ignoreCase = true) }

    fun parse(link: String): SingboxLink {
        return try {
            val uri = URI(link)
            val scheme = uri.scheme?.lowercase()
            val server = requireNotNull(uri.host).removeSurrounding("[", "]")
            val port = if (uri.port == -1 && scheme != "vless") 443 else uri.port
            require(port in 1..65535)
            require(uri.rawAuthority?.endsWith(':') != true)
            require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")
            val auth = uri.rawUserInfo?.let(::decodeUriComponent).orEmpty()
            val label = uri.rawFragment?.let(::decodeUriComponent)?.takeIf { it.isNotBlank() }
                ?: if (scheme == "vless") "VLESS" else "Hysteria2"
            when (scheme) {
                "vless" -> vless(server, port, auth, label, query(uri, vlessKeys))
                "hy2", "hysteria2" -> hysteria(server, port, auth, label, query(uri, hysteriaKeys))
                else -> SingboxLink.Invalid(SingboxLinkError.UNSUPPORTED)
            }
        } catch (_: UnsupportedLink) {
            SingboxLink.Invalid(SingboxLinkError.UNSUPPORTED)
        } catch (_: Exception) {
            SingboxLink.Invalid(SingboxLinkError.INVALID)
        }
    }

    private fun vless(
        server: String, port: Int, auth: String, label: String, query: Map<String, String>
    ): SingboxLink.Valid {
        require(auth.isNotEmpty())
        supported(query["encryption"].orEmpty() in setOf("", "none"))
        val security = query["security"] ?: "none"
        supported(security in setOf("none", "tls", "reality"))
        val transport = query["type"] ?: "tcp"
        val raw = transport in setOf("tcp", "raw")
        supported(transport != "quic" || security == "tls")
        val flow = query["flow"].orEmpty()
        supported(flow.isEmpty() || (flow == "xtls-rprx-vision" && raw && security != "none"))
        val spiderX = query["spx"]
        val pbk = query["pbk"]
        val sid = query["sid"].orEmpty().trim().lowercase()
        require(security == "reality" || (pbk == null && query["sid"] == null && spiderX == null))
        val realityKey = pbk?.let(::normalizeRealityKey)
        if (security == "reality") {
            require(realityKey != null)
            require(sid.length <= 16 && sid.length % 2 == 0 && sid.all { it in hexDigits })
        }
        if (raw) {
            supported(query["headerType"].orEmpty() in setOf("", "none"))
            supported(query["path"] == null && query["host"] == null && query["serviceName"] == null)
        }
        supported(query["ws-headers"] == null || transport in setOf("ws", "httpupgrade"))
        supported((query["ed"] == null && query["eh"] == null) || transport == "ws")
        val fingerprint = query["fp"]?.takeUnless { security == "reality" && it.isBlank() }
            ?.lowercase() ?: if (security == "reality") "chrome" else null
        val serverName = if (security == "reality") query["sni"]?.takeIf(String::isNotBlank) ?: server else query["sni"]
        require(fingerprint == null || (security != "none" && fingerprint in fingerprints))
        require(security != "none" || (query["sni"] == null && query["alpn"] == null))
        val outbound = buildJsonObject {
            put("type", "vless")
            put("tag", "proxy")
            put("server", server)
            put("server_port", port)
            put("uuid", auth)
            if (flow.isNotEmpty()) put("flow", flow)
            if (security != "none") put("tls", buildJsonObject {
                put("enabled", true)
                optional("server_name", serverName)
                query["alpn"]?.let { put("alpn", csv(it)) }
                if (fingerprint != null) put("utls", buildJsonObject {
                    put("enabled", true)
                    put("fingerprint", fingerprint)
                })
                if (security == "reality") put("reality", buildJsonObject {
                    put("enabled", true)
                    put("public_key", requireNotNull(realityKey))
                    put("short_id", sid)
                })
            })
            if (!raw) put("transport", transport(transport, query))
        }
        return SingboxLink.Valid(label, outbound, spiderX, null, emptySet())
    }

    private fun transport(type: String, query: Map<String, String>): JsonObject = buildJsonObject {
        supported(type in setOf("http", "ws", "grpc", "httpupgrade", "quic"))
        supported(query["headerType"].orEmpty() in setOf("", "none"))
        put("type", type)
        supported(query["mode"].orEmpty().let { it.isEmpty() || (type == "grpc" && it == "gun") })
        supported(query["serviceName"] == null || type == "grpc")
        supported(query["path"] == null || type in setOf("http", "ws", "httpupgrade"))
        supported(query["host"] == null || type in setOf("http", "ws", "httpupgrade"))
        optional("path", query["path"])
        optional("service_name", query["serviceName"])
        query["ed"]?.let {
            val bytes = it.toIntOrNull()
            require(bytes != null && bytes >= 0)
            put("max_early_data", bytes)
        }
        optional("early_data_header_name", query["eh"]?.also { require(httpToken.matches(it)) })
        val headers = query["ws-headers"]?.let { Json.decodeFromString<Map<String, String>>(it) }
        query["host"]?.let { host ->
            require(host.isNotBlank())
            when (type) {
                "http" -> put("host", csv(host))
                "ws" -> require(headers?.keys.orEmpty().none { it.equals("Host", true) })
                "httpupgrade" -> put("host", host)
            }
        }
        if (headers != null || (type == "ws" && query["host"] != null)) {
            put("headers", buildJsonObject {
                query["host"]?.takeIf { type == "ws" }?.let { put("Host", it) }
                headers.orEmpty().forEach { (name, value) ->
                    require(httpToken.matches(name) && value.none { it.isISOControl() })
                    put(name, value)
                }
            })
        }
    }

    private fun hysteria(
        server: String, port: Int, auth: String, label: String, query: Map<String, String>
    ): SingboxLink.Valid {
        val obfs = query["obfs"]
        val obfsPassword = query["obfs-password"]
        supported(obfs == null || obfs == "salamander")
        require(if (obfs == null) obfsPassword == null else !obfsPassword.isNullOrEmpty())
        val insecure = when (query["insecure"]) {
            null, "0", "false" -> false
            "1", "true" -> true
            else -> throw IllegalArgumentException()
        }
        val pin = query["pinSHA256"]?.replace(":", "")?.lowercase()
        require(pin == null || (pin.length == 64 && pin.all { it in hexDigits }))
        val outbound = buildJsonObject {
            put("type", "hysteria2")
            put("tag", "proxy")
            put("server", server)
            put("server_port", port)
            put("password", auth)
            for (rate in listOf("up_mbps", "down_mbps")) {
                query[rate]?.let {
                    val mbps = it.toIntOrNull()
                    require(mbps != null && mbps >= 0)
                    put(rate, mbps)
                }
            }
            if (obfs != null) put("obfs", buildJsonObject {
                put("type", obfs)
                put("password", requireNotNull(obfsPassword))
            })
            put("tls", buildJsonObject {
                put("enabled", true)
                put("insecure", insecure)
                optional("server_name", query["sni"])
                put("alpn", csv(query["alpn"] ?: "h3"))
            })
        }
        val warnings = buildSet {
            if (pin != null) add(SingboxWarning.CERTIFICATE_PIN)
            if (insecure) add(SingboxWarning.INSECURE_TLS)
        }
        return SingboxLink.Valid(label, outbound, null, pin, warnings)
    }

    private fun query(uri: URI, known: Set<String>): Map<String, String> = buildMap {
        uri.rawQuery.orEmpty().split('&').forEach { part ->
            val key = decodeUriComponent(part.substringBefore('='))
            if (key in known) {
                val value = decodeUriComponent(part.substringAfter('=', ""))
                require(key !in this || get(key) == value)
                put(key, value)
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.optional(key: String, value: String?) {
        if (value != null) {
            require(value.isNotBlank())
            put(key, value)
        }
    }

    private fun csv(value: String) = kotlinx.serialization.json.JsonArray(
        value.split(',').map { part ->
            val element = part.trim()
            require(element.isNotEmpty())
            kotlinx.serialization.json.JsonPrimitive(element)
        }
    )

    private fun supported(condition: Boolean) {
        if (!condition) throw UnsupportedLink()
    }

    private class UnsupportedLink : IllegalArgumentException()
    private fun normalizeRealityKey(value: String): String {
        val key = value.trim()
        require(urlRealityKey.matches(key) || standardRealityKey.matches(key))
        val decoder = if ('+' in key || '/' in key) Base64.getDecoder() else Base64.getUrlDecoder()
        val bytes = decoder.decode(key)
        require(bytes.size == 32)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private val urlRealityKey = Regex("[A-Za-z0-9_-]{43}=?")
    private val standardRealityKey = Regex("[A-Za-z0-9+/]{43}=?")
    private val httpToken = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private const val hexDigits = "0123456789abcdefABCDEF"
    private val fingerprints = setOf(
        "chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized",
        "chrome_psk", "chrome_psk_shuffle", "chrome_padding_psk_shuffle", "chrome_pq", "chrome_pq_psk"
    )
    private val vlessKeys = setOf(
        "security", "pbk", "sid", "sni", "fp", "flow", "type", "spx", "support-x25519mlkem768", "encryption", "alpn",
        "headerType", "host", "path", "serviceName", "mode", "ed", "eh", "ws-headers"
    )
    private val hysteriaKeys = setOf("obfs", "obfs-password", "alpn", "sni", "pinSHA256", "insecure", "up_mbps", "down_mbps")
}

internal fun decodeUriComponent(raw: String): String = buildString(raw.length) {
    var index = 0
    while (index < raw.length) {
        if (raw[index] != '%') {
            append(raw[index++])
            continue
        }
        val start = index
        while (index < raw.length && raw[index] == '%') {
            require(index + 2 < raw.length)
            index += 3
        }
        val bytes = ByteArray((index - start) / 3) { offset ->
            val high = raw[start + offset * 3 + 1].digitToInt(16)
            val low = raw[start + offset * 3 + 2].digitToInt(16)
            ((high shl 4) or low).toByte()
        }
        append(bytes.decodeToString(throwOnInvalidSequence = true))
    }
}
