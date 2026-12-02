package com.onetapvpn.dispatcher

import android.content.Context
import android.util.Log
import com.onetapvpn.engine.AmneziaWgEngine
import com.onetapvpn.engine.AndroidFreeTurn
import com.onetapvpn.engine.PreparedVpnSession
import com.onetapvpn.engine.SingboxRuntimeBinding
import com.onetapvpn.engine.TrustTunnelEngine
import com.onetapvpn.engine.XraySingboxEngine
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile

internal class EngineDispatcher(context: Context) {
    private val appContext = context.applicationContext
    private val trustTunnel by lazy { TrustTunnelEngine(context.applicationContext) }
    private val amneziaWg by lazy { AmneziaWgEngine(context.applicationContext) }
    private val singbox by lazy {
        XraySingboxEngine(SingboxRuntimeBinding.runtime) { Log.d("XraySingbox", it) }
    }

    suspend fun prepare(profile: ServerProfile): PreparedVpnSession = when (profile.engine) {
        Engine.TRUSTTUNNEL -> trustTunnel.prepare(profile.rawLink)
        Engine.AMNEZIA_WG -> amneziaWg.prepare(profile)
        Engine.XRAY_SINGBOX -> singbox.prepare(profile.rawLink)
        Engine.FREETURN -> AndroidFreeTurn.prepare(appContext, profile.rawLink)
    }
}
