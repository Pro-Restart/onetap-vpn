package com.onetapvpn.routing

import java.net.URI

internal enum class DomainStrategy { AsIs, IPIfNonMatch, IPOnDemand }
internal enum class DnsType { DoH, UDP }
internal enum class RouteTarget(val mihomo: String) { DIRECT("DIRECT"), PROXY("PROXY"), BLOCK("REJECT") }

internal enum class RuleSource(val title: String, val defaultUrl: String) {
    GEOSITE("Geosite", "https://cdn.jsdelivr.net/gh/hydraponique/roscomvpn-geosite@master/release/mihomo/"),
    GEOIP("GeoIP", "https://cdn.jsdelivr.net/gh/hydraponique/roscomvpn-geoip@master/release/mihomo/direct.mrs")
}

internal data class RoutingOptions(
    val fakeDns: Boolean = true,
    val strategy: DomainStrategy = DomainStrategy.AsIs,
    val remoteType: DnsType = DnsType.DoH,
    val remoteDns: String = "https://8.8.8.8/dns-query",
    val localType: DnsType = DnsType.DoH,
    val localDns: String = "https://77.88.8.8/dns-query",
    val geoSite: String = RuleSource.GEOSITE.defaultUrl,
    val geoIp: String = RuleSource.GEOIP.defaultUrl
) {
    fun source(source: RuleSource) = if (source == RuleSource.GEOSITE) geoSite else geoIp

    fun withSource(source: RuleSource, value: String): RoutingOptions? {
        val url = httpsEndpoint(value) ?: return null
        return if (source == RuleSource.GEOSITE) {
            if (URI(url).rawQuery != null) return null
            copy(geoSite = url.trimEnd('/') + "/")
        } else copy(geoIp = url)
    }

    fun withDns(local: Boolean, type: DnsType, value: String): RoutingOptions? {
        val input = value.trim()
        val address = when (type) {
            DnsType.DoH -> httpsEndpoint(input)?.let {
                val uri = URI(it)
                if (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") it.trimEnd('/') + "/dns-query" else it
            }
            DnsType.UDP -> input.takeIf {
                val parts = it.split('.')
                parts.size == 4 && parts.all { segment ->
                    segment.toIntOrNull()?.let { octet -> octet in 0..255 && octet.toString() == segment } == true
                }
            }
        } ?: return null
        return if (local) copy(localType = type, localDns = address) else copy(remoteType = type, remoteDns = address)
    }
}

private fun httpsEndpoint(raw: String): String? = runCatching {
    val value = raw.trim()
    val uri = URI(value)
    require(value.length <= 2048 && uri.scheme.equals("https", true) && uri.host != null &&
        uri.userInfo == null && uri.fragment == null && uri.rawQuery == null)
    value
}.getOrNull()
