package com.onetapvpn.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.FreeTurnMode
import com.adguard.trusttunnel.DeepLink
import java.net.InetSocketAddress
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

internal data class TrafficSample(val millis: Long, val rx: Long, val tx: Long)
internal data class TrafficDisplay(val down: Long, val up: Long, val received: Long, val sent: Long)

internal fun trafficDelta(baseline: TrafficSample, previous: TrafficSample, now: TrafficSample): TrafficDisplay? {
    val elapsed = now.millis - previous.millis
    if (elapsed <= 0 || baseline.rx < 0 || baseline.tx < 0 ||
        now.rx < previous.rx || now.tx < previous.tx ||
        previous.rx < baseline.rx || previous.tx < baseline.tx) return null
    return TrafficDisplay(
        ((now.rx - previous.rx) / elapsed.toDouble()).toLong(),
        ((now.tx - previous.tx) / elapsed.toDouble()).toLong(),
        now.rx - baseline.rx, now.tx - baseline.tx
    )
}

internal fun physicalNetwork(context: Context): Network? {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    @Suppress("DEPRECATION")
    return manager.allNetworks.firstOrNull {
        val caps = manager.getNetworkCapabilities(it) ?: return@firstOrNull false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

internal fun measureProfileLatency(network: Network, profile: ServerProfile): Long? = runCatching {
    val endpoint = when (profile.engine) {
        Engine.MIHOMO -> {
            val proxy = Load(LoadSettings.builder().setMaxAliasesForCollections(0).setCodePointLimit(1_048_576)
                .build()).loadFromString(profile.rawLink) as Map<*, *>
            if (proxy["type"] == "hysteria2" || proxy["transport"] == "UDP") return null
            val port = proxy["port"] ?: proxy["port-range"]?.toString()?.substringBefore('-')
            proxy["server"].toString() to port.toString().toInt()
        }
        Engine.TRUSTTUNNEL -> {
            val endpoint = DeepLink.decode(profile.rawLink).substringAfter("[endpoint]", "").substringBefore("\n[")
            if (Regex("""upstream_protocol\s*=\s*"http3"""").containsMatchIn(endpoint)) return null
            val address = Regex("""addresses\s*=\s*\[\s*"([^"]+)"""").find(endpoint)?.groupValues?.get(1) ?: return null
            val uri = URI("tcp://$address")
            uri.host to uri.port
        }
        Engine.FREETURN -> {
            val direct = FreeTurnLinkParser.parse(profile.rawLink, FreeTurnMode.DIRECT) as? FreeTurnImport.Valid ?: return null
            val config = Json.parseToJsonElement(direct.profile.coreConfig).jsonObject
            if (config["turn"]?.jsonObject?.get("transport")?.jsonPrimitive?.content != "tcp") return null
            val uri = URI("tcp://${config.getValue("peer").jsonPrimitive.content}")
            uri.host to uri.port
        }
        else -> return null
    }
    val start = android.os.SystemClock.elapsedRealtime()
    val address = network.getAllByName(endpoint.first.removeSurrounding("[", "]")).first()
    network.socketFactory.createSocket().use { socket ->
        socket.connect(InetSocketAddress(address, endpoint.second), 2_500)
    }
    (android.os.SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
}.getOrNull()
