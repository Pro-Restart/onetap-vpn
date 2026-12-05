package com.onetapvpn.parser

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import java.net.URLDecoder
import java.util.UUID

object LinkParser {

    internal data class ImportReport(
        val profiles: List<ServerProfile>,
        val freeTurnErrors: List<FreeTurnImportError>,
        val unrecognized: Int,
        val mihomoRejected: Int = 0
    )

    fun parse(content: String): List<ServerProfile> = parseWithReport(content).profiles

    internal fun parseWithReport(content: String): ImportReport {
        val yaml = MihomoProfiles.subscription(content.removePrefix("\uFEFF"))
        if (yaml != null) return ImportReport(yaml.proxies, emptyList(), yaml.rejected, yaml.rejected)
        return parseEntries(subscriptionEntries(content), subscription = false)
    }

    internal fun subscriptionEntries(content: String): Sequence<String> = content.lineSequence().flatMap { line ->
        val text = line.trim().removePrefix("\uFEFF")
        if (text.startsWith('#')) sequenceOf(text)
        else text.splitToSequence(uriSeparator).flatMap {
            if (MihomoProfiles.recognizes(it.trim()) || isSubscriptionUrl(it.trim())) sequenceOf(it)
            else it.splitToSequence(',')
        }
    }

    internal fun parseSubscription(lines: Sequence<String>, offset: Int = 0): ImportReport =
        parseEntries(lines, subscription = true, offset = offset)

    private fun parseEntries(entries: Sequence<String>, subscription: Boolean, offset: Int = 0): ImportReport {
        val profiles = mutableListOf<ServerProfile>()
        val errors = mutableListOf<FreeTurnImportError>()
        var unrecognized = 0
        var mihomoRejected = 0
        for (fragment in entries) {
            val link = fragment.trim().removePrefix("\uFEFF")
            if (link.isBlank() || (subscription && link.startsWith('#'))) continue
            val previousSize = profiles.size
            if (MihomoProfiles.recognizes(link)) {
                val imported = MihomoProfiles.fromLink(link, offset + profiles.size + 1)
                if (imported.isEmpty()) mihomoRejected++
                profiles.addAll(imported)
            } else if (link.startsWith(FreeTurnLinkParser.SCHEME, ignoreCase = true)) {
                when (val result = FreeTurnLinkParser.parse(link)) {
                    is FreeTurnImport.Invalid -> errors.add(result.error)
                    else -> freeTurnProfile(link, result)?.let(profiles::add)
                }
            } else if (FreeTurnLinkParser.isBareCall(link)) {
                errors.add(FreeTurnImportError.MISSING)
            } else if (link.substringBefore("://").lowercase() in unsupported) {
                mihomoRejected++
            } else {
                detect(link)?.let(profiles::add)
            }
            if (profiles.size == previousSize) {
                unrecognized++
            } else if (subscription && profiles[previousSize].engine !in setOf(Engine.MIHOMO, Engine.FREETURN)) {
                decodedLabel(link)?.let { profiles[previousSize] = profiles[previousSize].copy(label = it) }
            }
        }
        return ImportReport(profiles, errors, unrecognized, mihomoRejected)
    }

    fun detect(link: String): ServerProfile? {
        if (MihomoProfiles.recognizes(link)) return MihomoProfiles.fromLink(link).firstOrNull()
        if (link.startsWith(FreeTurnLinkParser.SCHEME, ignoreCase = true)) {
            return freeTurnProfile(link, FreeTurnLinkParser.parse(link))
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

    private fun freeTurnProfile(link: String, result: FreeTurnImport): ServerProfile? = when (result) {
        is FreeTurnImport.Valid -> ServerProfile(Engine.FREETURN, link, decodedLabel(link)?.takeIf { it.isNotBlank() } ?: result.profile.displayName ?: result.profile.mode.label)
        is FreeTurnImport.RelayDraft -> ServerProfile(Engine.FREETURN, link, decodedLabel(link)?.takeIf { it.isNotBlank() } ?: result.displayName ?: "FreeTurn Relay · требуется настройка")
        is FreeTurnImport.Invalid -> null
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

    private fun decodedLabel(link: String): String? = link.substringAfter('#', "")
        .takeIf { it.isNotEmpty() }
        ?.let { runCatching { decodeUriComponent(it) }.getOrNull() }

    private val unsupported = setOf("vmess", "trojan", "ss", "ssr", "hysteria", "tuic")
    private val uriSeparator = Regex(",\\s*(?=[A-Za-z][A-Za-z0-9+.-]*://)")
}
