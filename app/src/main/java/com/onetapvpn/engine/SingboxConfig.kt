package com.onetapvpn.engine

import com.onetapvpn.parser.SingboxLink
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal sealed interface SingboxConfig {
    class Ready(val json: String) : SingboxConfig
    enum class Error : SingboxConfig { CERTIFICATE_PIN_UNAVAILABLE, DNS_UNAVAILABLE }
}

internal fun buildSingboxConfig(profile: SingboxLink.Valid, tunnelDns: String?): SingboxConfig {
    if (profile.certificatePin != null) return SingboxConfig.Error.CERTIFICATE_PIN_UNAVAILABLE
    if (tunnelDns.isNullOrBlank()) return SingboxConfig.Error.DNS_UNAVAILABLE

    val outbound = buildJsonObject {
        profile.outbound.forEach { (key, value) -> put(key, value) }
        put("domain_resolver", "bootstrap")
    }
    val json = buildJsonObject {
        put("log", buildJsonObject { put("disabled", true) })
        put("dns", buildJsonObject {
            put("servers", buildJsonArray {
                add(buildJsonObject {
                    put("type", "local")
                    put("tag", "bootstrap")
                })
                add(buildJsonObject {
                    put("type", "tcp")
                    put("tag", "tunnel-dns")
                    put("server", tunnelDns)
                    put("server_port", 53)
                    put("detour", "proxy")
                    put("domain_resolver", "bootstrap")
                })
            })
            put("final", "tunnel-dns")
        })
        put("inbounds", JsonArray(listOf(buildJsonObject {
            put("type", "tun")
            put("tag", "tun-in")
            put("address", JsonArray(listOf(JsonPrimitive("172.19.0.1/30"), JsonPrimitive("fdfe:dcba:9876::1/126"))))
            put("mtu", 1500)
            put("auto_route", true)
            put("strict_route", true)
            put("dns_mode", "hijack")
        })))
        put("outbounds", JsonArray(listOf(outbound)))
        put("route", buildJsonObject {
            put("auto_detect_interface", true)
            put("final", "proxy")
        })
    }
    return SingboxConfig.Ready(json.toString())
}
