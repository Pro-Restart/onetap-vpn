package com.onetapvpn.engine

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FreeTurnEngineTest {
    @Test fun `a stream without a handshake does not mark the attempt connected`() = runTest {
        val runner = FakeRunner()
        val engine = engine(runner)
        val events = mutableListOf<Pair<Long, EngineEvent>>()
        val job = backgroundScope.async { engine.connect(7) { id, event -> events.add(id to event) } }
        runCurrent()
        runner.signal(FreeTurnSignal.Status(transportReady = true, handshake = false))
        runCurrent()
        assertTrue(events.isEmpty())
        runner.signal(FreeTurnSignal.Status(transportReady = true, handshake = true))
        runCurrent()
        assertEquals(listOf(7L to EngineEvent.CONNECTED), events)
        job.cancel()
    }

    @Test fun `stop during start requests a single stop and waits for confirmed release`() = runTest {
        val runner = FakeRunner(start = { awaitCancellation() })
        val engine = engine(runner)
        val start = backgroundScope.async { engine.connect(1) { _, _ -> } }
        runCurrent()
        start.cancel()
        val first = async { engine.disconnect(1) }
        val duplicate = async { engine.disconnect(1) }
        runCurrent()
        assertEquals(1, runner.stops)
        assertFalse(first.isCompleted)
        assertFalse(duplicate.isCompleted)
        runner.released.complete(true)
        assertEquals(StopResult.RELEASED, first.await())
        assertEquals(StopResult.RELEASED, duplicate.await())
    }

    @Test fun `failed establishment and transfer never leak the host descriptor`() = runTest {
        var closes = 0
        var transfers = 0
        assertEquals(FreeTurnError.TUN, failure {
            handoffFreeTurnTun<AutoCloseable>({ null }) { transfers++ }
        })
        assertEquals(0, transfers)
        val descriptor = AutoCloseable { closes++ }
        assertEquals(FreeTurnError.START, failure {
            handoffFreeTurnTun({ descriptor }) {
                transfers++
                assertEquals(0, closes)
                throw FreeTurnFailure(FreeTurnError.START)
            }
        })
        assertEquals(1, transfers)
        assertEquals(1, closes)
        handoffFreeTurnTun({ AutoCloseable { closes++ } }) { transfers++ }
        assertEquals(2, transfers)
        assertEquals(2, closes)
    }

    @Test fun `stopping without process release expires rather than reporting success`() = runTest {
        val runner = FakeRunner()
        val engine = engine(runner)
        val job = backgroundScope.async { engine.connect(2) { _, _ -> } }
        runCurrent()
        job.cancel()
        val stopping = async { engine.disconnect(2) }
        advanceTimeBy(2_001)
        assertEquals(StopResult.TIMED_OUT, stopping.await())
    }

    @Test fun `failure reason and connection loss are propagated as typed errors`() = runTest {
        val runner = FakeRunner()
        val engine = engine(runner)
        val job = async { failure { engine.connect(1) { _, _ -> } } }
        runCurrent()
        runner.signal(FreeTurnSignal.Failed(FreeTurnError.PROTECT))
        assertEquals(FreeTurnError.PROTECT, job.await())

        val other = FakeRunner()
        val connected = engine(other)
        val job2 = async { failure { connected.connect(2) { _, _ -> } } }
        runCurrent()
        other.signal(FreeTurnSignal.Status(true, true))
        other.signal(FreeTurnSignal.Status(false, true))
        other.signal(FreeTurnSignal.Failed(FreeTurnError.NETWORK))
        assertEquals(FreeTurnError.NETWORK, job2.await())
    }

    @Test fun `network changes require a fresh handshake`() = runTest {
        val runner = FakeRunner()
        val engine = engine(runner)
        val events = mutableListOf<EngineEvent>()
        val job = backgroundScope.async { failure { engine.connect(31) { _, event -> events += event } } }
        runCurrent()
        runner.signal(FreeTurnSignal.Status(true, true))
        runCurrent()
        advanceTimeBy(50)
        runner.signal(FreeTurnSignal.Network(null))
        runCurrent()
        assertEquals(EngineEvent.WAITING_FOR_NETWORK, events.last())
        runner.signal(FreeTurnSignal.Network("synthetic-new-path"))
        runner.signal(FreeTurnSignal.Status(true, true, handshakeAgeSec = 10, observedAtMillis = 100))
        runCurrent()
        assertEquals(EngineEvent.RECONNECTING, events.last())
        runner.signal(FreeTurnSignal.Status(true, true, handshakeAgeSec = 0, observedAtMillis = 1_200))
        runCurrent()
        assertEquals(EngineEvent.CONNECTED, events.last())
        job.cancel()
    }

    @Test fun `unavailable network expires its own recovery window`() = runTest {
        val runner = FakeRunner()
        val job = async { failure { engine(runner).connect(12) { _, _ -> } } }
        runCurrent()
        runner.signal(FreeTurnSignal.Network(null))
        runCurrent()
        advanceTimeBy(120_001)
        assertEquals(FreeTurnError.RECOVERY_TIMEOUT, job.await())
    }

    @Test fun `late release unlocks a future switch after the controller deadline`() = runTest {
        val runner = FakeRunner()
        val engine = engine(runner)
        var targetStarts = 0
        val other = object : PreparedVpnSession {
            override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) { targetStarts++ }
            override suspend fun disconnect(id: Long) = StopResult.RELEASED
        }
        val controller = SessionController(backgroundScope, { if (it.engine == Engine.FREETURN) engine else other }, 500)
        val owner = controller.attach()
        val target = ServerProfile(Engine.AMNEZIA_WG, "synthetic", "WireGuard")
        controller.connect(owner, ServerProfile(Engine.FREETURN, "synthetic", "FreeTurn"))
        runCurrent()
        controller.connect(owner, target)
        runCurrent()
        advanceTimeBy(501)
        assertEquals(SessionPhase.ERROR, owner.state.value.phase)
        assertEquals(0, targetStarts)
        runner.released.complete(true)
        runCurrent()
        assertEquals(0, targetStarts)
        controller.connect(owner, target)
        runCurrent()
        assertEquals(1, targetStarts)
    }

    @Test fun `switch waits for worker death and ignores events from FreeTurn afterwards`() = runTest {
        val runner = FakeRunner()
        val engine = engine(runner)
        val controller = SessionController(backgroundScope, { profile ->
            if (profile.engine == Engine.FREETURN) engine
            else if (profile.rawLink == "invalid") throw SessionFailure("Invalid test profile.")
            else object : PreparedVpnSession {
                override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) = Unit
                override suspend fun disconnect(id: Long) = StopResult.RELEASED
            }
        })
        val owner = controller.attach()
        controller.connect(owner, ServerProfile(Engine.FREETURN, "synthetic", "FreeTurn"))
        runCurrent()
        runner.signal(FreeTurnSignal.Status(true, true))
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
        controller.connect(owner, ServerProfile(Engine.AMNEZIA_WG, "invalid", "Invalid"))
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
        assertEquals(0, runner.stops)
        runCurrent()
        controller.connect(owner, ServerProfile(Engine.AMNEZIA_WG, "valid", "Fallback test"))
        runCurrent()
        assertEquals(SessionPhase.DISCONNECTING, owner.state.value.phase)
        runner.released.complete(true)
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
        val current = owner.state.value
        runner.signal(FreeTurnSignal.Status(false, false))
        runCurrent()
        assertEquals(current, owner.state.value)
    }

    @Test fun `revoke waits for native shutdown`() = runTest {
        val runner = FakeRunner()
        val engine = engine(runner)
        val controller = SessionController(backgroundScope, { engine })
        val owner = controller.attach()
        controller.connect(owner, ServerProfile(Engine.FREETURN, "synthetic", "FreeTurn"))
        runCurrent()
        runCurrent()
        val stop = controller.revoke(owner)
        runCurrent()
        assertFalse(stop.isCompleted)
        runner.released.complete(true)
        assertEquals(StopResult.RELEASED, stop.await())
        assertEquals(1, runner.stops)
    }

    @Test fun `partial startup failure stops once and does not restart the previous engine`() = runTest {
        val runner = FakeRunner(start = { throw FreeTurnFailure(FreeTurnError.TUN) })
        val engine = engine(runner)
        var legacyStarts = 0
        val legacy = object : PreparedVpnSession {
            override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) { legacyStarts++ }
            override suspend fun disconnect(id: Long) = StopResult.RELEASED
        }
        val controller = SessionController(backgroundScope, { if (it.engine == Engine.FREETURN) engine else legacy })
        val owner = controller.attach()
        controller.connect(owner, ServerProfile(Engine.AMNEZIA_WG, "synthetic", "WireGuard"))
        runCurrent()
        controller.connect(owner, ServerProfile(Engine.FREETURN, "synthetic", "FreeTurn"))
        runCurrent()
        assertEquals(SessionPhase.DISCONNECTING, owner.state.value.phase)
        assertEquals(1, legacyStarts)
        assertEquals(1, runner.stops)
        runner.released.complete(true)
        runCurrent()
        assertEquals(SessionPhase.ERROR, owner.state.value.phase)
        assertEquals(FreeTurnError.TUN.userMessage, owner.state.value.error)
        assertEquals(1, legacyStarts)
    }

    private fun TestScope.engine(runner: FakeRunner) = FreeTurnEngine(
        { listener -> runner.also { it.signal = listener } },
        { testScheduler.currentTime }, connectTimeoutMillis = 500,
        releaseTimeoutMillis = 2_000
    )

    private suspend fun failure(action: suspend () -> Unit): FreeTurnError = try {
        action()
        error("Expected a FreeTurn failure")
    } catch (e: FreeTurnFailure) {
        e.code
    }

    private class FakeRunner(private val start: suspend () -> Unit = {}) : FreeTurnRun {
        lateinit var signal: (FreeTurnSignal) -> Unit
        var stops = 0
        val released = CompletableDeferred<Boolean>()

        override suspend fun start() = start.invoke()
        override fun requestStop() { stops++ }
        override suspend fun awaitRelease() = released.await()
    }
}
