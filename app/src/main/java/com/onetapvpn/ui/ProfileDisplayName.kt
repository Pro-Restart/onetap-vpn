package com.onetapvpn.ui

import com.onetapvpn.model.Engine

internal const val BYPASS_LABEL = "Обход белых"
internal const val FAST_WIREGUARD_LABEL = "WireGuard · Самый быстрый"
internal const val TRUST_TUNNEL_LABEL = "TrustTunnel · Основной"

private val numberedProxy = Regex("""Mihomo · (?:VLESS|Hysteria2|Mieru) (\d+)""", RegexOption.IGNORE_CASE)
private val generatedProfile = Regex(
    Engine.entries.joinToString("|", "(?:", ")") { it.name } + """\s*·\s*[0-9a-f]{4,}""",
    RegexOption.IGNORE_CASE
)
private val freeTurnLabel = Regex("""^FreeTurn(?:\s+(Relay|Direct))?(?:\s*·.*)?$""", RegexOption.IGNORE_CASE)
private val spacing = Regex("""[\s\p{Z}\p{Cc}]+""")
private val invisibleFormatting = Regex("""[\u200B\u200E\u200F\u202A-\u202E\u2066-\u2069\uFEFF]""")
private val trailingId = """(?:id(?:\s*[:=#]\s*|\s+)[\w-]+|(?=[0-9a-f]*[0-9])(?=[0-9a-f]*[a-f])[0-9a-f]{4,}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})"""
private val trailingMetadata = Regex(
    """(?:\(\s*(?:RUS|RU|$trailingId)\s*\)|\[\s*(?:RUS|RU|$trailingId)\s*\]|[\s·|_-]+(?:$trailingId|vless|hysteria2|hy2|mieru|xray(?:_in)?|mobilka))\s*$""",
    RegexOption.IGNORE_CASE
)

internal fun cleanTunnelLabel(label: String): String {
    var name = spacing.replace(invisibleFormatting.replace(label, ""), " ")
        .trim(' ', '·', '|', '-', '_')
    while (true) {
        val shortened = trailingMetadata.replace(name, "").trimEnd(' ', '·', '|', '-', '_')
        if (shortened == name) return name
        name = shortened
    }
}

internal fun profileDisplayName(label: String): String {
    val name = cleanTunnelLabel(label)
    val index = numberedProxy.matchEntire(name)?.groupValues?.get(1)
    if (index != null) return "Сервер $index"
    if (name.equals("TrustTunnel", true) ||
        generatedProfile.matches(label.trim()) && label.trim().startsWith("TrustTunnel", true)) return TRUST_TUNNEL_LABEL
    if (generatedProfile.matches(label.trim())) return "Сервер"
    freeTurnLabel.matchEntire(name)?.let {
        return if (it.groupValues[1].equals("Direct", true)) FAST_WIREGUARD_LABEL else BYPASS_LABEL
    }
    return name.ifBlank { "Сервер" }
}
