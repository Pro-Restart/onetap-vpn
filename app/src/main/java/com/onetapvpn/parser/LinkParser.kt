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

    internal data class ImportReport(val profiles: List<ServerProfile>, val freeTurnErrors: List<FreeTurnImportError>)

    fun parse(content: String): List<ServerProfile> = parseWithReport(content).profiles

    internal fun parseWithReport(content: String): ImportReport {
        val profiles = mutableListOf<ServerProfile>()
        val errors = mutableListOf<FreeTurnImportError>()
        for (fragment in content.splitToSequence(',', '\n')) {
            val link = fragment.trim().removePrefix("\uFEFF")
            if (link.startsWith(FreeTurnLinkParser.SCHEME, ignoreCase = true)) {
                when (val result = FreeTurnLinkParser.parse(link)) {
                    is FreeTurnImport.Invalid -> errors.add(result.error)
                    else -> freeTurnProfile(link, result)?.let(profiles::add)
                }
            } else if (FreeTurnLinkParser.isBareCall(link)) {
                errors.add(FreeTurnImportError.MISSING)
            } else {
                detect(link)?.let(profiles::add)
            }
        }
        return ImportReport(profiles, errors)
    }

    fun detect(link: String): ServerProfile? {
        if (link.startsWith(FreeTurnLinkParser.SCHEME, ignoreCase = true)) {
            return freeTurnProfile(link, FreeTurnLinkParser.parse(link))
        }
        val lower = link.lowercase()

        val engine = when {
            // Xray / sing-box совместимые схемы
            lower.startsWith("vless://") -> Engine.XRAY_SINGBOX
            lower.startsWith("vmess://") -> Engine.XRAY_SINGBOX
            lower.startsWith("trojan://") -> Engine.XRAY_SINGBOX
            lower.startsWith("ss://") -> Engine.XRAY_SINGBOX
            lower.startsWith("ssr://") -> Engine.XRAY_SINGBOX
            lower.startsWith("hysteria://") -> Engine.XRAY_SINGBOX
            lower.startsWith("hysteria2://") -> Engine.XRAY_SINGBOX
            lower.startsWith("hy2://") -> Engine.XRAY_SINGBOX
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
}
