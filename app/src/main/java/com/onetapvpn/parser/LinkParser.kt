package com.onetapvpn.parser

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import java.net.URLDecoder
import java.util.UUID

object LinkParser {
    internal data class ImportReport(
        val profiles: List<ServerProfile>,
        val freeTurnErrors: List<FreeTurnImportError>,
        val mihomoRejected: Int = 0
    )

    private val separator = Regex("""\r?\n|,(?=\s*[A-Za-z][A-Za-z0-9+.-]*://)""")
    private val unsupported = setOf("vmess", "trojan", "ss", "ssr", "hysteria", "tuic")

    fun parse(content: String): List<ServerProfile> = parseWithReport(content).profiles

    internal fun parseWithReport(content: String): ImportReport {
        MihomoProfiles.subscription(content.removePrefix("\uFEFF"))?.let {
            return ImportReport(it.proxies, emptyList(), it.rejected)
        }
        val profiles = mutableListOf<ServerProfile>()
        val errors = mutableListOf<FreeTurnImportError>()
        var mihomoRejected = 0
        var mihomoCount = 0
        for (fragment in content.splitToSequence(separator)) {
            val link = fragment.trim().removePrefix("\uFEFF")
            if (link.startsWith(FreeTurnLinkParser.SCHEME, ignoreCase = true)) {
                when (val result = FreeTurnLinkParser.parse(link)) {
                    is FreeTurnImport.Valid -> profiles.add(ServerProfile(Engine.FREETURN, link, result.profile.mode.label))
                    is FreeTurnImport.Invalid -> errors.add(result.error)
                }
            } else if (FreeTurnLinkParser.isBareCall(link)) {
                errors.add(FreeTurnImportError.MISSING)
            } else if (MihomoProfiles.recognizes(link)) {
                val imported = MihomoProfiles.fromLink(link, mihomoCount + 1)
                if (imported.isEmpty()) {
                    mihomoRejected++
                } else {
                    mihomoCount += imported.size
                    profiles.addAll(imported)
                }
            } else if (link.substringBefore("://").lowercase() in unsupported) {
                mihomoRejected++
            } else {
                detect(link)?.let(profiles::add)
            }
        }
        return ImportReport(profiles, errors, mihomoRejected)
    }

    fun detect(link: String): ServerProfile? {
        if (MihomoProfiles.recognizes(link)) return MihomoProfiles.fromLink(link).firstOrNull()
        if (link.startsWith(FreeTurnLinkParser.SCHEME, ignoreCase = true)) {
            val parsed = FreeTurnLinkParser.parse(link) as? FreeTurnImport.Valid ?: return null
            return ServerProfile(Engine.FREETURN, link, parsed.profile.mode.label)
        }
        val lower = link.lowercase()

        val engine = when {
            // TrustTunnel
            lower.startsWith("tt://") -> Engine.TRUSTTUNNEL

            // AmneziaWG / обычный WireGuard-конфиг
            lower.startsWith("wg://") -> Engine.AMNEZIA_WG
            lower.startsWith("amnezia://") -> Engine.AMNEZIA_WG
            looksLikeWireguardConfig(link) -> Engine.AMNEZIA_WG

            else -> null
        } ?: return null

        return ServerProfile(
            engine = engine,
            rawLink = link,
            label = extractLabel(link, engine)
        )
    }

    private fun looksLikeWireguardConfig(link: String): Boolean {
        return link.contains("[Interface]", ignoreCase = true) &&
            link.contains("[Peer]", ignoreCase = true)
    }

    private fun extractLabel(link: String, engine: Engine): String {
        val fragmentIndex = link.indexOf('#')
        if (fragmentIndex != -1 && fragmentIndex < link.length - 1) {
            val raw = link.substring(fragmentIndex + 1)
            return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }
        return "${engine.name} · ${UUID.randomUUID().toString().take(4)}"
    }
}
