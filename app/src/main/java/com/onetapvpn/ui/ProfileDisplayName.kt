package com.onetapvpn.ui

internal const val BYPASS_LABEL = "Обход белых"
internal const val FAST_WIREGUARD_LABEL = "WireGuard · Самый быстрый"
internal const val TRUST_TUNNEL_LABEL = "TrustTunnel · Основной"

private val lineBreaks = Regex("""[\t\r\n\u0085\u2028\u2029]+""")
private val technicalHash = Regex(
    """(?:(?=[a-f0-9]*\d)(?=[a-f0-9]*[a-f])[a-f0-9]{4,}|[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}|[a-f0-9]{16,})""",
    RegexOption.IGNORE_CASE
)

internal fun profileDisplayName(label: String): String? =
    lineBreaks.replace(label, " ").trim().takeUnless { it.isBlank() || technicalHash.matches(it) }
