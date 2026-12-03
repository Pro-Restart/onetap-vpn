package com.onetapvpn.dispatcher

import com.onetapvpn.engine.EngineEvent
import com.onetapvpn.engine.PreparedVpnSession
import com.onetapvpn.engine.StopResult
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.LinkParser
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class EngineDispatcherTest {
    @Test fun profilesUseOnlyTheirOwnEngine() = runTest {
        val calls = mutableListOf<Engine>()
        val session = object : PreparedVpnSession {
            override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) = Unit
            override suspend fun disconnect(id: Long) = StopResult.RELEASED
        }
        val dispatcher = EngineDispatcher(
            { calls += Engine.TRUSTTUNNEL; session },
            { calls += Engine.AMNEZIA_WG; session },
            { calls += Engine.MIHOMO; session },
            { calls += Engine.FREETURN; session }
        )
        val profiles = LinkParser.parse(
            "vless://00000000-0000-4000-8000-000000000001@edge.example.invalid:443\n" +
                "hysteria2://dummy-auth@edge.example.invalid:443\n" +
                "mierus://dummy-user:dummy-pass@edge.example.invalid:443?protocol=TCP\n" +
                "tt://synthetic"
        ) + listOf(
            ServerProfile(Engine.AMNEZIA_WG, "synthetic", "WireGuard"),
            ServerProfile(Engine.FREETURN, "synthetic", "FreeTurn")
        )
        for (profile in profiles) assertSame(session, dispatcher.prepare(profile))
        assertEquals(listOf(Engine.MIHOMO, Engine.MIHOMO, Engine.MIHOMO, Engine.TRUSTTUNNEL,
            Engine.AMNEZIA_WG, Engine.FREETURN), calls)
    }
}
