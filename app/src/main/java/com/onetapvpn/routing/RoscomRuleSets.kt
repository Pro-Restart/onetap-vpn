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

    fun url(category: String): String {
        require(category in categories)
        val repository = if (category == "direct-ips") "geoip" else "geosite"
        val file = when (category) {
            "direct-ips" -> "direct"
            "epic-games" -> "epicgames"
            else -> category
        }
        return "https://cdn.jsdelivr.net/gh/hydraponique/roscomvpn-$repository@master/release/mihomo/$file.mrs"
    }

    fun providers(cached: Map<String, File>): Map<String, Map<String, Any>> = categories
        .filter(cached::containsKey)
        .associateWith { category ->
            mapOf("type" to "file", "format" to "mrs",
                "behavior" to if (category == "direct-ips") "ipcidr" else "domain",
                "path" to cached.getValue(category).absolutePath, "interval" to INTERVAL_SECONDS)
        }

    fun rules(sites: SiteBypassSettings, available: Set<String>): List<String> = buildList {
        fun addCategory(category: String, action: String) {
            if (category in available) add("RULE-SET,$category,$action")
        }
        block.forEach { addCategory(it, "REJECT") }
        val fallback = sites.mihomoRules.dropLast(1)
        addAll(fallback.filter { it.startsWith("DOMAIN-") })
        if (sites.automatic) {
            for (category in direct) {
                // Twitch advertising is a narrower exception to the general Twitch route.
                if (category == "twitch") addCategory("twitch-ads", "PROXY")
                addCategory(category, "DIRECT")
            }
        }
        addAll(fallback.filter { it.startsWith("IP-") })
        proxy.filterNot { sites.automatic && it == "twitch-ads" }.forEach { addCategory(it, "PROXY") }
        add("MATCH,PROXY")
    }
}
