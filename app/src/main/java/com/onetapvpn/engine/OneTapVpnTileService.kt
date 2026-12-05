package com.onetapvpn.engine

import android.app.PendingIntent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.compose.runtime.snapshotFlow
import com.onetapvpn.ui.MainActivity
import com.onetapvpn.ui.profileDisplayName
import com.onetapvpn.ui.ProcessProfileCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

class OneTapVpnTileService : TileService() {
    private var observation: Job? = null
    private var command: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        observation?.cancel()
        observation = CoroutineScope(Dispatchers.Main.immediate).launch {
            AppVpnService.states(this@OneTapVpnTileService).collect { session ->
                qsTile?.apply {
                    state = if (session.canDisconnect) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                    label = when {
                        session.phase == SessionPhase.CONNECTED && session.label != null -> "Подключено: ${profileDisplayName(session.label)}"
                        session.canDisconnect -> session.displayText()
                        else -> "Отключено"
                    }
                    updateTile()
                }
            }
        }
    }

    override fun onStopListening() {
        observation?.cancel()
        super.onStopListening()
    }

    override fun onDestroy() {
        observation?.cancel()
        command?.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val state = AppVpnService.states(this).value
        if (state.phase == SessionPhase.DISCONNECTING) return
        val attempt = state.attemptId
        if (attempt != null && state.canDisconnect) {
            AppVpnService.stop(this, attempt)
            return
        }
        if (command?.isActive == true) return
        if (isLocked || VpnService.prepare(this) != null) {
            openApp()
            return
        }
        command = CoroutineScope(Dispatchers.Main.immediate).launch {
            val catalog = ProcessProfileCatalog.get(application)
            withTimeoutOrNull(2_000) { snapshotFlow { catalog.loadingCatalog }.first { !it } }
            if (AppVpnService.states(this@OneTapVpnTileService).value.canDisconnect) return@launch
            val profile = catalog.selected?.backgroundProfile(this@OneTapVpnTileService, catalog.freeTurnMode)
            if (profile == null || runCatching { AppVpnService.start(this@OneTapVpnTileService, profile) }.isFailure) {
                openApp()
            }
        }
    }

    private fun openApp() {
        val open = MainActivity.tileConnectIntent(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(open)
        }
    }
}
