package com.onetapvpn.ui

import com.onetapvpn.model.Engine
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.profiles.CatalogProfile
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

internal enum class ProfileCategory(val title: String, val description: String) {
    WIREGUARD("WireGuard", "Лёгкое подключение на каждый день. Обычно самый быстрый вариант для видео, звонков и обычного интернета. Вход в VK не нужен."),
    BYPASS(BYPASS_LABEL, "Выручает, когда работает только российский сегмент сети. Подключение идёт через звонок VK, поэтому понадобится вход в аккаунт."),
    VLESS("VLESS", "Стабильный вариант для мобильной связи. Попробуйте VLESS, если сетевые фильтры мешают обычному подключению."),
    HYSTERIA2("Hysteria2", "Дома и на хорошем Wi-Fi Hysteria2 может буквально летать. Выбирайте его, когда важны высокая скорость и низкий пинг."),
    MIERU("Mieru", "Хороший вариант для мобильной связи и сетей с фильтрами. Попробуйте его, если другой профиль часто теряет соединение."),
    TRUSTTUNNEL("TrustTunnel", "Хороший выбор для домашнего интернета и Wi-Fi. На удачном маршруте TrustTunnel летает: страницы открываются быстро, а пинг остаётся низким.")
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
