package com.onetapvpn.ui

import com.onetapvpn.model.Engine

internal const val BYPASS_LABEL = "Обход белых списков"

private val numberedProxy = Regex("""Mihomo · (?:VLESS|Hysteria2|Mieru) (\d+)""")
private val generatedProfile = Regex(Engine.entries.joinToString("|", "(?:", ")") { it.name } + """ · ([0-9a-f]{4})""")
private val freeTurnMode = Regex("""\bFreeTurn(?: (?:Relay|Direct))?\b""", RegexOption.IGNORE_CASE)

internal fun profileDisplayName(label: String): String {
    val index = numberedProxy.matchEntire(label)?.groupValues?.get(1)
    if (index != null) return "Сервер $index"
    val id = generatedProfile.matchEntire(label)?.groupValues?.get(1)
    if (id != null) return "Сервер $id"
    return freeTurnMode.replace(label, BYPASS_LABEL).ifBlank { "Сервер" }
}
