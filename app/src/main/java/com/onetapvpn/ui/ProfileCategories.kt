package com.onetapvpn.ui

import com.onetapvpn.model.Engine
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.uriProfileName
import com.onetapvpn.profiles.CatalogProfile
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

internal enum class ProfileCategory(val title: String, val description: String) {
    WIREGUARD("WireGuard", "Лёгкое подключение на каждый день. Обычно самый быстрый вариант для видео, звонков и обычного интернета. Вход в VK не нужен."),
    BYPASS("Обход белых", "Обход белых списков выручает, когда работает только российский сегмент сети. Подключение идёт через звонок VK, поэтому понадобится вход в аккаунт."),
    VLESS("VLESS", "Стабильный вариант для мобильной связи. Попробуйте VLESS, если сетевые фильтры мешают обычному подключению."),
    HYSTERIA2("Hysteria2", "Дома и на хорошем Wi-Fi Hysteria2 может буквально летать. Выбирайте его, когда важны высокая скорость и низкий пинг."),
    MIERU("Mieru", "Хороший вариант для мобильной связи и сетей с фильтрами. Попробуйте его, если другой профиль часто теряет соединение."),
    TRUSTTUNNEL("TrustTunnel", "Хороший выбор для домашнего интернета и Wi-Fi. На удачном маршруте TrustTunnel летает: страницы открываются быстро, а пинг остаётся низким."),
    TROJAN("Trojan", "Защищённое подключение поверх TLS. Попробуйте его для обычных сайтов и видео, если в вашей сети другие профили нестабильны."),
    SHADOWSOCKS("Shadowsocks", "Лёгкий зашифрованный прокси для сайтов и приложений. Подойдёт, если важна простота и сервер хорошо отвечает."),
    TUIC("TUIC", "Использует QUIC и подходит для звонков, видео и сетей с потерями пакетов. Ему нужен доступ к UDP."),
    ANYTLS("AnyTLS", "Работает поверх TLS. Подойдёт для повседневных задач, если этот профиль стабильно подключается в вашей сети."),
    SSH("SSH", "Защищённое соединение с сервером. Подойдёт для работы с текстом и сайтами, если вам уже предоставили такой профиль."),
    NAIVEPROXY("NaiveProxy", "Прокси поверх HTTPS. Подойдёт для сайтов и повседневного интернета при хорошем соединении с сервером."),
    OTHER("Другой протокол", "Это способ подключения к серверу. Проверьте задержку и попробуйте открыть знакомый сайт. Если соединение нестабильно, выберите другой профиль.")
}

internal fun protocolCategoryForType(type: String?): ProfileCategory = when (type?.trim()?.lowercase()) {
    "vless" -> ProfileCategory.VLESS
    "hysteria2", "hy2" -> ProfileCategory.HYSTERIA2
    "mieru" -> ProfileCategory.MIERU
    "trusttunnel" -> ProfileCategory.TRUSTTUNNEL
    "wireguard", "wg", "amneziawg" -> ProfileCategory.WIREGUARD
    "trojan" -> ProfileCategory.TROJAN
    "shadowsocks", "ss" -> ProfileCategory.SHADOWSOCKS
    "tuic" -> ProfileCategory.TUIC
    "anytls" -> ProfileCategory.ANYTLS
    "ssh" -> ProfileCategory.SSH
    "naiveproxy", "naive" -> ProfileCategory.NAIVEPROXY
    else -> ProfileCategory.OTHER
}

internal fun profileCategory(entry: CatalogProfile): ProfileCategory = when (entry.profile.engine) {
    Engine.FREETURN -> if (entry.isFreeTurnDirect()) ProfileCategory.WIREGUARD else ProfileCategory.BYPASS
    Engine.AMNEZIA_WG -> ProfileCategory.WIREGUARD
    Engine.TRUSTTUNNEL -> ProfileCategory.TRUSTTUNNEL
    Engine.MIHOMO -> runCatching {
        val settings = LoadSettings.builder().setMaxAliasesForCollections(0).setCodePointLimit(1_048_576).build()
        val proxy = Load(settings).loadFromString(entry.profile.rawLink) as? Map<*, *>
        protocolCategoryForType(proxy?.get("type") as? String)
    }.getOrDefault(ProfileCategory.OTHER)
    else -> ProfileCategory.OTHER
}

private val legacyTrustTunnelLabel = Regex("""TrustTunnel · [0-9a-f]{4}""", RegexOption.IGNORE_CASE)
private val legacyFreeTurnLabels = setOf("FreeTurn", "FreeTurn Direct", "FreeTurn Relay", "FreeTurn Relay · требуется настройка")

private fun CatalogProfile.isFreeTurnDirect(): Boolean =
    (freeTurnMode ?: (connectionConfig() as? FreeTurnImport.Valid)?.profile?.mode) == FreeTurnMode.DIRECT

internal fun freeTurnModeLabel(entry: CatalogProfile): String? =
    if (entry.profile.engine != Engine.FREETURN) null
    else if (entry.isFreeTurnDirect()) FAST_WIREGUARD_LABEL else BYPASS_LABEL

internal fun catalogDisplayName(entry: CatalogProfile, profiles: List<CatalogProfile> = emptyList()): String {
    if (entry.needsTrustTunnelName()) {
        val index = profiles.filter { it.needsTrustTunnelName() }.indexOfFirst { it.id == entry.id }
        return if (index > 0) "$TRUST_TUNNEL_LABEL ${index + 1}" else TRUST_TUNNEL_LABEL
    }
    if (entry.profile.engine == Engine.FREETURN && entry.profile.label in legacyFreeTurnLabels &&
        uriProfileName(entry.profile.rawLink) == null) return requireNotNull(freeTurnModeLabel(entry))
    return profileDisplayName(entry.profile.label) ?: freeTurnModeLabel(entry)
        ?: "Сервер ${(profiles.indexOfFirst { it.id == entry.id } + 1).coerceAtLeast(1)}"
}

private fun CatalogProfile.needsTrustTunnelName(): Boolean = profile.engine == Engine.TRUSTTUNNEL &&
    (profileDisplayName(profile.label) == null ||
        legacyTrustTunnelLabel.matches(profile.label) && uriProfileName(profile.rawLink) == null)
