package com.onetapvpn.engine

import android.content.Context
import android.util.Log
import com.adguard.trusttunnel.AppNotifier
import com.adguard.trusttunnel.DeepLink
import com.adguard.trusttunnel.VpnService as TrustTunnelVpnService
import com.adguard.trusttunnel.VpnState
import java.io.File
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
                TrustTunnelVpnService.setAppNotifier(logFile, processNotifier)
                initialized = true
            }
            return processNotifier.attach {
                if (it == VpnState.CONNECTED.code) notify(TrustTunnelEvent.LegacyConnected)
            }
        }

        override fun start(id: Long, config: String) {
            Log.d(TAG, "Starting TrustTunnel (prepared config length=${config.length})")
            TrustTunnelVpnService.start(context, config, fallIntoRecovery = false)
        }

        override fun stop(id: Long): TrustTunnelStop {
            TrustTunnelVpnService.stop(context)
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

    @Synchronized
    fun attach(deliver: (Int) -> Unit): AutoCloseable {
        listener = deliver
        return AutoCloseable {
            synchronized(this) {
                if (listener === deliver) listener = null
            }
        }
    }

    @Synchronized
    override fun onStateChanged(state: Int) {
        listener?.invoke(state)
    }

    override fun onConnectionInfo(info: String) = Unit
}
