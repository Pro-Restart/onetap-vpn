package com.onetapvpn.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.freeturn.core.mobile.Mobile
import com.onetapvpn.parser.FreeTurnMode
import java.lang.ref.WeakReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

internal object AndroidFreeTurn {

    @Volatile private var currentHost: WeakReference<AppVpnService>? = null

    fun attach(service: AppVpnService) {
        currentHost = WeakReference(service)
    }

    fun detach(service: AppVpnService) {
        if (currentHost?.get() === service) currentHost = null
    }

    fun prepare(context: Context, link: String): PreparedVpnSession {
        val parsed = requireFreeTurnProfile(link)
        freeTurnUnavailable(freeTurnProcessAbi())?.let(::fail)
        val host = currentHost?.takeIf { it.get() != null } ?: fail(FreeTurnError.TUN)
        if (VpnService.prepare(context) != null) fail(FreeTurnError.PERMISSION)

        val relay = parsed.mode == FreeTurnMode.RELAY
        if (!parsed.mode.canConnect(!relay || FreeTurnVkSession.available(context))) fail(FreeTurnError.AUTH)
        val settings = try {
            Mobile.setLogBuffer(false)
            if (Mobile.validateConfig(parsed.coreConfig).isNotEmpty()) fail(FreeTurnError.CONFIG)
            val params = Mobile.parseTunnelConfig(parsed.wireGuard, parsed.mtu.toLong())
            TunSettings(params.addresses, params.allowedIPs, params.getDNS(), params.getMTU().toInt())
        } catch (_: Exception) {
            fail(FreeTurnError.CONFIG)
        } catch (_: LinkageError) {
            fail(FreeTurnError.ABI)
        }
        return FreeTurnEngine({ events ->
            AndroidFreeTurnRun(context, host, settings, parsed.coreConfig, relay, events)
        }, SystemClock::elapsedRealtime, networkAvailable = externalNetwork(context, parsed.mode == FreeTurnMode.RELAY))
    }

    private fun fail(code: FreeTurnError): Nothing = throw FreeTurnFailure(code)
}

internal fun freeTurnProcessAbi(): String? =
    (if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS).firstOrNull()

private fun externalNetwork(context: Context, requireInternet: Boolean) = callbackFlow<Set<Network>?> {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    if (manager == null) {
        trySend(null)
        close()
        return@callbackFlow
    }
    val networks = mutableSetOf<Network>()
    val guard = Any()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            synchronized(guard) {
                if (isExternal(caps, requireInternet)) networks.add(network)
                else networks.remove(network)
                trySend(networks.toSet().takeIf { it.isNotEmpty() })
            }
        }

        override fun onLost(network: Network) {
            synchronized(guard) {
                networks.remove(network)
                trySend(networks.toSet().takeIf { it.isNotEmpty() })
            }
        }
    }
    val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).apply {
        if (requireInternet) addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.build()
    synchronized(guard) {
        manager.registerNetworkCallback(request, callback)
        @Suppress("DEPRECATION")
        networks.addAll(manager.allNetworks.filter {
            manager.getNetworkCapabilities(it)?.let { caps -> isExternal(caps, requireInternet) } == true
        })
        trySend(networks.toSet().takeIf { it.isNotEmpty() })
    }
    awaitClose { manager.unregisterNetworkCallback(callback) }
}.distinctUntilChanged()

private fun isExternal(caps: NetworkCapabilities, requireInternet: Boolean) =
    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
        (!requireInternet || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))

private class TunSettings(val addresses: String, val routes: String, val dns: String, val mtu: Int) {
    fun establish(host: AppVpnService): ParcelFileDescriptor {
        if (VpnService.prepare(host) != null) throw FreeTurnFailure(FreeTurnError.PERMISSION)
        try {
            val builder = host.Builder().setSession(host.getString(com.onetapvpn.R.string.app_name)).setMtu(mtu)
            prefixes(addresses, builder::addAddress)
            prefixes(routes, builder::addRoute)
            dns.split(',').filter(String::isNotEmpty).forEach(builder::addDnsServer)
            host.applyAppBypass(builder)
            return builder.establish() ?: throw FreeTurnFailure(FreeTurnError.TUN)
        } catch (e: Exception) {
            if (VpnService.prepare(host) != null) throw FreeTurnFailure(FreeTurnError.PERMISSION)
            throw FreeTurnFailure(FreeTurnError.TUN)
        }
    }

    private fun prefixes(csv: String, add: (String, Int) -> VpnService.Builder) {
        for (entry in csv.split(',')) {
            if (entry.isEmpty()) continue
            add(entry.substringBefore('/'), entry.substringAfter('/').toInt())
        }
    }
}

private class AndroidFreeTurnRun(
    private val context: Context,
    private val host: WeakReference<AppVpnService>,
    private val settings: TunSettings,
    private val config: String,
    private val relay: Boolean,
    private val onSignal: (FreeTurnSignal) -> Unit
) : FreeTurnRun, ServiceConnection {
    private val ready = CompletableDeferred<IBinder>()
    private val released = CompletableDeferred<Boolean>()
    private val guard = Any()
    private var bound = false
    private var worker: IBinder? = null
    private var closing = false
    private var startSent = false
    private val death = IBinder.DeathRecipient { workerDied() }

    private val callbacks = object : IFreeTurnHost.Stub() {
        override fun protect(socket: ParcelFileDescriptor): Boolean = socket.use { fd ->
            synchronized(guard) { !closing && host.get()?.protect(fd.fd) == true }
        }

        override fun status(phase: String, transportReady: Boolean, handshakeAgeSec: Long, observedAtMillis: Long) =
            signal(FreeTurnSignal.Status(transportReady, handshakeAgeSec >= 0, phase, handshakeAgeSec, observedAtMillis))

        override fun failed(code: Int) = signal(FreeTurnSignal.Failed(FreeTurnError.entries.getOrElse(code) { FreeTurnError.START }))

    }

    override suspend fun start() {
        synchronized(guard) {
            if (closing) return
            val intent = Intent(context, FreeTurnWorkerService::class.java)
            bound = context.bindService(intent, this, Context.BIND_AUTO_CREATE)
            if (!bound) throw FreeTurnFailure(FreeTurnError.START)
        }
        val binder = ready.await()
        synchronized(guard) {
            if (closing) return
            val service = host.get() ?: throw FreeTurnFailure(FreeTurnError.PERMISSION)
            handoffFreeTurnTun({ settings.establish(service) }) { tun ->
                startSent = true
                IFreeTurnWorker.Stub.asInterface(binder).start(config, relay, tun, callbacks)
            }
        }
    }

    override fun requestStop() {
        synchronized(guard) {
            if (closing) return
            closing = true
            if (!startSent) {
                // No JNI start was sent. A racing binding cannot start after closing is set.
                unbind()
                released.complete(true)
                return
            }
            val binder = worker ?: return
            runCatching { IFreeTurnWorker.Stub.asInterface(binder).stop() }
            if (!binder.isBinderAlive) workerDied()
        }
    }

    override suspend fun awaitRelease(): Boolean = released.await()

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        synchronized(guard) {
            if (closing || worker != null) return
            worker = binder
            try {
                binder.linkToDeath(death, 0)
                ready.complete(binder)
            } catch (_: Exception) {
                ready.completeExceptionally(FreeTurnFailure(FreeTurnError.START))
            }
        }
    }

    override fun onServiceDisconnected(name: ComponentName) = bindingUnavailable()
    override fun onBindingDied(name: ComponentName) = bindingUnavailable()
    override fun onNullBinding(name: ComponentName) = bindingUnavailable()

    private fun signal(signal: FreeTurnSignal) {
        synchronized(guard) { if (!closing) onSignal(signal) }
    }

    private fun bindingUnavailable() {
        synchronized(guard) {
            ready.completeExceptionally(FreeTurnFailure(FreeTurnError.START))
            if (worker?.isBinderAlive == false) workerDied()
            else if (startSent && !closing) onSignal(FreeTurnSignal.Failed(FreeTurnError.NETWORK))
        }
    }

    private fun workerDied() {
        synchronized(guard) {
            if (!closing) onSignal(FreeTurnSignal.Failed(FreeTurnError.NETWORK))
            ready.completeExceptionally(FreeTurnFailure(FreeTurnError.START))
            closing = true
            unbind()
            released.complete(true)
        }
    }

    private fun unbind() {
        if (!bound) return
        bound = false
        worker?.let { runCatching { it.unlinkToDeath(death, 0) } }
        runCatching { context.unbindService(this) }
    }
}
