package com.onetapvpn.ui

import com.onetapvpn.model.Engine
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.profiles.CatalogProfile
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

internal enum class ProfileCategory(val title: String, val description: String) {
    WIREGUARD("WireGuard", "Прямое подключение для повседневного интернета. Обычно это самый быстрый вариант. Вход в VK не нужен."),
    BYPASS(BYPASS_LABEL, "Подключение через звонок VK. Попробуйте его, если в сети доступны только отдельные сервисы. Понадобится вход в VK."),
    VLESS("VLESS", "Защищённое подключение. Попробуйте, если сеть блокирует обычные способы подключения."),
    HYSTERIA2("Hysteria2", "Подходит для нестабильных сетей. Если сеть ограничивает UDP, выберите другой сервер."),
    MIERU("Mieru", "Защищённый канал. Попробуйте его, если другие профили в этой сети не подключаются."),
    TRUSTTUNNEL("TrustTunnel", "Защищённый канал. Попробуйте его в сетях с ограничениями или нестабильным соединением.")
}

internal fun profileCategory(entry: CatalogProfile): ProfileCategory? = when (entry.profile.engine) {
    Engine.FREETURN -> if (entry.freeTurnMode == FreeTurnMode.DIRECT) ProfileCategory.WIREGUARD else ProfileCategory.BYPASS
    Engine.AMNEZIA_WG -> ProfileCategory.WIREGUARD
    Engine.TRUSTTUNNEL -> ProfileCategory.TRUSTTUNNEL
    Engine.MIHOMO -> runCatching {
        val settings = LoadSettings.builder().setMaxAliasesForCollections(0).setCodePointLimit(1_048_576).build()
        val proxy = Load(settings).loadFromString(entry.profile.rawLink) as? Map<*, *>
        when (proxy?.get("type")) {
            "vless" -> ProfileCategory.VLESS
            "hysteria2" -> ProfileCategory.HYSTERIA2
            "mieru" -> ProfileCategory.MIERU
            else -> null
        }
    }.getOrNull()
    else -> null
}

internal fun catalogDisplayName(entry: CatalogProfile): String {
    val name = entry.profile.label
    if (entry.profile.engine != Engine.FREETURN ||
        name !in setOf("FreeTurn", "FreeTurn Direct", "FreeTurn Relay", "FreeTurn Relay · требуется настройка")) return name
    return if (entry.freeTurnMode == FreeTurnMode.DIRECT) "WireGuard · Самый быстрый" else BYPASS_LABEL
}
