package com.onetapvpn.engine

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.OsConstants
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class SingboxAndroidPlatform(
    private val service: VpnService,
    private val active: () -> Boolean
) : PlatformInterface {
    internal data class PhysicalNetwork(
        val network: Network,
        val links: LinkProperties,
        val capabilities: NetworkCapabilities
    )

    companion object {
        fun findPhysicalNetwork(service: VpnService): PhysicalNetwork? =
            service.getSystemService(ConnectivityManager::class.java)?.let { findPhysicalNetwork(it, null) }

        @Suppress("DEPRECATION")
        private fun findPhysicalNetwork(connectivity: ConnectivityManager, excluded: Network?): PhysicalNetwork? {
            val default = connectivity.activeNetwork
            return connectivity.allNetworks.mapNotNull { candidate ->
                if (candidate == excluded) return@mapNotNull null
                val caps = connectivity.getNetworkCapabilities(candidate) ?: return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) return@mapNotNull null
                val links = connectivity.getLinkProperties(candidate) ?: return@mapNotNull null
                if (links.interfaceName.isNullOrBlank()) return@mapNotNull null
                PhysicalNetwork(candidate, links, caps)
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

    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var listener: InterfaceUpdateListener? = null
    val hasTun: Boolean get() = tun != null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh(excluded = network)
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = refresh()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = refresh()
    }

    fun startNetworkWatch() = synchronized(watchLock) {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        connectivity.registerNetworkCallback(request, networkCallback)
        watching = true
        refresh()
    }

    private fun refresh(excluded: Network? = null) = synchronized(watchLock) {
        if (!watching || !active()) return@synchronized
        networkState.value = findPhysicalNetwork(connectivity, excluded)
    }

    fun publishNetwork(current: PhysicalNetwork?) {
        if (!active()) return
        if (hasTun && !service.setUnderlyingNetworks(current?.let { arrayOf(it.network) } ?: emptyArray())) {
            throw IOException()
        }
        publishDefaultInterface(current)
    }

    private fun publishDefaultInterface(current: PhysicalNetwork?) {
        val name = current?.links?.interfaceName
        val index = name?.let { NetworkInterface.getByName(it)?.index }
        if (current == null || index == null || index <= 0) {
            listener?.updateDefaultInterface("", -1, false, false)
        } else {
            listener?.updateDefaultInterface(name, index, current.isMetered(), false)
        }
    }

    override fun openTun(options: TunOptions): Int {
        if (!active() || VpnService.prepare(service) != null || hasTun) throw IOException()
        val builder = service.Builder().setSession("OneTap VPN").setMtu(options.getMTU())
        options.inet4Address.forEachPrefix { builder.addAddress(it.address(), it.prefix()) }
        options.inet6Address.forEachPrefix { builder.addAddress(it.address(), it.prefix()) }
        if (options.autoRoute) {
            options.getDNSServerAddress().forEachString { builder.addDnsServer(it) }
            options.inet4RouteRange.forEachPrefix { builder.addRoute(it.address(), it.prefix()) }
            options.inet6RouteRange.forEachPrefix { builder.addRoute(it.address(), it.prefix()) }
        }
        if (!active()) throw IOException()
        val descriptor = builder.establish() ?: throw IOException()
        // libbox duplicates this descriptor. Its original remains owned by this attempt.
        tun = descriptor
        return descriptor.fd
    }

    override fun autoDetectInterfaceControl(fd: Int) {
        val underlying = network.value?.network ?: throw IOException()
        if (!active() || !service.protect(fd)) throw IOException()
        ParcelFileDescriptor.fromFd(fd).use { underlying.bindSocket(it.fileDescriptor) }
    }

    override fun usePlatformAutoDetectInterfaceControl() = true

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        this.listener = listener
        publishDefaultInterface(network.value)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        if (this.listener === listener) this.listener = null
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val value = network.value
        val name = value?.links?.interfaceName
        val system = name?.let(NetworkInterface::getByName)
        val interfaces = if (value != null && system != null && name != null) listOf(BoxInterface().apply {
            setName(name)
            index = system.index
            mtu = value.links.mtu.takeIf { it > 0 } ?: system.mtu
            addresses = value.links.linkAddresses.map { it.toString() }.stringIterator()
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
            }.isSuccess
        }
        val descriptor = tun
        tun = null
        val descriptorReleased = runCatching { descriptor?.close() }.isSuccess
        return connectionReleased && descriptorReleased
    }

    override fun underNetworkExtension() = false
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
