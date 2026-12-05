package com.onetapvpn.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.adguard.trusttunnel.DeepLink
import com.onetapvpn.engine.trustTunnelProbeEndpoints
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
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

internal fun notificationSpeed(display: TrafficDisplay?): String? =
    display?.let { "↓ ${it.down} КБ/с · ↑ ${it.up} КБ/с (оценка приложения)" }

internal sealed interface LatencyResult {
    data class Measured(val millis: Long) : LatencyResult
    object AfterConnection : LatencyResult
    object Unavailable : LatencyResult
}

internal fun httpLatency(status: Int, elapsed: Long): LatencyResult =
    if (status == 204) LatencyResult.Measured(elapsed.coerceAtLeast(1)) else LatencyResult.Unavailable

internal suspend fun probeThroughVpn(context: Context): LatencyResult {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return LatencyResult.Unavailable
    val vpn = manager.activeNetwork ?: return LatencyResult.Unavailable
    val caps = manager.getNetworkCapabilities(vpn) ?: return LatencyResult.Unavailable
    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return LatencyResult.Unavailable
    if (android.os.Build.VERSION.SDK_INT >= 30 && caps.ownerUid != android.os.Process.myUid())
        return LatencyResult.Unavailable
    val connection = try {
        vpn.openConnection(URL("https://connectivitycheck.gstatic.com/generate_204"), Proxy.NO_PROXY) as HttpURLConnection
    } catch (_: IOException) {
        return LatencyResult.Unavailable
    }
    val result = measureHttpLatency(connection, android.os.SystemClock::elapsedRealtime)
    return if (manager.activeNetwork == vpn) result else LatencyResult.Unavailable
}

internal suspend fun measureHttpLatency(connection: HttpURLConnection, now: () -> Long): LatencyResult =
    withTimeoutOrNull(5_000) {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { connection.disconnect() }
            Dispatchers.IO.dispatch(continuation.context) {
                if (!continuation.isActive) return@dispatch
                val result = try {
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.connectTimeout = 2_500
                    connection.readTimeout = 2_500
                    val start = now()
                    httpLatency(connection.responseCode, now() - start)
                } catch (_: IOException) {
                    LatencyResult.Unavailable
                } catch (_: SecurityException) {
                    LatencyResult.Unavailable
                } finally {
                    connection.disconnect()
                }
                continuation.resume(result)
            }
        }
    } ?: LatencyResult.Unavailable

internal fun measureProfileLatency(network: Network?, profile: ServerProfile): LatencyResult = runCatching {
    val endpoint = when (profile.engine) {
        Engine.MIHOMO -> {
            val proxy = Load(LoadSettings.builder().setMaxAliasesForCollections(0).setCodePointLimit(1_048_576)
                .build()).loadFromString(profile.rawLink) as Map<*, *>
            if (proxy["type"] == "hysteria2" || proxy["transport"].toString().equals("udp", true))
                return LatencyResult.AfterConnection
            val port = proxy["port"] ?: proxy["port-range"]?.toString()?.substringBefore('-')
            proxy["server"].toString() to port.toString().toInt()
        }
        Engine.TRUSTTUNNEL -> {
            if (network == null) return LatencyResult.Unavailable
            val addresses = trustTunnelProbeEndpoints(DeepLink.decode(profile.rawLink))
            for (endpoint in addresses.take(3)) {
                val result = runCatching { tcpLatency(network, endpoint.hostString, endpoint.port) }.getOrNull()
                if (result != null) return result
            }
            return LatencyResult.Unavailable
        }
        Engine.FREETURN -> return LatencyResult.AfterConnection
        else -> return LatencyResult.Unavailable
    }
    if (network == null) return LatencyResult.Unavailable
    tcpLatency(network, endpoint.first, endpoint.second)
}.getOrDefault(LatencyResult.Unavailable)

private fun tcpLatency(network: Network, host: String, port: Int): LatencyResult.Measured {
    val start = android.os.SystemClock.elapsedRealtime()
    val address = network.getAllByName(host.removeSurrounding("[", "]")).first()
    network.socketFactory.createSocket().use { socket ->
        socket.connect(InetSocketAddress(address, port), 2_500)
    }
    return LatencyResult.Measured((android.os.SystemClock.elapsedRealtime() - start).coerceAtLeast(1))
}
