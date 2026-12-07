package com.onetapvpn.engine

import android.content.Context
import android.util.Log
import com.adguard.trusttunnel.AppNotifier
import com.adguard.trusttunnel.DeepLink
import com.adguard.trusttunnel.VpnService as TrustTunnelVpnService
import com.adguard.trusttunnel.VpnConfigStorage
import java.io.File
import com.onetapvpn.routing.AppBypassRepository
import kotlinx.coroutines.Dispatchers

internal class TrustTunnelEngine(context: Context) {
    private val engine = TrustTunnelSessions(LegacySdk(context.applicationContext), Dispatchers.IO)

    suspend fun prepare(rawLink: String): PreparedVpnSession = engine.prepare(rawLink)

    private class LegacySdk(private val context: Context) : TrustTunnelSdk {
        private var initialized = false
        override val usesLegacyEvents = true

        override fun isPrepared(): Boolean = TrustTunnelVpnService.isPrepared(context)

        override fun decode(rawLink: String): String = DeepLink.decode(rawLink)

        override fun observe(id: Long, notify: (TrustTunnelEvent) -> Unit): AutoCloseable {
            if (!initialized) {
                TrustTunnelVpnService.initialize(context)
                val logFile = File(context.filesDir, "trusttunnel_query_log.dat")
                val registration = processNotifier.attach(skipSnapshot = true) {
                    notify(TrustTunnelEvent.LegacyState(it))
                }
                try {
                    TrustTunnelVpnService.setAppNotifier(logFile, processNotifier)
                } catch (e: Exception) {
                    registration.close()
                    throw e
                }
                initialized = true
                return registration
            }
            return processNotifier.attach { notify(TrustTunnelEvent.LegacyState(it)) }
        }

        override fun start(id: Long, config: String) {
            Log.d(TAG, "Starting TrustTunnel (prepared config length=${config.length})")
            try {
                // SDK 1.3.0 VpnService.kt:314,324 supports CIDR exclusions only.
                val routingConfig = addTrustTunnelRouteExclusions(config, AppBypassRepository.get(context).settings.value.sites.trustTunnelPrefixes)
                TrustTunnelVpnService.start(context, routingConfig, fallIntoRecovery = false)
            } finally {
                // The explicit SDK start intent already carries the configuration.
                VpnConfigStorage(context).clear()
            }
        }

        override fun stop(id: Long): TrustTunnelStop {
            try {
                TrustTunnelVpnService.stop(context)
            } finally {
                VpnConfigStorage(context).clear()
            }
            return TrustTunnelStop.LEGACY_REQUESTED
        }
    }

    private companion object {
        const val TAG = "TrustTunnelEngine"
        val processNotifier = LegacyTrustTunnelNotifier()
    }
}

// SDK 1.3.0 retains this object for the process. Its delegate is scoped to one attempt.
internal class LegacyTrustTunnelNotifier : AppNotifier {
    private var listener: ((Int) -> Unit)? = null
    private var skipSnapshot = false

    @Synchronized
    fun attach(skipSnapshot: Boolean = false, deliver: (Int) -> Unit): AutoCloseable {
        if (skipSnapshot) this.skipSnapshot = true
        listener = deliver
        return AutoCloseable {
            synchronized(this) {
                if (listener === deliver) listener = null
            }
        }
    }

    @Synchronized
    override fun onStateChanged(state: Int) {
        if (skipSnapshot) {
            skipSnapshot = false
            return
        }
        listener?.invoke(state)
    }

    override fun onConnectionInfo(info: String) = Unit
}
