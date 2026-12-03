package com.onetapvpn.engine

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class XraySingboxEngineTest {
    private val link = "vless://synthetic@example.com:443"

    @Test fun doNotStopTheCurrentTunnelWhenNativeLibraryOrDerPinIsUnavailable() = runTest {
        var stops = 0
        val active = object : PreparedVpnSession {
            override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) = Unit
            override suspend fun disconnect(id: Long): StopResult {
                stops++
                return StopResult.RELEASED
            }
        }
        val engine = XraySingboxEngine()
        val controller = SessionController(backgroundScope, prepare = {
            if (it.engine == Engine.XRAY_SINGBOX) engine.prepare(it.rawLink) else active
        })
        val owner = controller.attach()
        controller.connect(owner, ServerProfile(Engine.TRUSTTUNNEL, "tt://synthetic", "Old"))
        runCurrent()
        val attempt = owner.state.value.attemptId
        controller.connect(owner, profile(link))
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
        assertEquals(attempt, owner.state.value.attemptId)
        assertTrue(owner.state.value.error.orEmpty().contains("libbox.aar"))
        assertEquals(0, stops)

        controller.connect(owner, profile("hy2://demo@example.com?insecure=1&pinSHA256=${"ab".repeat(32)}"))
        runCurrent()
        assertEquals(attempt, owner.state.value.attemptId)
        assertTrue(owner.state.value.error.orEmpty().contains("pinSHA256"))
        assertEquals(0, stops)
    }

    @Test fun asyncBackendEventsAreScopedToTheAttemptAndStopIsIdempotentAfterRelease() = runTest {
        val backend = FakeRuntime()
        val prepared = XraySingboxEngine(backend) { "192.0.2.53" }.prepare(link)
        val events = mutableListOf<EngineEvent>()
        prepared.connect(5) { _, event -> events.add(event) }
        assertEquals(listOf(EngineEvent.WAITING_FOR_NETWORK), events)
        backend.stop = StopResult.TIMED_OUT
        assertEquals(StopResult.TIMED_OUT, prepared.disconnect(5))
        backend.stop = StopResult.RELEASED
        assertEquals(StopResult.RELEASED, prepared.disconnect(5))
        assertEquals(StopResult.RELEASED, prepared.disconnect(5))
        assertEquals(2, backend.stops)
    }

    @Test fun cancellingPartialStartRunsCleanupAndFailedStopBlocksReplacement() = runTest {
        val backend = FakeRuntime().apply {
            holdStart = true
            stop = StopResult.TIMED_OUT
        }
        val engine = XraySingboxEngine(backend) { "192.0.2.53" }
        val controller = SessionController(backgroundScope, prepare = { engine.prepare(it.rawLink) })
        val owner = controller.attach()
        controller.connect(owner, profile(link))
        runCurrent()
        assertEquals(SessionPhase.WAITING_FOR_NETWORK, owner.state.value.phase)
        controller.connect(owner, profile("vless://other@example.com:443"))
        runCurrent()
        assertEquals(1, backend.starts)
        assertEquals(1, backend.cancellations)
        assertEquals(1, backend.stops)
        assertEquals(SessionError.STOP_UNCONFIRMED, owner.state.value.failure?.kind)
    }

    private fun profile(uri: String) = ServerProfile(Engine.XRAY_SINGBOX, uri, "Xray")

    private class FakeRuntime : SingboxRuntime {
        var holdStart = false
        var stop = StopResult.RELEASED
        var starts = 0
        var stops = 0
        var cancellations = 0

        override suspend fun prepare(config: String): PreparedVpnSession =
            object : PreparedVpnSession {
                override val reportsConnectionState = true

                override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) {
                    starts++
                    onEvent(id + 1, EngineEvent.CONNECTED)
                    onEvent(id, EngineEvent.WAITING_FOR_NETWORK)
                    if (holdStart) {
                        try {
                            awaitCancellation()
                        } finally {
                            cancellations++
                        }
                    }
                }

                override suspend fun disconnect(id: Long): StopResult {
                    stops++
                    return stop
                }
            }
    }
}
