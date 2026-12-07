package com.onetapvpn.engine

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionControllerTest {
    @Test
    fun secondConnectStopsRegisteredFirstAttemptBeforeStarting() = runTest {
        val history = mutableListOf<String>()
        lateinit var owner: SessionController.Owner
        val first = FakeSession(
            onStart = {
                assertEquals(it, owner.state.value.attemptId)
                assertEquals(SessionPhase.CONNECTING, owner.state.value.phase)
                history += "first start"
                awaitCancellation()
            },
            onStop = { history += "first stop"; StopResult.RELEASED }
        )
        val second = FakeSession(onStart = { history += "second start" })
        val controller = SessionController(backgroundScope, prepare = {
            if (it.label == "first") first else second
        })
        owner = controller.attach()
        controller.connect(owner, profile("first"))
        runCurrent()
        controller.connect(owner, profile("second"))
        runCurrent()

        assertEquals(listOf("first start", "first stop", "second start"), history)
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
        assertEquals("second", owner.state.value.label)
    }

    @Test
    fun invalidSwitchKeepsCurrentTunnelAndReportsRequestError() = runTest {
        val first = FakeSession()
        val controller = SessionController(backgroundScope, prepare = {
            if (it.label != "first") throw SessionFailure("Неверный профиль.")
            first
        })
        val owner = controller.attach()
        controller.connect(owner, profile("first"))
        runCurrent()
        val previous = owner.state.value
        controller.connect(owner, profile("invalid"))
        runCurrent()

        assertEquals(previous.copy(failure = SessionProblem(SessionError.ENGINE, "Неверный профиль.")), owner.state.value)
        assertEquals(0, first.stops)
    }

    @Test
    fun failedReplacementNeverRestartsOldProfile() = runTest {
        val history = mutableListOf<String>()
        val first = FakeSession(
            onStart = { history += "first start" },
            onStop = { history += "first stop"; StopResult.RELEASED }
        )
        val second = FakeSession(
            onStart = { history += "second start"; throw SessionFailure("Ошибка нового профиля.") },
            onStop = { history += "second stop"; StopResult.RELEASED }
        )
        val controller = SessionController(backgroundScope, prepare = {
            history += "prepare " + it.label
            if (it.label == "first") first else second
        })
        val owner = controller.attach()
        controller.connect(owner, profile("first"))
        runCurrent()
        controller.connect(owner, profile("second"))
        runCurrent()

        assertEquals(
            listOf("prepare first", "first start", "prepare second", "first stop", "second start", "second stop"),
            history
        )
        assertEquals(SessionPhase.ERROR, owner.state.value.phase)
        assertEquals("Ошибка нового профиля.", owner.state.value.error)
    }

    @Test
    fun ignoresPreparationThatCompletesAfterCancellation() = runTest {
        val stale = FakeSession()
        val current = FakeSession()
        val ready = CompletableDeferred<Unit>()
        val controller = SessionController(backgroundScope, prepare = {
            if (it.label == "stale") {
                withContext(NonCancellable) { ready.await() }
                stale
            } else current
        })
        val owner = controller.attach()
        controller.connect(owner, profile("stale"))
        runCurrent()
        controller.connect(owner, profile("current"))
        runCurrent()
        ready.complete(Unit)
        runCurrent()

        assertEquals(0, stale.starts)
        assertEquals(1, current.starts)
        assertEquals("current", owner.state.value.label)
    }

    @Test
    fun stopAndRevokeDuringConnectShareOneCleanup() = runTest {
        val released = CompletableDeferred<StopResult>()
        var cancelled = false
        val engine = FakeSession(
            onStart = {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            },
            onStop = { released.await() }
        )
        val controller = SessionController(backgroundScope, prepare = { engine })
        val owner = controller.attach()
        controller.connect(owner, profile())
        runCurrent()

        val stop = controller.disconnect(owner)
        assertSame(stop, controller.revoke(owner))
        controller.detach(owner)
        runCurrent()
        assertTrue(cancelled)
        assertEquals(1, engine.stops)
        assertFalse(stop.isCompleted)
        engine.publish(EngineEvent.CONNECTED)
        runCurrent()
        assertEquals(SessionPhase.DISCONNECTING, owner.state.value.phase)
        released.complete(StopResult.RELEASED)
        runCurrent()
        assertEquals(StopResult.RELEASED, stop.await())
        assertEquals(1, engine.stops)
    }

    @Test
    fun bypassUpdateReusesActiveProfileAfterStopEvenWhenNoCatalogIsAvailable() = runTest {
        val history = mutableListOf<String>()
        val first = FakeSession(onStart = { history += "start" },
            onStop = { history += "stop"; StopResult.RELEASED })
        val replacement = FakeSession(onStart = { history += "restart" })
        val original = profile("active").copy(engine = Engine.MIHOMO)
        val prepared = mutableListOf<ServerProfile>()
        val controller = SessionController(backgroundScope, prepare = {
            prepared += it
            if (prepared.size == 1) first else replacement
        })
        val owner = controller.attach()
        controller.connect(owner, original)
        runCurrent()
        controller.restartForAppBypass(owner)
        runCurrent()
        assertEquals(listOf(original, original), prepared)
        assertEquals(listOf("start", "stop", "restart"), history)
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
    }

    @Test
    fun profileSwitchWaitsForReleaseAndRejectsAnOldNotificationAction() = runTest {
        val released = CompletableDeferred<StopResult>()
        val first = FakeSession(onStop = { released.await() })
        val second = FakeSession()
        val stale = FakeSession()
        val controller = SessionController(backgroundScope, prepare = {
            when (it.label) {
                "first" -> first
                "second" -> second
                else -> stale
            }
        })
        val owner = controller.attach()
        controller.connect(owner, profile("first"))
        runCurrent()
        controller.connect(owner, profile("second"))
        runCurrent()
        assertEquals(1, first.stops)
        assertEquals(0, second.starts)
        released.complete(StopResult.RELEASED)
        runCurrent()
        assertEquals(1, second.starts)
        controller.connect(owner, profile("stale"), expectedAttempt = first.attemptId)
        runCurrent()
        assertEquals(0, stale.starts)
        assertEquals("second", owner.state.value.label)
    }

    @Test
    fun ignoresConnectedFromPreviousAttempt() = runTest {
        val first = FakeSession()
        val second = FakeSession(onStart = { awaitCancellation() })
        val controller = SessionController(backgroundScope, prepare = {
            if (it.label == "first") first else second
        })
        val owner = controller.attach()
        controller.connect(owner, profile("first"))
        runCurrent()
        controller.connect(owner, profile("second"))
        runCurrent()
        first.publish(EngineEvent.CONNECTED)
        runCurrent()
        assertEquals(SessionPhase.CONNECTING, owner.state.value.phase)
        assertEquals(second.attemptId, owner.state.value.attemptId)
        second.publish(EngineEvent.CONNECTED)
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
    }

    @Test
    fun disconnectExceptionBlocksReplacementAndCanBeReportedAfterwards() = runTest {
        val first = FakeSession(onStop = { throw IllegalStateException("synthetic") })
        val second = FakeSession()
        val controller = SessionController(backgroundScope, prepare = { if (it.label == "first") first else second })
        val owner = controller.attach()
        controller.connect(owner, profile("first"))
        runCurrent()
        controller.connect(owner, profile("second"))
        runCurrent()
        assertEquals(SessionPhase.ERROR, owner.state.value.phase)
        assertEquals(0, second.starts)
        val stop = controller.disconnect(owner)
        runCurrent()
        assertEquals(StopResult.FAILED, stop.await())
        assertEquals(1, first.stops)
    }

    @Test
    fun timeoutBlocksNewOwnersUntilLateReleaseAndDiscardsQueuedSwitch() = runTest {
        val release = CompletableDeferred<StopResult>()
        val first = FakeSession(onStop = { release.await() })
        val second = FakeSession()
        val controller = SessionController(
            backgroundScope, prepare = { if (it.label == "first") first else second }, stopTimeoutMillis = 100
        )
        val owner = controller.attach()
        controller.connect(owner, profile("first"))
        runCurrent()
        val stop = controller.disconnect(owner)
        val replacement = controller.attach()
        controller.connect(replacement, profile("second"))
        runCurrent()
        advanceTimeBy(100)
        runCurrent()
        assertEquals(StopResult.TIMED_OUT, stop.await())
        assertEquals(0, second.starts)
        assertEquals(SessionPhase.ERROR, replacement.state.value.phase)

        release.complete(StopResult.RELEASED)
        runCurrent()
        assertEquals(0, second.starts)
        controller.connect(replacement, profile("second"))
        runCurrent()
        assertEquals(1, second.starts)
        assertEquals(SessionPhase.CONNECTED, replacement.state.value.phase)
    }
}

internal fun profile(label: String = "fixture") = ServerProfile(Engine.AMNEZIA_WG, "synthetic", label)

internal class FakeSession(
    private val onStart: suspend (Long) -> Unit = {},
    private val onStop: suspend () -> StopResult = { StopResult.RELEASED }
) : PreparedVpnSession {
    var starts = 0
        private set
    var stops = 0
        private set
    var attemptId: Long = 0
        private set
    private lateinit var listener: (Long, EngineEvent) -> Unit

    override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) {
        starts++
        attemptId = id
        listener = onEvent
        onStart(id)
    }

    override suspend fun disconnect(id: Long): StopResult {
        stops++
        return onStop()
    }

    fun publish(event: EngineEvent) = listener(attemptId, event)
}
