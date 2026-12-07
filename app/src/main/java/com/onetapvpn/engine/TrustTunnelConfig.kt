package com.onetapvpn.engine

import com.akuleshov7.ktoml.TomlInputConfig
import com.akuleshov7.ktoml.TomlOutputConfig
import com.akuleshov7.ktoml.writers.TomlWriter
import com.akuleshov7.ktoml.tree.nodes.TomlFile
import com.akuleshov7.ktoml.parsers.TomlParser
import com.akuleshov7.ktoml.tree.nodes.TableType
import com.akuleshov7.ktoml.tree.nodes.TomlArrayOfTablesElement
import com.akuleshov7.ktoml.tree.nodes.TomlKeyValueArray
import com.akuleshov7.ktoml.tree.nodes.TomlKeyValuePrimitive
import com.akuleshov7.ktoml.tree.nodes.TomlNode
import com.akuleshov7.ktoml.tree.nodes.TomlStubEmptyNode
import com.akuleshov7.ktoml.tree.nodes.TomlTable
import com.akuleshov7.ktoml.tree.nodes.pairs.keys.TomlKey
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlArray
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlBasicString
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlLiteralString
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlLong
import com.akuleshov7.ktoml.tree.nodes.pairs.values.TomlValue

internal sealed interface TrustTunnelConfigResult {
    class Ready(val toml: String) : TrustTunnelConfigResult

    enum class Invalid : TrustTunnelConfigResult {
        EMPTY, MALFORMED_TOML, INVALID_STRUCTURE
    }
}

private val parser = TomlParser(TomlInputConfig(allowEmptyValues = false, allowNullValues = false))
private val vpnModes = setOf("general", "selective")
private val upstreamProtocols = setOf("auto", "http2", "http3")
private val defaultTun = """
    [listener.tun]
    included_routes = ["0.0.0.0/0", "2000::/3"]
    excluded_routes = ["10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"]
    mtu_size = 1350
""".trimIndent()

internal fun buildTrustTunnelConfig(decodedToml: String): TrustTunnelConfigResult {
    if (decodedToml.isBlank()) return TrustTunnelConfigResult.Invalid.EMPTY

    val root = parseConfig(decodedToml) ?: return TrustTunnelConfigResult.Invalid.MALFORMED_TOML
    val sections = inspectConfig(root) ?: return TrustTunnelConfigResult.Invalid.INVALID_STRUCTURE
    if (sections.hasMode && sections.hasTun) return TrustTunnelConfigResult.Ready(decodedToml)

    val completedToml = buildString {
        if (!sections.hasMode) appendLine("vpn_mode = \"general\"")
        append(decodedToml)
        if (!sections.hasTun) {
            append("\n\n")
            appendLine(defaultTun)
        }
    }
    val completed = parseConfig(completedToml)?.let(::inspectConfig)
    return if (completed?.hasMode == true && completed.hasTun) {
        TrustTunnelConfigResult.Ready(completedToml)
    } else {
        TrustTunnelConfigResult.Invalid.INVALID_STRUCTURE
    }
}

private class ConfigSections(val hasMode: Boolean, val hasTun: Boolean)

private fun inspectConfig(root: TomlNode): ConfigSections? {
    if (root.hasDuplicateKeys()) return null

    val endpoint = root.child("endpoint").asTable() ?: return null
    if (endpoint.child("hostname").value().asString().isNullOrBlank() ||
        endpoint.child("username").value().asString() == null ||
        endpoint.child("password").value().asString() == null ||
        endpoint.child("upstream_protocol").value().asString() !in upstreamProtocols ||
        endpoint.child("addresses").value().asStringList()?.any { it.isNotBlank() } != true
    ) return null

    val dns = endpoint.child("dns_upstreams")
    if (dns != null && dns.value().asStringList() == null) return null
    val mode = root.child("vpn_mode")
    if (mode != null && mode.value().asString() !in vpnModes) return null

    val listener = root.child("listener")
    val listenerTable = listener.asTable()
    if (listener != null && listenerTable == null) return null
    if (listenerTable?.child("socks") != null) return null

    val tun = listenerTable?.child("tun")
    if (tun == null) return ConfigSections(hasMode = mode != null, hasTun = false)
    val tunTable = tun.asTable() ?: return null
    val mtu = (tunTable.child("mtu_size").value() as? TomlLong)?.content as? Long
    if (mtu == null || mtu !in 1L..Int.MAX_VALUE.toLong() ||
        tunTable.child("included_routes").value().asStringList() == null ||
        tunTable.child("excluded_routes").value().asStringList() == null
    ) return null
    return ConfigSections(hasMode = mode != null, hasTun = true)
}

private fun TomlNode.child(name: String): TomlNode? =
    children.firstOrNull { it !is TomlStubEmptyNode && it.name == name }

private fun TomlNode?.asTable(): TomlTable? = (this as? TomlTable)?.takeIf { it.type == TableType.PRIMITIVE }

private fun TomlNode?.value(): TomlValue? = when (this) {
    is TomlKeyValuePrimitive -> value
    is TomlKeyValueArray -> value
    else -> null
}

private fun TomlValue?.asString(): String? = when (this) {
    is TomlBasicString, is TomlLiteralString -> content as String
    else -> null
}

private fun TomlValue?.asStringList(): List<String>? {
    val elements = (this as? TomlArray)?.parse() ?: return null
    return elements.map { (it as? TomlValue).asString() ?: return null }
}

private fun TomlNode.hasDuplicateKeys(): Boolean {
    val keys = HashSet<String>()
    return children.any { child ->
        val named = child !is TomlStubEmptyNode && child !is TomlArrayOfTablesElement
        (named && !keys.add(child.name)) || child.hasDuplicateKeys()
    }
}

private fun parseConfig(text: String): TomlNode? = try {
    val lines = text.lines()
    val root = parser.parseLines(lines.asSequence())
    val listener = root.child("listener").asTable()
    val inlineTables = listOfNotNull(
        listOf("endpoint").takeIf { root.child("endpoint").asTable().isInline(lines) },
        listOf("listener").takeIf { listener.isInline(lines) },
        listOf("listener", "tun").takeIf { listener?.child("tun").asTable().isInline(lines) }
    )
    root.takeIf { hasUniqueTableHeaders(lines, inlineTables) }
} catch (_: Exception) {
    // Parser exceptions can include the input, so only their category leaves this boundary.
    null
}

private fun TomlTable?.isInline(lines: List<String>): Boolean =
    this != null && !isSynthetic && lines.getOrNull(lineNo - 1)?.trimStart()?.startsWith('[') == false

// ktoml merges repeated table headers in its tree. Track declarations before relying on that tree.
private fun hasUniqueTableHeaders(lines: List<String>, inlineTables: List<List<String>>): Boolean {
    val tables = HashSet<Pair<List<String>, List<Int>>>()
    val arrayEntries = HashMap<Pair<List<String>, List<Int>>, Int>()
    var multilineDelimiter: String? = null
    var arrayDepth = 0

    for ((index, line) in lines.withIndex()) {
        val trimmed = line.trimStart()
        if (multilineDelimiter == null && arrayDepth == 0 && trimmed.startsWith('[')) {
            val isArray = trimmed.startsWith("[[")
            val type = if (isArray) TableType.ARRAY else TableType.PRIMITIVE
            val path = TomlTable(trimmed, index + 1, type).tablesList.map { TomlKey(it, index + 1).last() }
            // TOML inline tables are self-contained, including their descendants.
            if (inlineTables.any { path.take(it.size) == it }) return false
            val scope = mutableListOf<Int>()
            for (size in 1 until path.size) {
                arrayEntries[path.take(size) to scope.toList()]?.let(scope::add)
            }
            val table = path to scope.toList()
            if (isArray) {
                if (table in tables) return false
                arrayEntries[table] = index
            } else if (table in arrayEntries || !tables.add(table)) {
                return false
            }
            continue
        }

        var delimiter = multilineDelimiter
        var cursor = 0
        while (cursor < line.length) {
            val char = line[cursor]
            when {
                delimiter?.first() == '"' && char == '\\' -> cursor++
                delimiter != null && line.startsWith(delimiter, cursor) -> {
                    cursor += delimiter.length - 1
                    if (delimiter.length == 3) {
                        while (line.getOrNull(cursor + 1) == delimiter.first()) cursor++
                    }
                    delimiter = null
                }
                delimiter != null -> Unit
                char == '#' -> break
                char == '\'' || char == '"' -> {
                    val triple = char.toString().repeat(3)
                    delimiter = if (line.startsWith(triple, cursor)) triple else char.toString()
                    cursor += delimiter.length - 1
                }
                char == '[' -> arrayDepth++
                char == ']' -> arrayDepth--
            }
            cursor++
        }
        multilineDelimiter = delimiter?.takeIf { it.length == 3 }
    }
    return true
}


internal fun trustTunnelProbeEndpoints(decodedToml: String): List<java.net.InetSocketAddress> {
    val endpoint = parseConfig(decodedToml)?.child("endpoint").asTable() ?: return emptyList()
    return endpoint.child("addresses").value().asStringList().orEmpty().mapNotNull { address ->
        val uri = runCatching { java.net.URI("tcp://$address") }.getOrNull() ?: return@mapNotNull null
        val host = uri.host?.removeSurrounding("[", "]") ?: return@mapNotNull null
        if (uri.rawUserInfo != null || !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null ||
            uri.rawFragment != null || uri.port !in 1..65535) return@mapNotNull null
        java.net.InetSocketAddress.createUnresolved(host, uri.port)
    }
}


internal fun addTrustTunnelRouteExclusions(toml: String, extraRoutes: List<String>): String {
    if (extraRoutes.isEmpty()) return toml
    val root = parseConfig(toml) as? TomlFile ?: return toml
    val tun = root.child("listener").asTable()?.child("tun").asTable() ?: return toml
    val routesNode = tun.child("excluded_routes") ?: return toml
    val routes = routesNode.value() as? TomlArray ?: return toml
    val existing = routes.parse()
    val names = existing.mapNotNull { (it as? TomlValue).asString() }.toSet()
    val additions = extraRoutes.filterNot(names::contains).distinct()
    if (additions.isEmpty()) return toml

    routes.content = existing + additions.map { TomlBasicString(""" "$it" """.trim(), routesNode.lineNo) }
    val output = TomlOutputConfig()
    val merged = runCatching { TomlWriter(output).writeToString(root) }.getOrNull() ?: return toml
    return merged.takeIf { parseConfig(it)?.let(::inspectConfig)?.hasTun == true } ?: toml
}
