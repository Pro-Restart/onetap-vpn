package com.onetapvpn.engine

import com.adguard.trusttunnel.VpnServiceConfig
import com.adguard.trusttunnel.VpnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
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
class TrustTunnelConnectionTest {
    private val link = "tt://?synthetic-fixture"
    private val secret = "synthetic-private-value"

    @Test
    fun preparedConfigReachesSdkAndOnlyMatchingConnectedCompletesStart() = runTest {
        val sdk = FakeTrustTunnelSdk()
        val (controller, owner) = start(sdk)
        val id = sdk.starts.single()
        val toml = checkNotNull(sdk.sentToml)
        assertTrue(toml.startsWith("vpn_mode = \"general\"\n"))
        assertTrue(syntheticTrustTunnelEndpoint in toml)
        assertEquals(1350L, checkNotNull(VpnServiceConfig.parseToml(toml)).listener.tun.mtuSize)
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.CONNECTED.code))
        sdk.emit(TrustTunnelEvent.Scoped(id + 1, TrustTunnelEvent.State.CONNECTED))
        runCurrent()
        assertEquals(SessionPhase.CONNECTING, owner.state.value.phase)
        sdk.emit(TrustTunnelEvent.Scoped(id, TrustTunnelEvent.State.CONNECTED))
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)

        val stop = controller.disconnect(owner)
        runCurrent()
        assertFalse(stop.isCompleted)
        sdk.emit(TrustTunnelEvent.Scoped(id, TrustTunnelEvent.State.RELEASED))
        runCurrent()
        assertEquals(StopResult.RELEASED, stop.await())
    }

    @Test
    fun rejectsLinkAndBadConfigWithoutLeakingDecoderOrParserInput() = runTest {
        val cases = listOf<Pair<TrustTunnelConnectionError, () -> String>>(
            TrustTunnelConnectionError.INVALID_LINK to { throw IllegalArgumentException(secret) },
            TrustTunnelConnectionError.MALFORMED_CONFIG to { "$syntheticTrustTunnelEndpoint\nparameter = [\"$secret\"" },
            TrustTunnelConnectionError.INVALID_CONFIG to { "[endpoint]\nhostname = \"$secret\"" },
            TrustTunnelConnectionError.EMPTY_CONFIG to { "\t\n " }
        )
        for ((expected, decode) in cases) {
            val sdk = FakeTrustTunnelSdk(decoder = decode)
            val sessions = TrustTunnelSessions(sdk, StandardTestDispatcher(testScheduler))
            val error = runCatching { sessions.prepare(link) }.exceptionOrNull() as TrustTunnelConnectionException
            assertEquals(expected, error.error)
            assertEquals(expected.notificationMessage, error.userMessage)
            assertFalse(secret in error.toString())
            assertNull(error.cause)
            assertTrue(sdk.starts.isEmpty())
        }
    }

    @Test
    fun decoderCancellationIsNotConvertedToInvalidLink() = runTest {
        val cancellation = CancellationException("synthetic")
        val sdk = FakeTrustTunnelSdk(decoder = { throw cancellation })
        val failure = runCatching {
            TrustTunnelSessions(sdk, StandardTestDispatcher(testScheduler)).prepare(link)
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(cancellation.message, failure?.message)
        assertTrue(sdk.starts.isEmpty())
    }

    @Test
    fun deniedPermissionPreventsDecodingAndStart() = runTest {
        var decoded = false
        val sdk = FakeTrustTunnelSdk(decoder = { decoded = true; syntheticTrustTunnelEndpoint })
        sdk.permission = false
        val sessions = TrustTunnelSessions(sdk, StandardTestDispatcher(testScheduler))
        val error = runCatching { sessions.prepare(link) }.exceptionOrNull() as TrustTunnelConnectionException
        assertEquals(TrustTunnelConnectionError.PERMISSION_REQUIRED, error.error)
        assertFalse(decoded)
        assertTrue(sdk.starts.isEmpty())
    }

    @Test
    fun revokedPermissionIsCheckedAgainBeforeSdkStartAndCleanupUsesRegisteredId() = runTest {
        val sdk = FakeTrustTunnelSdk()
        val sessions = TrustTunnelSessions(sdk, StandardTestDispatcher(testScheduler))
        val controller = SessionController(backgroundScope, prepare = {
            sessions.prepare(link).also { sdk.permission = false }
        })
        val owner = controller.attach()
        controller.connect(owner, profile())
        runCurrent()
        assertTrue(sdk.starts.isEmpty())
        assertEquals(listOf(owner.state.value.attemptId), sdk.stops)
        sdk.emit(TrustTunnelEvent.Scoped(sdk.stops.single(), TrustTunnelEvent.State.RELEASED))
        runCurrent()
        assertEquals(SessionPhase.ERROR, owner.state.value.phase)
        assertEquals(TrustTunnelConnectionError.PERMISSION_REQUIRED.notificationMessage, owner.state.value.error)
    }

    @Test
    fun repeatedStopsWaitForTerminalReleaseFromCurrentAttempt() = runTest {
        val sdk = FakeTrustTunnelSdk()
        val (controller, owner) = start(sdk)
        val id = sdk.starts.single()
        val stop = controller.disconnect(owner)
        controller.revoke(owner)
        runCurrent()
        assertEquals(listOf(id), sdk.stops)
        sdk.emit(TrustTunnelEvent.Scoped(id + 1, TrustTunnelEvent.State.RELEASED))
        sdk.emit(TrustTunnelEvent.Scoped(id, TrustTunnelEvent.State.DOWN))
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.CONNECTED.code))
        runCurrent()
        assertFalse(stop.isCompleted)
        sdk.emit(TrustTunnelEvent.Scoped(id, TrustTunnelEvent.State.RELEASED))
        runCurrent()
        assertEquals(StopResult.RELEASED, stop.await())
        assertNull(sdk.listener)
    }

    @Test
    fun earlyReleaseBeforeConnectionDoesNotReportSuccess() = runTest {
        val sdk = FakeTrustTunnelSdk()
        val (_, owner) = start(sdk)
        val id = sdk.starts.single()
        sdk.emit(TrustTunnelEvent.Scoped(id, TrustTunnelEvent.State.RELEASED))
        runCurrent()
        assertEquals(SessionPhase.ERROR, owner.state.value.phase)
        assertEquals(listOf(id), sdk.stops)
        assertNull(sdk.listener)
    }

    @Test
    fun connectionTimeoutTriggersOneStopAndShowsSafeFailure() = runTest {
        val sdk = FakeTrustTunnelSdk()
        val (_, owner) = start(sdk)
        advanceTimeBy(50)
        runCurrent()
        val id = sdk.starts.single()
        assertEquals(listOf(id), sdk.stops)
        sdk.emit(TrustTunnelEvent.Scoped(id, TrustTunnelEvent.State.RELEASED))
        runCurrent()
        assertEquals(SessionPhase.ERROR, owner.state.value.phase)
        assertEquals(TrustTunnelConnectionError.NOT_CONFIRMED.notificationMessage, owner.state.value.error)
    }

    @Test
    fun legacyRuntimeUsesItsExistingConnectionSignalAndReportsOnlyStopRequested() = runTest {
        val sdk = FakeTrustTunnelSdk(usesLegacyEvents = true)
        val (controller, owner) = start(sdk)
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.CONNECTED.code))
        sdk.emit(TrustTunnelEvent.LegacyState(999))
        runCurrent()
        assertEquals(SessionPhase.CONNECTING, owner.state.value.phase)
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.CONNECTING.code))
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.CONNECTED.code))
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.WAITING_FOR_NETWORK.code))
        runCurrent()
        assertEquals(SessionPhase.WAITING_FOR_NETWORK, owner.state.value.phase)
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.WAITING_RECOVERY.code))
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.RECOVERING.code))
        runCurrent()
        assertEquals(SessionPhase.RECONNECTING, owner.state.value.phase)
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.CONNECTED.code))
        runCurrent()
        assertEquals(SessionPhase.CONNECTED, owner.state.value.phase)
        val stop = controller.disconnect(owner)
        runCurrent()
        assertEquals(StopResult.LEGACY_STOP_REQUESTED, stop.await())
        assertNull(sdk.listener)
    }

    @Test
    fun legacyObserverIsDetachedWhenTimeoutCleanupThrows() = runTest {
        val sdk = FakeTrustTunnelSdk(usesLegacyEvents = true, failStop = true)
        val (_, owner) = start(sdk)
        val id = sdk.starts.single()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(listOf(id), sdk.stops)
        assertNull(sdk.listener)
        assertEquals(SessionPhase.ERROR, owner.state.value.phase)
        assertTrue(owner.state.value.error.orEmpty().contains(TrustTunnelConnectionError.NOT_CONFIRMED.notificationMessage))
        assertFalse(owner.state.value.error.orEmpty().contains(secret))
    }

    @Test
    fun processNotifierDetachesOldSubscribersAndIgnoresConnectionInfo() {
        val notifier = LegacyTrustTunnelNotifier()
        var old = 0
        var next = 0
        val oldRegistration = notifier.attach { old++ }
        notifier.onStateChanged(VpnState.CONNECTED.code)
        oldRegistration.close()
        notifier.onStateChanged(VpnState.CONNECTED.code)
        val nextRegistration = notifier.attach { next++ }
        oldRegistration.close()
        notifier.onConnectionInfo(secret)
        notifier.onStateChanged(VpnState.CONNECTED.code)
        nextRegistration.close()
        notifier.onStateChanged(VpnState.CONNECTED.code)
        assertEquals(1, old)
        assertEquals(1, next)
    }

    @Test
    fun registrationDropsSnapshotAndUnexpectedDisconnectFails() = runTest {
        val notifier = LegacyTrustTunnelNotifier()
        var delivered = 0
        val registration = notifier.attach(skipSnapshot = true) { delivered++ }
        notifier.onStateChanged(VpnState.CONNECTED.code)
        assertEquals(0, delivered)
        notifier.onStateChanged(VpnState.CONNECTING.code)
        assertEquals(1, delivered)
        registration.close()

        val sdk = FakeTrustTunnelSdk(usesLegacyEvents = true)
        val (_, owner) = start(sdk)
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.DISCONNECTED.code))
        runCurrent()
        assertEquals(SessionPhase.ERROR, owner.state.value.phase)
        assertEquals(SessionError.NETWORK, owner.state.value.failure?.kind)
        assertEquals(1, sdk.stops.size)
    }

    @Test
    fun waitingAndRecoveryShareOneDeadlineAcrossSdkEvents() = runTest {
        val sdk = FakeTrustTunnelSdk(usesLegacyEvents = true)
        val sessions = TrustTunnelSessions(sdk, StandardTestDispatcher(testScheduler), 50, 120) {
            testScheduler.currentTime
        }
        val controller = SessionController(backgroundScope, { sessions.prepare(link) })
        val owner = controller.attach()
        controller.connect(owner, profile())
        runCurrent()
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.WAITING_FOR_NETWORK.code))
        runCurrent()
        advanceTimeBy(100)
        sdk.emit(TrustTunnelEvent.LegacyState(VpnState.RECOVERING.code))
        runCurrent()
        assertEquals(SessionPhase.RECONNECTING, controller.state.value.phase)
        advanceTimeBy(21)
        assertEquals(SessionError.RECOVERY_TIMEOUT, controller.state.value.failure?.kind)
        assertEquals(1, sdk.stops.size)
    }

    private fun TestScope.start(sdk: FakeTrustTunnelSdk): Pair<SessionController, SessionController.Owner> {
        val sessions = TrustTunnelSessions(sdk, StandardTestDispatcher(testScheduler), connectTimeoutMillis = 50)
        val controller = SessionController(backgroundScope, prepare = { sessions.prepare(link) })
        val owner = controller.attach()
        controller.connect(owner, profile())
        runCurrent()
        return controller to owner
    }

    private class FakeTrustTunnelSdk(
        override val usesLegacyEvents: Boolean = false,
        private val failStop: Boolean = false,
        private val decoder: () -> String = { syntheticTrustTunnelEndpoint }
    ) : TrustTunnelSdk {
        var permission = true
        val starts = mutableListOf<Long>()
        val stops = mutableListOf<Long>()
        var sentToml: String? = null
        var listener: ((TrustTunnelEvent) -> Unit)? = null

        override fun isPrepared() = permission

        override fun decode(rawLink: String): String = decoder()

        override fun observe(id: Long, notify: (TrustTunnelEvent) -> Unit): AutoCloseable {
            listener = notify
            return AutoCloseable { if (listener === notify) listener = null }
        }

        override fun start(id: Long, config: String) {
            starts += id
            sentToml = config
        }

        override fun stop(id: Long): TrustTunnelStop {
            stops += id
            if (failStop) {
                check(listener == null)
                throw IllegalStateException("synthetic-private-value")
            }
            return if (usesLegacyEvents) TrustTunnelStop.LEGACY_REQUESTED else TrustTunnelStop.WAIT_FOR_RELEASE
        }

        fun emit(event: TrustTunnelEvent) {
            listener?.invoke(event)
        }
    }
}
