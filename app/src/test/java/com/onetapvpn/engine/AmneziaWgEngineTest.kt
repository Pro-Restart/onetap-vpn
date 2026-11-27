package com.onetapvpn.engine

import com.wireguard.android.backend.Tunnel
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AmneziaWgEngineTest {
    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private val config = "[Interface]\nPrivateKey = $key\nAddress = 192.0.2.10/32\n"

    @Test
    fun parseDoesNotInvokeBackendAndOldDownDoesNotAffectReplacement() = runTest {
        val started = mutableListOf<Tunnel>()
        val engine = AmneziaWgEngine(StandardTestDispatcher(testScheduler)) { tunnel, state, config ->
            if (state == Tunnel.State.UP) {
                checkNotNull(config)
                started += tunnel
            } else {
                tunnel.onStateChange(Tunnel.State.DOWN)
            }
            state
        }
        engine.prepare(profile().copy(rawLink = config))
        assertTrue(started.isEmpty())

        val controller = SessionController(backgroundScope, prepare = engine::prepare)
        val owner = controller.attach()
        controller.connect(owner, profile("first").copy(rawLink = config))
        runCurrent()
        controller.connect(owner, profile("second").copy(rawLink = config))
        runCurrent()
        assertEquals(2, started.size)
        started.first().onStateChange(Tunnel.State.DOWN)
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
        assertEquals("second", owner.state.value.label)
    }

    @Test
    fun cancellationWaitsForBlockingBackendBeforeDown() = runTest {
        val inUp = AtomicBoolean()
        val upEntered = CompletableDeferred<Unit>()
        val allowUpToReturn = CountDownLatch(1)
        val downEntered = CompletableDeferred<Boolean>()
        Executors.newFixedThreadPool(2).asCoroutineDispatcher().use { worker ->
            val engine = AmneziaWgEngine(worker) { _, state, _ ->
                if (state == Tunnel.State.UP) {
                    inUp.set(true)
                    upEntered.complete(Unit)
                    try {
                        check(allowUpToReturn.await(5, TimeUnit.SECONDS))
                    } finally {
                        inUp.set(false)
                    }
                } else {
                    downEntered.complete(inUp.get())
                }
                state
            }
            val attempt = engine.prepare(profile().copy(rawLink = config))
            val connect = async { attempt.connect(1) { _, _ -> } }
            try {
                upEntered.await()
                connect.cancel()
                val stop = async { attempt.disconnect(1) }
                runCurrent()
                withContext(worker) { assertFalse(downEntered.isCompleted) }
                allowUpToReturn.countDown()
                assertEquals(StopResult.RELEASED, stop.await())
                assertFalse(downEntered.await())
            } finally {
                allowUpToReturn.countDown()
                connect.cancelAndJoin()
            }
        }
    }
}
