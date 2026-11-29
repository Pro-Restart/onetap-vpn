package com.onetapvpn.parser

import java.io.StringReader
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import org.yaml.snakeyaml.nodes.Tag

internal object ClashYamlParser {
    private val proxiesKey = Regex("""(?m)^[ ]*(?:proxies|"proxies"|'proxies')[ \t]*:(?=[ \t\r\n\[]|$)""")
    private val flowProxiesKey = Regex("""(?:^|[{,])[ \t]*(?:proxies|"proxies"|'proxies')[ \t]*:""")
    private val bandwidth = Regex("""(\d+(?:\.\d+)?)[ \t]*([kKmMgGtT]?[bB](?:ps|/s))?""")

    fun recognizes(text: String): Boolean =
        proxiesKey.containsMatchIn(text) || (text.startsWith('{') && flowProxiesKey.containsMatchIn(text))

    fun links(text: String): List<String> {
        val options = LoaderOptions().apply {
            codePointLimit = MAX_SUBSCRIPTION_BYTES
            nestingDepthLimit = 32
            maxAliasesForCollections = 0
        }
        val entries = try {
            // Compose nodes to preserve scalar spelling, including leading zeros in short IDs.
            val root = Yaml(SafeConstructor(options)).compose(StringReader(text)) ?: return emptyList()
            root.fields()["proxies"] as? SequenceNode ?: return emptyList()
        } catch (_: YAMLException) {
            return emptyList()
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        return entries.value.mapNotNull { entry ->
            try {
                link(entry.fields())
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: URISyntaxException) {
                null
            }
        }
    }

    private fun link(fields: Map<String, Node>): String? {
        val type = fields.text("type")
        val auth = when (type) {
            "vless" -> fields.text("uuid")
            "hysteria2" -> fields.text("password")
            else -> return null
        }
        require(!auth.isNullOrEmpty())
        val server = requireNotNull(fields.text("server"))
        val port = fields.text("port")?.toIntOrNull()
        require(port != null && port in 1..65535)
        val authority = URI(requireNotNull(type), null, server, port, null, null, null).rawAuthority
        require(!authority.isNullOrEmpty())
        val parameters = if (type == "vless") vless(fields) else hysteria2(fields)
        val query = parameters.entries.joinToString("&") { (key, value) -> "$key=${encode(value)}" }
        val name = fields.text("name")?.let { "#${encode(it)}" }.orEmpty()
        return "$type://${encode(auth)}@$authority?$query$name"
    }

    private fun vless(fields: Map<String, Node>): Map<String, String> = buildMap {
        val reality = fields.mapping("reality-opts")
        val tls = fields.flag("tls")
        val network = fields.text("network").orEmpty().ifEmpty { "tcp" }
        val ws = if (network == "ws") fields.mapping("ws-opts") else emptyMap()
        val upgrade = ws.flag("v2ray-http-upgrade")
        require(!ws.flag("v2ray-http-upgrade-fast-open"))
        put("type", when {
            upgrade -> "httpupgrade"
            network == "h2" -> "http"
            else -> network
        })
        put("security", when {
            reality.isNotEmpty() -> "reality"
            tls -> "tls"
            else -> "none"
        })
        fields.text("encryption")?.let { put("encryption", it) }
        fields.text("flow")?.let { put("flow", it) }
        if (tls || reality.isNotEmpty()) {
            val serverName = fields.text("servername")?.takeIf(String::isNotBlank)
                ?: fields.text("sni")?.takeIf(String::isNotBlank)
            serverName?.let { put("sni", it) }
            fields.text("client-fingerprint")?.takeIf(String::isNotBlank)?.let { put("fp", it) }
        }
        reality.text("public-key")?.let { put("pbk", it) }
        reality.text("short-id")?.let { put("sid", it) }
        ws.text("path")?.let { put("path", it) }
        ws.text("max-early-data")?.let { put("ed", it) }
        ws.text("early-data-header-name")?.takeIf(String::isNotEmpty)?.let { put("eh", it) }
        val headers = ws.mapping("headers")
        if (headers.isNotEmpty()) put("ws-headers", buildJsonObject {
            for ((name, value) in headers) put(name, value.scalar())
        }.toString())
        if (network == "grpc") {
            fields.mapping("grpc-opts").text("grpc-service-name")?.let { put("serviceName", it) }
        }
    }

    private fun hysteria2(fields: Map<String, Node>): Map<String, String> = buildMap {
        fields.text("sni")?.takeIf(String::isNotBlank)?.let { put("sni", it) }
        fields["alpn"]?.takeUnless { it.tag == Tag.NULL }?.let { alpn ->
            val value = if (alpn is SequenceNode) alpn.value.joinToString(",") { it.scalar() } else alpn.scalar()
            if (value.isNotBlank()) put("alpn", value)
        }
        fields.text("obfs")?.takeIf(String::isNotBlank)?.let { put("obfs", it) }
        fields.text("obfs-password")?.takeIf(String::isNotEmpty)?.let { put("obfs-password", it) }
        put("insecure", if (fields.flag("skip-cert-verify")) "1" else "0")
        fields.text("fingerprint")?.takeIf(String::isNotBlank)?.let { put("pinSHA256", it) }
        fields.text("up")?.let { put("up_mbps", mbps(it)) }
        fields.text("down")?.let { put("down_mbps", mbps(it)) }
    }

    private fun mbps(value: String): String {
        require(value.length <= 48)
        val match = requireNotNull(bandwidth.matchEntire(value.trim()))
        val unit = match.groupValues[2]
        val power = when (unit.firstOrNull()?.lowercaseChar()) {
            'k' -> -3
            'g' -> 3
            't' -> 6
            'm', null -> 0
            else -> -6
        }
        val multiplier = if ('B' in unit) BigDecimal(8) else BigDecimal.ONE
        val rate = match.groupValues[1].toBigDecimal().scaleByPowerOfTen(power).multiply(multiplier)
            .setScale(0, RoundingMode.CEILING)
        require(rate <= BigDecimal(Int.MAX_VALUE))
        return rate.toPlainString()
    }

    private fun Node.fields(): Map<String, Node> = buildMap {
        require(this@fields is MappingNode)
        for (entry in this@fields.value) require(put(entry.keyNode.scalar(), entry.valueNode) == null)
    }

    private fun Node.scalar(): String = (this as? ScalarNode)?.value ?: throw IllegalArgumentException()
    private fun Map<String, Node>.text(key: String) = get(key)?.takeUnless { it.tag == Tag.NULL }?.scalar()
    private fun Map<String, Node>.mapping(key: String) = get(key)?.takeUnless { it.tag == Tag.NULL }?.fields().orEmpty()
    private fun Map<String, Node>.flag(key: String) = when (text(key)?.lowercase()) {
        "true" -> true
        "false", null -> false
        else -> throw IllegalArgumentException()
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
