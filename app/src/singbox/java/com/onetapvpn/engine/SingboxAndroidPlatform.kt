package com.onetapvpn.engine

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import com.onetapvpn.singbox.libbox.BridgeOptions
import com.onetapvpn.singbox.libbox.BridgeSession
import com.onetapvpn.singbox.libbox.ConnectionOwner
import com.onetapvpn.singbox.libbox.ExchangeContext
import com.onetapvpn.singbox.libbox.InterfaceUpdateListener
import com.onetapvpn.singbox.libbox.Libbox
import com.onetapvpn.singbox.libbox.LocalDNSTransport
import com.onetapvpn.singbox.libbox.NeighborUpdateListener
import com.onetapvpn.singbox.libbox.NetworkInterface as BoxInterface
import com.onetapvpn.singbox.libbox.NetworkInterfaceIterator
import com.onetapvpn.singbox.libbox.Notification
import com.onetapvpn.singbox.libbox.PlatformInterface
import com.onetapvpn.singbox.libbox.PlatformUser
import com.onetapvpn.singbox.libbox.RoutePrefix
import com.onetapvpn.singbox.libbox.RoutePrefixIterator
import com.onetapvpn.singbox.libbox.ShellSession
import com.onetapvpn.singbox.libbox.StringIterator
import com.onetapvpn.singbox.libbox.TunOptions
import com.onetapvpn.singbox.libbox.WIFIState
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class SingboxAndroidPlatform(
    private val service: VpnService,
    private val active: () -> Boolean
) : PlatformInterface {
    internal data class PhysicalNetwork(
        val network: Network,
        val links: LinkProperties,
        val capabilities: NetworkCapabilities,
        val interfaceName: String,
        val interfaceIndex: Int,
        val mtu: Int
    )

    companion object {
        @Suppress("DEPRECATION")
        private fun findPhysicalNetwork(
            connectivity: ConnectivityManager,
            preferred: Network?,
            excluded: Network?
        ): PhysicalNetwork? {
            val default = preferred ?: connectivity.activeNetwork
            return connectivity.allNetworks.mapNotNull { candidate ->
                if (candidate == excluded) return@mapNotNull null
                val caps = connectivity.getNetworkCapabilities(candidate) ?: return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) return@mapNotNull null
                val links = connectivity.getLinkProperties(candidate) ?: return@mapNotNull null
                val name = links.interfaceName?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val system = try {
                    NetworkInterface.getByName(name)
                } catch (_: SocketException) {
                    null
                } ?: return@mapNotNull null
                if (system.index <= 0) return@mapNotNull null
                val mtu = links.mtu.takeIf { it > 0 } ?: runCatching { system.mtu }.getOrDefault(0)
                PhysicalNetwork(candidate, links, caps, name, system.index, mtu)
            }.maxByOrNull {
                (if (it.network == default) 2 else 0) +
                    (if (it.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 1 else 0)
            }
        }
    }

    private val connectivity = requireNotNull(service.getSystemService(ConnectivityManager::class.java))
    private val networkState = MutableStateFlow<PhysicalNetwork?>(null)
    val network = networkState.asStateFlow()

    private val watchLock = Any()
    private var watching = false
    private val protectionLogged = AtomicBoolean()
    private val protectionFailureLogged = AtomicBoolean()

    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var listener: InterfaceUpdateListener? = null
    val hasTun: Boolean get() = tun != null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh(preferred = bestMatch(network))
        override fun onLost(network: Network) = refresh(excluded = network)
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
            refresh(preferred = bestMatch(network))
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            refresh(preferred = bestMatch(network))

        private fun bestMatch(network: Network) = network.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.S }
    }

    fun startNetworkWatch() = synchronized(watchLock) {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            connectivity.registerBestMatchingNetworkCallback(request, networkCallback, Handler(Looper.getMainLooper()))
        } else {
            connectivity.registerNetworkCallback(request, networkCallback)
        }
        watching = true
        refresh()
    }

    private fun refresh(preferred: Network? = null, excluded: Network? = null) = synchronized(watchLock) {
        if (!watching || !active()) return@synchronized
        networkState.value = findPhysicalNetwork(connectivity, preferred, excluded)
    }

    fun publishNetwork(current: PhysicalNetwork?) {
        if (!active()) return
        publishDefaultInterface(current)
    }

    private fun publishDefaultInterface(current: PhysicalNetwork?) {
        if (current == null) {
            listener?.updateDefaultInterface("", -1, false, false)
        } else {
            listener?.updateDefaultInterface(current.interfaceName, current.interfaceIndex, current.isMetered(), false)
        }
    }

    override fun openTun(options: TunOptions): Int = SingboxLog.stage("openTun") {
        SingboxLog.event("openTun started")
        if (!active() || VpnService.prepare(service) != null || hasTun) {
            throw SingboxPlatformFailure("VPN permission or ownership is unavailable")
        }
        if (network.value == null) throw SingboxPlatformFailure("No physical network")
        val builder = service.Builder().setSession("OneTap VPN").setMtu(options.getMTU())
        options.inet4Address.forEachPrefix { builder.addAddress(it.address(), it.prefix()) }
        options.inet6Address.forEachPrefix { builder.addAddress(it.address(), it.prefix()) }
        if (options.autoRoute) {
            val dns = options.getDNSServerAddress()
            if (!dns.hasNext()) throw SingboxPlatformFailure("No TUN DNS address")
            dns.forEachString { builder.addDnsServer(it) }
            builder.addTunRoutes(options.inet4RouteRange, options.inet4Address, "0.0.0.0")
            builder.addTunRoutes(options.inet6RouteRange, options.inet6Address, "::")
        }
        if (!active()) throw SingboxPlatformFailure("VPN ownership changed")
        val descriptor = builder.establish() ?: throw SingboxPlatformFailure("Android did not establish the TUN")
        // libbox duplicates this descriptor. Its original remains owned by this attempt.
        tun = descriptor
        SingboxLog.event("openTun established")
        descriptor.fd
    }

    override fun autoDetectInterfaceControl(fd: Int) {
        try {
            // Let Android choose the underlying network of the protected socket.
            if (!active() || !service.protect(fd)) {
                throw SingboxPlatformFailure("VPN socket protection was rejected")
            }
            if (protectionLogged.compareAndSet(false, true)) SingboxLog.event("protect(fd) succeeded")
        } catch (failure: Exception) {
            if (protectionFailureLogged.compareAndSet(false, true)) SingboxLog.failed("protect(fd)", failure)
            throw failure
        }
    }

    override fun usePlatformAutoDetectInterfaceControl() = true

    fun writeLog(message: String, isError: Boolean) {
        if (!active()) return
        val diagnostic = singboxCoreDiagnostic(message)
        if (isError) Log.e("XraySingboxCore", diagnostic) else Log.w("XraySingboxCore", diagnostic)
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        this.listener = listener
        publishDefaultInterface(network.value)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        if (this.listener === listener) this.listener = null
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val value = network.value
        val interfaces = if (value != null) listOf(BoxInterface().apply {
            setName(value.interfaceName)
            index = value.interfaceIndex
            mtu = value.mtu
            addresses = value.links.linkAddresses.mapNotNull {
                it.address.hostAddress?.substringBefore('%')?.let { host -> "$host/${it.prefixLength}" }
            }.stringIterator()
            setDNSServer(value.links.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }.stringIterator())
            gateway = value.links.routes.filter { it.isDefaultRoute }
                .mapNotNull { it.gateway?.hostAddress?.substringBefore('%') }.stringIterator()
            metered = value.isMetered()
            flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            type = when {
                value.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                value.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                value.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
        }) else emptyList()
        val iterator = interfaces.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext() = iterator.hasNext()
            override fun next() = iterator.next()
        }
    }

    override fun localDNSTransport() = object : LocalDNSTransport {
        override fun raw() = false
        override fun exchange(ctx: ExchangeContext, message: ByteArray) { throw IOException() }
        override fun lookup(ctx: ExchangeContext, family: String, domain: String) {
            val target = network.value?.network ?: throw IOException()
            if (!active()) throw IOException()
            val addresses = target.getAllByName(domain).filter {
                when (family) {
                    "ip4" -> it is Inet4Address
                    "ip6" -> it is Inet6Address
                    else -> false
                }
            }
            ctx.success(addresses.mapNotNull { it.hostAddress?.substringBefore('%') }.joinToString("\n"))
        }
    }

    fun release(): Boolean {
        listener = null
        val connectionReleased = synchronized(watchLock) {
            if (!watching) true else runCatching {
                connectivity.unregisterNetworkCallback(networkCallback)
                watching = false
                networkState.value = null
            }.onFailure { SingboxLog.failed("Stop physical network monitor", it) }.isSuccess
        }
        val descriptor = tun
        tun = null
        val descriptorReleased = runCatching { descriptor?.close() }
            .onFailure { SingboxLog.failed("Close TUN", it) }.isSuccess
        return connectionReleased && descriptorReleased
    }

    override fun underNetworkExtension() = false // Apple NetworkExtension only.
    override fun includeAllNetworks() = false
    override fun readWIFIState(): WIFIState? = null
    override fun registerMyInterface(name: String) = Unit
    override fun clearDNSCache() = Unit
    override fun sendNotification(notification: Notification) = Unit
    override fun cancelNotification(identifier: String, typeID: Int) = Unit
    override fun startNeighborMonitor(listener: NeighborUpdateListener) { throw IOException() }
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) = Unit
    override fun usePlatformBridge() = false
    override fun createBridge(options: BridgeOptions): BridgeSession = throw IOException()
    override fun usePlatformShell() = false
    override fun checkPlatformShell() { throw IOException() }
    override fun openShellSession(
        user: PlatformUser, command: String, environ: StringIterator, term: String, rows: Int, cols: Int
    ): ShellSession = throw IOException()
    override fun lookupUser(username: String): PlatformUser = throw IOException()
    override fun lookupSFTPServer(): String = throw IOException()
    override fun readSystemSSHHostKey(): String = throw IOException()
    override fun tailscaleHostname(): String = ""
    override fun findConnectionOwner(
        ipProtocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int
    ): ConnectionOwner = throw IOException()
}

private fun SingboxAndroidPlatform.PhysicalNetwork.isMetered(): Boolean =
    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

private inline fun RoutePrefixIterator.forEachPrefix(action: (RoutePrefix) -> Unit) {
    while (hasNext()) action(next())
}

private fun VpnService.Builder.addTunRoutes(routes: RoutePrefixIterator, addresses: RoutePrefixIterator, default: String) {
    if (routes.hasNext()) {
        routes.forEachPrefix { addRoute(it.address(), it.prefix()) }
    } else if (addresses.hasNext()) {
        addRoute(default, 0)
    }
}

private inline fun StringIterator.forEachString(action: (String) -> Unit) {
    while (hasNext()) action(next())
}

private fun List<String>.stringIterator(): StringIterator {
    val iterator = iterator()
    return object : StringIterator {
        override fun len() = size
        override fun hasNext() = iterator.hasNext()
        override fun next() = iterator.next()
    }
}
