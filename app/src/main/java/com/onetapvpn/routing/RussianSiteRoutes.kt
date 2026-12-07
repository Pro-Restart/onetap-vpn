package com.onetapvpn.routing

internal object RussianSiteRoutes {
    // Packaged with the app so startup requires neither GeoIP nor GeoSite downloads.
    val domains = listOf(
        "ru", "xn--p1ai", "ozonusercontent.com", "ozon.ru", "ozone.ru", "ozoncdn.ru", "wb.ru", "wbstatic.net", "wbbasket.ru",
        "yandex.ru", "ya.ru", "yandex.com", "yandex.net", "yastatic.net", "vk.com", "vk.ru", "vkusercdn.net",
        "userapi.com", "vk-cdn.net", "mail.ru", "imgsmail.ru", "mycdn.me",
        "sberbank.ru", "tbank.ru", "tinkoff.ru", "gosuslugi.ru", "avito.ru",
        "avito.st", "2gis.com", "kinopoisk.ru"
    )

    // A compact set of operator-owned ranges to limit Android TUN route expansion.
    // Yandex: https://yandex.com/ips
    // VK: https://stat.ripe.net/87.240.128.0%2F18 and https://stat.ripe.net/185.32.248.0%2F22
    // Mail.ru: https://stat.ripe.net/94.100.176.0%2F20
    val prefixes = listOf(
        "5.255.192.0/18", "77.88.0.0/18", "87.250.224.0/19", "93.158.128.0/18",
        "213.180.192.0/19", "2a02:6b8::/29", "87.240.128.0/18", "185.32.248.0/22", "94.100.176.0/20",
        "185.73.192.0/22", "37.9.64.0/18", "37.140.128.0/18"
    )

}

internal data class SiteBypassSettings(
    val automatic: Boolean = true,
    val customDomains: Set<String> = emptySet(),
    val disabledDomains: Set<String> = emptySet(),
    val domainTargets: Map<String, RouteTarget> = emptyMap(),
    val categoryTargets: Map<String, RouteTarget> = emptyMap(),
    val disabledCategories: Set<String> = emptySet(),
    val routing: RoutingOptions = RoutingOptions()
) {
    fun withDomain(input: String): SiteBypassSettings? {
        val domain = normalizeBypassDomain(input) ?: return null
        return copy(customDomains = customDomains + domain)
    }

    fun withoutDomain(domain: String): SiteBypassSettings = copy(customDomains = customDomains - domain)

    fun withBaseDomain(domain: String, enabled: Boolean): SiteBypassSettings =
        copy(disabledDomains = if (enabled) disabledDomains - domain else disabledDomains + domain)

    fun setDomain(input: String, target: RouteTarget): SiteBypassSettings? {
        val domain = normalizeBypassDomain(input) ?: input.takeIf { it in RussianSiteRoutes.domains } ?: return null
        return if (target == RouteTarget.DIRECT) {
            copy(customDomains = customDomains + domain, domainTargets = domainTargets - domain)
        } else {
            copy(customDomains = customDomains - domain, domainTargets = domainTargets + (domain to target))
        }
    }

    fun removeDomain(domain: String): SiteBypassSettings = copy(
        customDomains = customDomains - domain,
        domainTargets = domainTargets - domain,
        disabledDomains = if (domain in RussianSiteRoutes.domains) disabledDomains + domain else disabledDomains
    )

    fun categoryTarget(category: String): RouteTarget = categoryTargets[category] ?: when (category) {
        in RoscomRuleSets.block -> RouteTarget.BLOCK
        in RoscomRuleSets.direct -> RouteTarget.DIRECT
        else -> RouteTarget.PROXY
    }

    fun setCategory(category: String, target: RouteTarget) =
        copy(categoryTargets = categoryTargets + (category to target), disabledCategories = disabledCategories - category)

    val directDomains: Set<String>
        get() = customDomains + (if (automatic) RussianSiteRoutes.domains.toSet() - disabledDomains else emptySet()) - domainTargets.keys

    val trustTunnelPrefixes: List<String>
        get() = if (automatic) RussianSiteRoutes.prefixes else emptyList()

    val mihomoRules: List<String>
        get() {
            val direct = directDomains
            // A disabled specific suffix must also override a wider direct suffix such as .ru.
            val overrides = (if (automatic) disabledDomains - customDomains else emptySet()) + domainTargets.keys
            val domainRules = (direct + overrides).sortedWith(compareByDescending<String> { it.count { c -> c == '.' } }.thenBy { it })
                .map { "DOMAIN-SUFFIX,$it,${domainTargets[it]?.mihomo ?: if (it in direct) "DIRECT" else "PROXY"}" }
            val ipRules = trustTunnelPrefixes.filterNot { ':' in it }
                .map { "IP-CIDR,$it,DIRECT,no-resolve" }
            return domainRules + ipRules + "MATCH,PROXY"
        }

    fun nameserverPolicy(direct: String, proxy: String): Map<String, String> =
        buildMap {
            directDomains.forEach { put("+.$it", direct) }
            if (automatic) (disabledDomains - customDomains).forEach { put("+.$it", proxy) }
            domainTargets.keys.forEach { put("+.$it", proxy) }
        }
}

internal fun normalizeBypassDomain(value: String): String? = runCatching {
    val input = value.trim()
    require(input.length in 1..2048)
    val uri = java.net.URI(if ("://" in input) input else "https://$input")
    require(uri.scheme.equals("https", true) || uri.scheme.equals("http", true))
    val authority = requireNotNull(uri.rawAuthority)
    require('@' !in authority && '%' !in authority)
    val domain = java.net.IDN.toASCII(authority.substringBeforeLast(':', authority).removeSuffix("."),
        java.net.IDN.USE_STD3_ASCII_RULES).lowercase(java.util.Locale.ROOT)
    if (':' in authority) require(authority.substringAfterLast(':').toIntOrNull() in 1..65535)
    require(domain.length <= 253 && '.' in domain && domain.substringAfterLast('.').any { it in 'a'..'z' })
    domain
}.getOrNull()
