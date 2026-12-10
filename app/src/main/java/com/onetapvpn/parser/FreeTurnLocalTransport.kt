package com.onetapvpn.parser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal object FreeTurnLocalTransport {
    private const val LOOPBACK = "127.0.0.1"

    // v5.1.0 mobile/api.go:465-487 and internal/session/session.go:534-543
    // connect the TUN backend through LocalPipe. The UDP proxy listener is unused.
    // Keep an explicit safe address even for that branch. Port 0 is an atomic
    // OS allocation whenever a listener actually binds, with no port reservation race.
    val listenAddress = requireNotNull(loopbackAddress(LOOPBACK, 0))

    fun loopbackAddress(host: String, port: Int): String? {
        if (host !in setOf("", "0.0.0.0", "::", LOOPBACK)) return null
        if (port != 0 && port !in 1024..65535) return null
        return "$LOOPBACK:$port"
    }

    fun isSafeTunnel(config: String, relay: Boolean): Boolean = runCatching {
        val root = Json.parseToJsonElement(config) as? JsonObject ?: return false
        val proxy = root["proxy"] as? JsonObject ?: return false
        val tunnel = root["tunnel"] as? JsonObject ?: return false
        val provider = if (relay) "vk" else "direct"
        // A subscription could replace the approved local JSON inside the SDK.
        "subUrl" !in root && root["provider"] == JsonPrimitive(provider) &&
            proxy["mode"] == JsonPrimitive("udp") && proxy["listen"] == JsonPrimitive(listenAddress) &&
            tunnel["mode"] in setOf(JsonPrimitive("wg"), JsonPrimitive("awg"))
    }.getOrDefault(false)
}
