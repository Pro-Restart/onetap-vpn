package com.onetapvpn.routing

import java.io.File

internal object RoscomRuleSets {
    const val INTERVAL_SECONDS = 86400
    const val DIRECTORY = "roscomvpn-rules"
    val block = listOf("category-ads", "win-spy", "torrent")
    val direct = listOf("private", "whitelist", "category-ru", "apple", "microsoft", "steam",
        "epic-games", "riot", "escapefromtarkov", "faceit", "pinterest", "twitch", "direct-ips")
    val proxy = listOf("google-play", "youtube", "telegram", "github", "twitch-ads")
    val categories = block + direct + proxy

    fun url(category: String, options: RoutingOptions = RoutingOptions()): String {
        require(category in categories)
        if (category == "direct-ips") return options.geoIp
        val file = if (category == "epic-games") "epicgames" else category
        return options.geoSite + "$file.mrs"
    }

    fun source(category: String) = if (category == "direct-ips") RuleSource.GEOIP else RuleSource.GEOSITE

    fun providers(cached: Map<String, File>): Map<String, Map<String, Any>> = categories
        .filter(cached::containsKey)
        .associateWith { category ->
            mapOf("type" to "file", "format" to "mrs",
                "behavior" to if (category == "direct-ips") "ipcidr" else "domain",
                "path" to cached.getValue(category).absolutePath, "interval" to INTERVAL_SECONDS)
        }

    fun rules(sites: SiteBypassSettings, available: Set<String>): List<String> = buildList {
        val categories = categories.filter { it in available && it !in sites.disabledCategories }
            .filter { sites.automatic || it !in direct || it in sites.categoryTargets }
        val fallback = sites.mihomoRules.dropLast(1)
        fun addCategory(category: String) {
            val suffix = if (category == "direct-ips" && sites.routing.strategy == DomainStrategy.AsIs) ",no-resolve" else ""
            add("RULE-SET,$category,${sites.categoryTarget(category).mihomo}$suffix")
        }
        val ipRules = fallback.filter { it.startsWith("IP-") }.map {
            if (sites.routing.strategy == DomainStrategy.AsIs) it else it.removeSuffix(",no-resolve")
        }
        val ipCategory = categories.firstOrNull { it == "direct-ips" && sites.categoryTarget(it) == RouteTarget.DIRECT }
        categories.filter { sites.categoryTarget(it) == RouteTarget.BLOCK }.forEach(::addCategory)
        if (sites.routing.strategy == DomainStrategy.IPOnDemand) {
            ipCategory?.let(::addCategory)
            addAll(ipRules)
        }
        addAll(fallback.filter { it.startsWith("DOMAIN-") })
        val directCategories = categories.filter { sites.categoryTarget(it) == RouteTarget.DIRECT && it != ipCategory }
        val twitchException = "twitch" in directCategories && "twitch-ads" in categories &&
            sites.categoryTarget("twitch-ads") == RouteTarget.PROXY
        for (category in directCategories) {
            if (category == "twitch" && twitchException) addCategory("twitch-ads")
            addCategory(category)
        }
        if (sites.routing.strategy != DomainStrategy.IPOnDemand) {
            ipCategory?.let(::addCategory)
            addAll(ipRules)
        }
        categories.filter { sites.categoryTarget(it) == RouteTarget.PROXY && !(it == "twitch-ads" && twitchException) }
            .forEach(::addCategory)
        add("MATCH,PROXY")
    }
}
