package com.onetapvpn.engine

import android.content.Context
import android.util.Log
import com.adguard.trusttunnel.AppNotifier
import com.adguard.trusttunnel.DeepLink
import com.adguard.trusttunnel.VpnPrepareActivity
import com.adguard.trusttunnel.VpnService as TrustTunnelVpnService
import com.adguard.trusttunnel.VpnState
import com.onetapvpn.model.ServerProfile
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class TrustTunnelEngine(private val context: Context) : VpnEngine, AppNotifier {

    companion object {
        private const val TAG = "TrustTunnelEngine"
        private const val CONNECTION_TIMEOUT_MS = 30_000L
    }

    private val connection = TrustTunnelConnection(CONNECTION_TIMEOUT_MS)
    private var initialized = false

    override suspend fun connect(profile: ServerProfile) = withContext(Dispatchers.IO) {
        if (!initialized) {
            Log.d(TAG, "Initializing TrustTunnel SDK")
            TrustTunnelVpnService.initialize(context)
            val queryLogFile = File(context.filesDir, "trusttunnel_query_log.dat")
            TrustTunnelVpnService.setAppNotifier(queryLogFile, this@TrustTunnelEngine)
            initialized = true
        }

        // The SDK's preparation activity waits for the Android VPN permission result.
        if (!TrustTunnelVpnService.isPrepared(context)) {
            Log.i(TAG, "Preparing VPN through TrustTunnel activity")
            VpnPrepareActivity.start(context)
        }

        connection.connect(
            rawLink = profile.rawLink,
            decode = { DeepLink.decode(it) },
            start = { config ->
                Log.d(TAG, "Starting TrustTunnel (prepared config length=${config.length})")
                TrustTunnelVpnService.start(context, config, fallIntoRecovery = false)
            },
            stop = { TrustTunnelVpnService.stop(context) }
        )
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        connection.cancelPending()
        TrustTunnelVpnService.stop(context)
        connection.onStateChanged(VpnState.DISCONNECTED.code)
    }

    override fun isConnected(): Boolean = connection.isConnected

    override fun onStateChanged(state: Int) {
        Log.d(TAG, "TrustTunnel state=$state")
        connection.onStateChanged(state)
    }

    override fun onConnectionInfo(info: String) = Unit
}
