package com.onetapvpn.dispatcher

import android.content.Context
import com.onetapvpn.engine.AmneziaWgEngine
import com.onetapvpn.engine.AndroidFreeTurn
import com.onetapvpn.engine.MihomoEngine
import com.onetapvpn.engine.PreparedVpnSession
import com.onetapvpn.engine.TrustTunnelEngine
import com.onetapvpn.engine.XraySingboxEngine
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile

internal class EngineDispatcher(
    private val trustTunnel: suspend (String) -> PreparedVpnSession,
    private val wireGuard: suspend (ServerProfile) -> PreparedVpnSession,
    private val mihomo: suspend (ServerProfile) -> PreparedVpnSession,
    private val freeTurn: suspend (String) -> PreparedVpnSession,
    private val legacySingbox: suspend (String) -> PreparedVpnSession = { XraySingboxEngine().prepare(it) }
) {
    private class Services(val context: Context) {
        val trustTunnel by lazy { TrustTunnelEngine(context) }
        val wireGuard by lazy { AmneziaWgEngine(context) }
    }

    private constructor(services: Services) : this(
        { services.trustTunnel.prepare(it) },
        { services.wireGuard.prepare(it) },
        MihomoEngine::prepare,
        { AndroidFreeTurn.prepare(services.context, it) }
    )

    constructor(context: Context) : this(Services(context.applicationContext))

    suspend fun prepare(profile: ServerProfile): PreparedVpnSession = when (profile.engine) {
        Engine.TRUSTTUNNEL -> trustTunnel(profile.rawLink)
        Engine.AMNEZIA_WG -> wireGuard(profile)
        Engine.MIHOMO -> mihomo(profile)
        Engine.XRAY_SINGBOX -> legacySingbox(profile.rawLink)
        Engine.FREETURN -> freeTurn(profile.rawLink)
    }
}
