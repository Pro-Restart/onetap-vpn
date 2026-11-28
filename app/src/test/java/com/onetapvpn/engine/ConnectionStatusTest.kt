package com.onetapvpn.engine

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionStatusTest {
    @Test fun statusIsSharedAndStaleStopCannotCancelTheCurrentAttempt() = runTest {
        val engines = listOf(StatusEngine(), StatusEngine())
        val controller = SessionController(backgroundScope, { engines[it.label.toInt()] })
        val owner = controller.attach()
        val first = ServerProfile(Engine.FREETURN, "synthetic", "0")
        val second = first.copy(label = "1")
        controller.connect(owner, first)
        runCurrent()
        val oldId = checkNotNull(controller.state.value.attemptId)
        assertEquals(SessionPhase.CONNECTING, controller.state.value.phase)
        engines[0].report(EngineEvent.CONNECTED)
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, controller.state.value.phase)
        controller.connect(owner, second)
        runCurrent()
        assertEquals(SessionPhase.DISCONNECTING, controller.state.value.phase)
        engines[0].release.complete(StopResult.RELEASED)
        runCurrent()
        val currentId = checkNotNull(controller.state.value.attemptId)
        assertNull(controller.disconnectAttempt(owner, oldId))
        engines[0].report(EngineEvent.CONNECTED)
        engines[1].report(EngineEvent.WAITING_FOR_NETWORK)
        runCurrent()
        assertEquals(SessionPhase.WAITING_FOR_NETWORK, controller.state.value.phase)
        assertTrue(controller.state.value.canDisconnect)
        assertEquals(owner.state.value, controller.state.value)
        val stop = async { controller.disconnectAttempt(owner, currentId) }
        runCurrent()
        assertFalse(stop.isCompleted)
        assertNull(controller.disconnectAttempt(owner, currentId))
        engines[1].release.complete(StopResult.TIMED_OUT)
        assertEquals(StopResult.TIMED_OUT, stop.await())
        controller.detach(owner)
        runCurrent()
        assertEquals(SessionError.STOP_UNCONFIRMED, controller.state.value.failure?.kind)
        assertEquals(1, engines[1].stops)
    }

    private class StatusEngine : PreparedVpnSession {
        override val reportsConnectionState = true
        val release = CompletableDeferred<StopResult>()
        var stops = 0
        lateinit var report: (EngineEvent) -> Unit
        override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) {
            report = { onEvent(id, it) }
        }
        override suspend fun disconnect(id: Long): StopResult {
            stops++
            return release.await()
        }
    }
}
