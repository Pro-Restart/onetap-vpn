package com.onetapvpn.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VpnServiceBindingTest {
    @Test
    fun badIntentCannotStopAnActiveTunnelAndEmptyRestartDoesNotStartOne() = runTest {
        val engine = FakeSession()
        val controller = SessionController(backgroundScope, prepare = { engine })
        val actions = FakeActions()
        val binding = VpnServiceBinding(controller, backgroundScope, actions)
        assertTrue(binding.start(1) { profile() })
        runCurrent()
        assertFalse(binding.start(2) { vpnProfile("unknown", "synthetic", "") })
        assertFalse(binding.start(3) { vpnProfile(null, null, null) })
        runCurrent()
        assertEquals(0, engine.stops)
        assertEquals(1, engine.starts)
        assertEquals(SessionPhase.CONNECTED, actions.lastState?.phase)
        assertTrue(actions.stoppedIds.isEmpty())
        assertEquals(1, actions.errors)

        binding.destroy()
        runCurrent()
        val empty = FakeActions()
        val restarted = VpnServiceBinding(controller, backgroundScope, empty)
        assertFalse(restarted.start(4) { null })
        runCurrent()
        assertEquals(0, empty.promotions)
        assertEquals(listOf(4), empty.stoppedIds)
        assertEquals(1, engine.starts)
    }

    @Test
    fun failedFirstForegroundPromotionNeverRunsTheEngine() = runTest {
        val engine = FakeSession()
        val controller = SessionController(backgroundScope, prepare = { engine })
        val actions = FakeActions(failPromotion = true)
        val binding = VpnServiceBinding(controller, backgroundScope, actions)
        assertFalse(binding.start(1) { profile() })
        runCurrent()
        assertEquals(0, engine.starts)
        assertEquals(1, actions.errors)
        assertEquals(1, actions.removals)
        assertEquals(listOf(1), actions.stoppedIds)
    }

    @Test
    fun revokeRemovesForegroundAndStopsAfterDisconnectThrows() = runTest {
        val engine = FakeSession(onStop = { error("synthetic") })
        val controller = SessionController(backgroundScope, prepare = { engine })
        val actions = FakeActions()
        val binding = VpnServiceBinding(controller, backgroundScope, actions)
        binding.start(1) { profile() }
        runCurrent()
        binding.revoke()
        binding.stop(2)
        runCurrent()
        assertEquals(1, engine.stops)
        assertEquals(1, actions.errors)
        assertEquals(1, actions.removals)
        assertEquals(listOf(2), actions.stoppedIds)
        binding.destroy()
        runCurrent()
        assertEquals(1, actions.removals)
        assertEquals(1, engine.stops)
    }

    @Test
    fun timeoutDoesNotWaitForBlockingCleanupBeforeStoppingService() = runTest {
        val released = CompletableDeferred<StopResult>()
        val engine = FakeSession(onStop = { released.await() })
        val controller = SessionController(backgroundScope, prepare = { engine }, stopTimeoutMillis = 100)
        val actions = FakeActions()
        val binding = VpnServiceBinding(controller, backgroundScope, actions)
        binding.start(1) { profile() }
        runCurrent()
        binding.stop(2)
        runCurrent()
        assertTrue(actions.stoppedIds.isEmpty())
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, actions.errors)
        assertEquals(1, actions.removals)
        assertEquals(listOf(2), actions.stoppedIds)
        released.complete(StopResult.RELEASED)
        runCurrent()
        assertEquals(listOf(2), actions.stoppedIds)
    }

    @Test
    fun destructionDetachesActionsWhileProcessCleanupContinues() = runTest {
        val released = CompletableDeferred<StopResult>()
        val first = FakeSession(onStop = { released.await() })
        val second = FakeSession()
        val controller = SessionController(backgroundScope, prepare = { if (it.label == "first") first else second })
        val oldActions = FakeActions()
        val old = VpnServiceBinding(controller, backgroundScope, oldActions)
        old.start(1) { profile("first") }
        runCurrent()
        old.destroy()
        runCurrent()
        assertEquals(1, oldActions.removals)
        assertEquals(1, first.stops)

        val newActions = FakeActions()
        val replacement = VpnServiceBinding(controller, backgroundScope, newActions)
        replacement.start(2) { profile("second") }
        runCurrent()
        assertEquals(0, second.starts)
        released.complete(StopResult.RELEASED)
        runCurrent()
        assertEquals(1, second.starts)
        assertEquals("second", newActions.lastState?.label)
        assertTrue(oldActions.stoppedIds.isEmpty())
        assertTrue(newActions.stoppedIds.isEmpty())
        assertEquals(0, newActions.removals)
    }

    private class FakeActions(private val failPromotion: Boolean = false) : VpnServiceBinding.Actions {
        var promotions = 0
        var removals = 0
        var errors = 0
        var lastState: SessionState? = null
        val stoppedIds = mutableListOf<Int>()

        override fun startForeground() {
            promotions++
            if (failPromotion) error("synthetic")
        }

        override fun showState(state: SessionState) {
            lastState = state
        }

        override fun reportFailure(message: String) {
            errors++
        }

        override fun removeForeground() {
            removals++
        }

        override fun stopService(startId: Int) {
            stoppedIds += startId
        }
    }
}
