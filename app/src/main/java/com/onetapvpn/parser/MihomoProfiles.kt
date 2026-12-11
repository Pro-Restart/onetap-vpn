package com.onetapvpn.parser

import com.onetapvpn.routing.SiteBypassSettings
import com.onetapvpn.routing.RoscomRuleSets
import java.io.File

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.common.FlowStyle

internal object MihomoProfiles {
    const val TUN_ADDRESS = "172.19.0.1"
    const val TUN_DNS = "172.19.0.2"
    const val MTU = 1400
    const val MAX_INPUT_BYTES = 1024 * 1024

    private val proxyNames = mapOf("vless" to "VLESS", "hysteria2" to "Hysteria2", "mieru" to "Mieru")
    private val yamlMarker = Regex("""(?m)^\s*(?:["']proxies["']|proxies)\s*:""")
    private val yamlReader = LoadSettings.builder().setMaxAliasesForCollections(0)
        .setCodePointLimit(MAX_INPUT_BYTES).build()
    private val yamlWriter = DumpSettings.builder().setDefaultFlowStyle(FlowStyle.BLOCK).build()

    data class Subscription(val proxies: List<ServerProfile>, val rejected: Int)

    fun subscription(input: String): Subscription? {
        val root = readYaml(input) as? Map<*, *>
        if (root == null || !root.containsKey("proxies")) {
            return if (yamlMarker.containsMatchIn(input)) Subscription(emptyList(), 1) else null
        }
        val entries = root["proxies"] as? List<*> ?: return Subscription(emptyList(), 1)
        val valid = entries.mapNotNull { entry ->
            runCatching {
                val source = entry as Map<*, *>
                sanitize(source) to (source["name"] as? String)?.takeIf(String::isNotBlank)
            }.getOrNull()
        }
        return Subscription(valid.mapIndexed { i, (proxy, name) -> profile(proxy, i + 1, name) }, entries.size - valid.size)
    }

    fun recognizes(link: String): Boolean = scheme(link) in proxyNames || scheme(link) in setOf("hy2", "mierus")

    fun fromLink(link: String, firstIndex: Int = 1): List<ServerProfile> = runCatching {
        require(link.length <= MAX_INPUT_BYTES)
        val endpoint = link.substringBefore('#')
        val name = uriProfileName(link)
        val raw = when (scheme(endpoint)) {
            "mieru" -> if ('@' in endpoint.substringAfter("://")) simpleMieru(URI(endpoint)) else MieruShare.decode(endpoint)
            "mierus" -> simpleMieru(URI(endpoint))
            "vless" -> listOf(vless(URI(endpoint)))
            "hysteria2", "hy2" -> listOf(hysteria(URI(endpoint)))
            else -> emptyList()
        }
        raw.mapNotNull { runCatching { sanitize(it) }.getOrNull() }
            .mapIndexed { index, proxy -> profile(proxy, firstIndex + index, name) }
    }.getOrDefault(emptyList())

    fun config(payload: String, sites: SiteBypassSettings = SiteBypassSettings(),
        cachedRules: Map<String, File> = emptyMap()): String? {
        val proxy = runCatching { sanitize(readYaml(payload) as Map<*, *>) }.getOrNull() ?: return null
        val bootstrap = sites.routing.localDns + "#DIRECT"
        val remote = sites.routing.remoteDns + "#PROXY"
        val providers = RoscomRuleSets.providers(cachedRules)
        return dump(linkedMapOf(
            "mode" to "rule",
            "ipv6" to false,
            "log-level" to "silent",
            "tun" to linkedMapOf(
                "enable" to true,
                "stack" to "gvisor",
                "auto-route" to false,
                "auto-detect-interface" to false,
                "mtu" to MTU,
                "dns-hijack" to listOf("any:53")
            ),
            "dns" to linkedMapOf(
                "enable" to true,
                "ipv6" to false,
                "use-system-hosts" to false,
                "enhanced-mode" to (if (sites.routing.fakeDns) "fake-ip" else "redir-host"),
                "fake-ip-range" to "$TUN_ADDRESS/16",
                "fake-ip-range6" to "",
                "fake-ip-filter" to emptyList<String>(),
                "default-nameserver" to listOf("https://77.88.8.8/dns-query#DIRECT"),
                "proxy-server-nameserver" to listOf(bootstrap),
                "direct-nameserver" to listOf(bootstrap),
                "nameserver-policy" to sites.nameserverPolicy(bootstrap, remote),
                "nameserver" to listOf(remote)
            ),
            "proxies" to listOf(proxy),
            "proxy-groups" to listOf(mapOf("name" to "PROXY", "type" to "select", "proxies" to listOf("onetap"))),
            "rules" to RoscomRuleSets.rules(sites, providers.keys)
        ).apply {
            if (providers.isNotEmpty()) put("rule-providers", providers)
        })
    }

    private fun profile(proxy: Map<String, Any>, index: Int, name: String? = null): ServerProfile {
        val label = name ?: "Сервер $index"
        return ServerProfile(Engine.MIHOMO, dump(proxy), label)
    }

    private fun sanitize(source: Map<*, *>): Map<String, Any> {
        val type = source.text("type").lowercase()
        val proxy = linkedMapOf<String, Any>("name" to "onetap", "type" to type, "server" to source.text("server").removeSurrounding("[", "]"))
        require((proxy["server"] as String).none { it.isWhitespace() || it in "/?#@" })
        if (type != "mieru" || source.containsKey("port")) proxy["port"] = port(source["port"])
        when (type) {
            "vless" -> {
                val uuid = source.text("uuid")
                require(UUID.fromString(uuid).toString().equals(uuid, ignoreCase = true))
                proxy["uuid"] = uuid
                proxy["udp"] = source["udp"] as? Boolean ?: true
                copyStrings(source, proxy, "flow", "servername", "client-fingerprint", "encryption", "packet-encoding")
                (source["tls"] as? Boolean)?.let { proxy["tls"] = it }
                source["network"]?.let {
                    require(it is String && it in setOf("tcp", "ws", "grpc", "http", "h2"))
                    proxy["network"] = it
                }
                (source["reality-opts"] as? Map<*, *>)?.let { reality ->
                    val key = reality.text("public-key")
                    require(Base64.getUrlDecoder().decode(key).size == 32)
                    val options = linkedMapOf<String, Any>("public-key" to key)
                    copyStrings(reality, options, "short-id")
                    (reality["support-x25519mlkem768"] as? Boolean)?.let {
                        options["support-x25519mlkem768"] = it
                    }
                    proxy["tls"] = true
                    proxy["reality-opts"] = options
                }
                copyTransportOptions(source, proxy)
                copyAlpn(source, proxy)
            }
            "hysteria2" -> {
                proxy["password"] = source.text("password")
                if (source.containsKey("obfs")) {
                    require(source["obfs"] == "salamander")
                    proxy["obfs"] = "salamander"
                    proxy["obfs-password"] = source.text("obfs-password")
                }
                copyStrings(source, proxy, "sni", "ports", "hop-interval", "up", "down")
                copyAlpn(source, proxy)
            }
            "mieru" -> {
                val transport = source.text("transport").uppercase()
                require(transport in setOf("TCP", "UDP"))
                proxy["transport"] = transport
                proxy["username"] = source.text("username")
                proxy["password"] = source.text("password")
                proxy["udp"] = source["udp"] as? Boolean ?: true
                val range = source["port-range"] as? String
                require(proxy.containsKey("port") != (range != null))
                if (range != null) {
                    val bounds = range.split('-')
                    require(bounds.size == 2 && port(bounds[0]) <= port(bounds[1]))
                    proxy["port-range"] = range
                }
                copyStrings(source, proxy, "multiplexing", "handshake-mode", "traffic-pattern")
                (proxy["multiplexing"] as? String)?.let { level ->
                    val normalized = "MULTIPLEXING_" + level.uppercase().removePrefix("MULTIPLEXING_")
                    require(normalized in MieruShare.multiplexing)
                    proxy["multiplexing"] = normalized
                }
                require(proxy["handshake-mode"] == null || proxy["handshake-mode"] in MieruShare.handshakeModes)
            }
            else -> error("unsupported proxy")
        }
        require(source["skip-cert-verify"] != true)
        return proxy
    }

    private fun copyTransportOptions(source: Map<*, *>, proxy: MutableMap<String, Any>) {
        val network = proxy["network"]
        if (network == "ws") {
            val ws = source["ws-opts"] as? Map<*, *> ?: return
            val options = linkedMapOf<String, Any>()
            copyStrings(ws, options, "path")
            (ws["headers"] as? Map<*, *>)?.let { headers ->
                require(headers.all { it.key is String && it.value is String })
                options["headers"] = headers
            }
            proxy["ws-opts"] = options
        }
        if (network == "grpc") {
            val grpc = source["grpc-opts"] as? Map<*, *> ?: return
            proxy["grpc-opts"] = mapOf("grpc-service-name" to grpc.text("grpc-service-name"))
        }
        if (network == "http" || network == "h2") {
            val key = if (network == "http") "http-opts" else "h2-opts"
            (source[key] as? Map<*, *>)?.let { options ->
                val selected = linkedMapOf<String, Any>()
                copyStrings(options, selected, "method")
                for (field in listOf("host", "path")) options[field]?.let { value ->
                    require(value is String || (value is List<*> && value.all { it is String }))
                    selected[field] = value
                }
                proxy[key] = selected
            }
        }
    }

    private fun vless(uri: URI): Map<String, Any> {
        val q = query(uri)
        val security = q.value("security") ?: "none"
        require(security in setOf("none", "tls", "reality"))
        val proxy = endpoint(uri, "vless")
        proxy["uuid"] = decode(requireNotNull(uri.rawUserInfo))
        proxy["tls"] = security != "none"
        proxy["network"] = q.value("type")?.let { if (it == "raw") "tcp" else it } ?: "tcp"
        q.mapTo(proxy, "flow" to "flow", "sni" to "servername", "fp" to "client-fingerprint",
            "encryption" to "encryption", "packetEncoding" to "packet-encoding")
        q.value("alpn")?.let { proxy["alpn"] = it.split(',').filter(String::isNotBlank) }
        if (security == "reality") {
            val reality = linkedMapOf<String, Any>("public-key" to requireNotNull(q.value("pbk")))
            q.value("sid")?.let { reality["short-id"] = it }
            q.value("support-x25519mlkem768")?.let { reality["support-x25519mlkem768"] = flag(it) }
            proxy["reality-opts"] = reality
        }
        when (proxy["network"]) {
            "ws" -> proxy["ws-opts"] = buildMap {
                q.value("path")?.let { put("path", it) }
                q.value("host")?.let { put("headers", mapOf("Host" to it)) }
            }
            "grpc" -> q.value("serviceName")?.let { proxy["grpc-opts"] = mapOf("grpc-service-name" to it) }
            "http", "h2" -> {
                val h2 = proxy["network"] == "h2"
                proxy[if (h2) "h2-opts" else "http-opts"] = buildMap {
                    q.value("path")?.let { put("path", if (h2) it else listOf(it)) }
                    if (h2) q.value("host")?.let { put("host", it.split(',')) }
                }
            }
        }
        require(!flag(q.value("allowInsecure")))
        return proxy
    }

    private fun hysteria(uri: URI): Map<String, Any> {
        val q = query(uri)
        val proxy = endpoint(uri, "hysteria2")
        proxy["password"] = decode(requireNotNull(uri.rawUserInfo))
        q.mapTo(proxy, "sni" to "sni", "obfs" to "obfs", "obfs-password" to "obfs-password",
            "mport" to "ports", "upmbps" to "up", "downmbps" to "down")
        q.value("alpn")?.let { proxy["alpn"] = it.split(',').filter(String::isNotBlank) }
        require(!flag(q.value("insecure")))
        return proxy
    }

    private fun simpleMieru(uri: URI): List<Map<String, Any>> {
        val q = query(uri)
        val userInfo = requireNotNull(uri.rawUserInfo).split(':', limit = 2)
        require(userInfo.size == 2)
        val ports = q["port"].orEmpty().ifEmpty { listOf(uri.port.toString()) }
        val protocols = q["protocol"].orEmpty().ifEmpty {
            List(ports.size) { q.value("transport") ?: "TCP" }
        }
        require(ports.size == protocols.size)
        return ports.zip(protocols).map { (binding, transport) ->
            val proxy = linkedMapOf<String, Any>(
                "type" to "mieru", "server" to host(uri), "transport" to transport,
                "username" to decode(userInfo[0]), "password" to decode(userInfo[1])
            )
            if ('-' in binding) proxy["port-range"] = binding else proxy["port"] = port(binding)
            q.mapTo(proxy, "multiplexing" to "multiplexing", "handshake-mode" to "handshake-mode",
                "traffic-pattern" to "traffic-pattern")
            proxy
        }
    }

    private fun endpoint(uri: URI, type: String) = linkedMapOf<String, Any>(
        "type" to type, "server" to host(uri), "port" to port(if (uri.port == -1) 443 else uri.port)
    )

    private fun host(uri: URI) = requireNotNull(uri.host).removeSurrounding("[", "]")
    private fun scheme(link: String) = link.substringBefore("://").lowercase()
    private fun flag(value: String?) = value == "1" || value.equals("true", ignoreCase = true)
    private fun port(value: Any?): Int = requireNotNull(value?.toString()?.toIntOrNull()).also {
        require(it in 1..65535)
    }

    private fun query(uri: URI): Map<String, List<String>> =
        uri.rawQuery.orEmpty().split('&').filter(String::isNotEmpty).map {
            val (key, value) = it.split('=', limit = 2).let { parts -> parts[0] to parts.getOrElse(1) { "" } }
            decode(key) to decode(value)
        }.groupBy({ it.first }, { it.second })

    private fun Map<String, List<String>>.value(key: String) = this[key]?.firstOrNull()
    private fun Map<String, List<String>>.mapTo(target: MutableMap<String, Any>, vararg keys: Pair<String, String>) {
        for ((key, dest) in keys) value(key)?.takeIf(String::isNotBlank)?.let { target[dest] = it }
    }

    private fun Map<*, *>.text(key: String) = requireNotNull((this[key] as? String)?.takeIf(String::isNotBlank))
    private fun decode(value: String) = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    private fun readYaml(input: String): Any? = runCatching { Load(yamlReader).loadFromString(input) }.getOrNull()
    private fun dump(map: Map<String, Any>) = Dump(yamlWriter).dumpToString(map)

    private fun copyStrings(source: Map<*, *>, target: MutableMap<String, Any>, vararg keys: String) {
        for (key in keys) (source[key] as? String)?.let { target[key] = it }
    }

    private fun copyAlpn(source: Map<*, *>, target: MutableMap<String, Any>) {
        source["alpn"]?.let {
            require(it is List<*> && it.all { value -> value is String && value.isNotBlank() })
            target["alpn"] = it
        }
    }
}
