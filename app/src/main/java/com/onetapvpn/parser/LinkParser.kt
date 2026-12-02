package com.onetapvpn.parser

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import java.net.URLDecoder
import java.util.UUID

/**
 * Разбирает файл со ссылками и определяет движок для каждой.
 *
 * ВАЖНО (история бага): в предыдущей версии функция `detect()` была написана
 * как цепочка `if (link.startsWith(prefix)) { ... } else if (...) ...`, и из-за
 * ошибки при её наборе почти все ветки при УДАЧНОМ совпадении вели туда же,
 * куда и полное несовпадение — то есть срабатывал возврат null для xray/
 * amnezia/freeturn-ссылок, и реально строился профиль только для tt://.
 * Здесь та же логика переписана через явный `when`, где каждая ветка сразу
 * возвращает готовый ServerProfile — так структурно невозможно случайно
 * перепутать ветку "совпало" с веткой "не совпало".
 */
object LinkParser {

    internal data class ImportReport(
        val profiles: List<ServerProfile>,
        val freeTurnErrors: List<FreeTurnImportError>,
        val unrecognized: Int,
        val singboxWarnings: Set<SingboxWarning>,
        val singboxErrors: Set<SingboxLinkError>
    )

    fun parse(content: String): List<ServerProfile> = parseWithReport(content).profiles

    internal fun parseWithReport(content: String): ImportReport {
        val yaml = MihomoProfiles.subscription(content.removePrefix("\uFEFF"))
        if (yaml != null) return ImportReport(yaml.proxies, emptyList(), yaml.rejected, emptySet(), emptySet())
        return parseEntries(
        content.lineSequence().flatMap { line ->
            val cleaned = line.trim().removePrefix("\uFEFF")
            if (MihomoProfiles.recognizes(cleaned) || SingboxLinkParser.recognizes(cleaned)) {
                cleaned.split(uriSeparator).asSequence()
            } else {
                val entries = cleaned.split(uriSeparator)
                entries.asSequence().flatMap {
                    if (MihomoProfiles.recognizes(it.trim()) || SingboxLinkParser.recognizes(it.trim())) sequenceOf(it) else it.splitToSequence(',')
                }
            }
        },
        subscription = false
        )
    }

    internal fun parseSubscription(lines: Sequence<String>): ImportReport = parseEntries(lines, subscription = true)

    private fun parseEntries(entries: Sequence<String>, subscription: Boolean): ImportReport {
        val profiles = mutableListOf<ServerProfile>()
        val errors = mutableListOf<FreeTurnImportError>()
        val warnings = mutableSetOf<SingboxWarning>()
        val singboxErrors = mutableSetOf<SingboxLinkError>()
        var unrecognized = 0
        for (fragment in entries) {
            val link = fragment.trim().removePrefix("\uFEFF")
            if (link.isBlank() || (subscription && link.startsWith('#'))) continue
            val previousSize = profiles.size
            if (MihomoProfiles.recognizes(link)) {
                profiles.addAll(MihomoProfiles.fromLink(link, profiles.size + 1))
            } else if (SingboxLinkParser.recognizes(link)) {
                when (val result = SingboxLinkParser.parse(link)) {
                    is SingboxLink.Valid -> {
                        profiles.add(ServerProfile(Engine.XRAY_SINGBOX, link, result.label))
                        warnings.addAll(result.warnings)
                    }
                    is SingboxLink.Invalid -> singboxErrors.add(result.reason)
                }
            } else if (link.startsWith(FreeTurnLinkParser.SCHEME, ignoreCase = true)) {
                when (val result = FreeTurnLinkParser.parse(link)) {
                    is FreeTurnImport.Invalid -> errors.add(result.error)
                    else -> freeTurnProfile(link, result)?.let(profiles::add)
                }
            } else if (FreeTurnLinkParser.isBareCall(link)) {
                errors.add(FreeTurnImportError.MISSING)
            } else {
                detect(link)?.takeUnless { subscription && it.engine == Engine.XRAY_SINGBOX }?.let(profiles::add)
            }
            if (profiles.size == previousSize) {
                unrecognized++
            } else if (subscription && profiles[previousSize].engine != Engine.MIHOMO && !SingboxLinkParser.recognizes(link)) {
                decodedLabel(link)?.let { profiles[previousSize] = profiles[previousSize].copy(label = it) }
            }
        }
        return ImportReport(profiles, errors, unrecognized, warnings, singboxErrors)
    }

    fun detect(link: String): ServerProfile? {
        if (MihomoProfiles.recognizes(link)) return MihomoProfiles.fromLink(link).firstOrNull()
        if (SingboxLinkParser.recognizes(link)) {
            val result = SingboxLinkParser.parse(link) as? SingboxLink.Valid ?: return null
            return ServerProfile(Engine.XRAY_SINGBOX, link, result.label)
        }
        if (link.startsWith(FreeTurnLinkParser.SCHEME, ignoreCase = true)) {
            return freeTurnProfile(link, FreeTurnLinkParser.parse(link))
        }
        val lower = link.lowercase()

        val engine = when {
            // Xray / sing-box совместимые схемы
            lower.startsWith("vmess://") -> Engine.XRAY_SINGBOX
            lower.startsWith("trojan://") -> Engine.XRAY_SINGBOX
            lower.startsWith("ss://") -> Engine.XRAY_SINGBOX
            lower.startsWith("ssr://") -> Engine.XRAY_SINGBOX
            lower.startsWith("hysteria://") -> Engine.XRAY_SINGBOX
            lower.startsWith("tuic://") -> Engine.XRAY_SINGBOX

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
        is FreeTurnImport.Valid -> ServerProfile(Engine.FREETURN, link, result.profile.mode.label)
        is FreeTurnImport.RelayDraft -> ServerProfile(Engine.FREETURN, link, "FreeTurn Relay · требуется настройка")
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

    private val uriSeparator = Regex(",\\s*(?=[A-Za-z][A-Za-z0-9+.-]*://)")
}
