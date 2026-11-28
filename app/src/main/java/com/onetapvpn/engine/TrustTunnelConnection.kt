package com.onetapvpn.engine

import com.adguard.trusttunnel.VpnState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class TrustTunnelConnectionError(val notificationMessage: String) {
    INVALID_LINK("Не удалось разобрать ссылку TrustTunnel."),
    EMPTY_CONFIG("Конфигурация TrustTunnel пуста."),
    MALFORMED_CONFIG("Неверный формат конфигурации TrustTunnel."),
    INVALID_CONFIG("В конфигурации TrustTunnel отсутствуют или неверно заданы обязательные поля."),
    PERMISSION_REQUIRED("Требуется разрешение Android для TrustTunnel."),
    NOT_CONFIRMED("TrustTunnel не подтвердил подключение. SDK не сообщил причину."),
    LOST("TrustTunnel завершил соединение."),
    RECOVERY_TIMEOUT("TrustTunnel не восстановил соединение в срок.")
}

internal class TrustTunnelConnectionException(val error: TrustTunnelConnectionError) :
    SessionFailure(error.notificationMessage, when (error) {
        TrustTunnelConnectionError.PERMISSION_REQUIRED -> SessionError.PERMISSION
        TrustTunnelConnectionError.NOT_CONFIRMED -> SessionError.START
        TrustTunnelConnectionError.LOST -> SessionError.NETWORK
        TrustTunnelConnectionError.RECOVERY_TIMEOUT -> SessionError.RECOVERY_TIMEOUT
        else -> SessionError.INVALID_PROFILE
    })

internal enum class TrustTunnelStop { WAIT_FOR_RELEASE, LEGACY_REQUESTED }

internal sealed interface TrustTunnelEvent {
    enum class State { CONNECTED, DOWN, RELEASED }

    data class LegacyState(val code: Int) : TrustTunnelEvent
    data class Scoped(val id: Long, val state: State) : TrustTunnelEvent
}

internal interface TrustTunnelSdk {
    val usesLegacyEvents: Boolean get() = false
    fun isPrepared(): Boolean
    fun decode(rawLink: String): String
    fun observe(id: Long, notify: (TrustTunnelEvent) -> Unit): AutoCloseable
    fun start(id: Long, config: String)
    fun stop(id: Long): TrustTunnelStop
}

internal class TrustTunnelSessions(
    private val sdk: TrustTunnelSdk,
    private val worker: CoroutineDispatcher,
    private val connectTimeoutMillis: Long = 30_000,
    private val recoveryTimeoutMillis: Long = 120_000,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private val calls = Mutex()

    suspend fun prepare(rawLink: String): PreparedVpnSession = withContext(worker) {
        checkPermission()
        Attempt(prepareConfig(rawLink))
    }

    private fun prepareConfig(rawLink: String): String {
        val decoded = try {
            sdk.decode(rawLink)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw TrustTunnelConnectionException(TrustTunnelConnectionError.INVALID_LINK)
        }
        return when (val result = buildTrustTunnelConfig(decoded)) {
            is TrustTunnelConfigResult.Ready -> result.toml
            TrustTunnelConfigResult.Invalid.EMPTY ->
                throw TrustTunnelConnectionException(TrustTunnelConnectionError.EMPTY_CONFIG)
            TrustTunnelConfigResult.Invalid.MALFORMED_TOML ->
                throw TrustTunnelConnectionException(TrustTunnelConnectionError.MALFORMED_CONFIG)
            TrustTunnelConfigResult.Invalid.INVALID_STRUCTURE ->
                throw TrustTunnelConnectionException(TrustTunnelConnectionError.INVALID_CONFIG)
        }
    }

    private fun checkPermission() {
        if (!sdk.isPrepared()) throw TrustTunnelConnectionException(TrustTunnelConnectionError.PERMISSION_REQUIRED)
    }

    private inner class Attempt(private val config: String) : PreparedVpnSession {
        override val reportsConnectionState = true
        private val started = CompletableDeferred<Unit>()
        private val released = CompletableDeferred<Unit>()
        private val observer = AtomicReference<AutoCloseable?>()
        private val legacyStopping = AtomicBoolean(false)
        private val legacyStates = Channel<Int>(Channel.UNLIMITED)
        private val startRequested = AtomicBoolean(false)

        override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) {
            withContext(worker) {
                calls.withLock {
                    ensureActive()
                    checkPermission()
                    observe(id, onEvent)
                    ensureActive()
                    startRequested.set(true)
                    sdk.start(id, config)
                }
            }
            if (sdk.usesLegacyEvents) {
                monitorLegacy(id, onEvent)
            } else if (withTimeoutOrNull(connectTimeoutMillis) { started.await() } == null) {
                throw TrustTunnelConnectionException(TrustTunnelConnectionError.NOT_CONFIRMED)
            } else {
                onEvent(id, EngineEvent.CONNECTED)
            }
        }

        private suspend fun monitorLegacy(id: Long, onEvent: (Long, EngineEvent) -> Unit) {
            var phase = EngineEvent.CONNECTING
            var witnessedProgress = false
            var wasConnected = false
            var recoveryDeadline: Long? = null
            while (true) {
                val phaseTimeout = when (phase) {
                    EngineEvent.CONNECTED -> Long.MAX_VALUE
                    EngineEvent.CONNECTING -> connectTimeoutMillis
                    else -> recoveryTimeoutMillis
                }
                val timeout = minOf(phaseTimeout, recoveryDeadline?.minus(clockMillis()) ?: Long.MAX_VALUE)
                val next = withTimeoutOrNull(timeout) {
                    var transition: EngineEvent
                    do {
                        transition = when (legacyStates.receive()) {
                            VpnState.DISCONNECTED.code -> throw TrustTunnelConnectionException(TrustTunnelConnectionError.LOST)
                            VpnState.CONNECTING.code -> {
                                witnessedProgress = true
                                if (wasConnected) EngineEvent.RECONNECTING else EngineEvent.CONNECTING
                            }
                            VpnState.CONNECTED.code -> if (witnessedProgress) EngineEvent.CONNECTED else phase
                            VpnState.WAITING_RECOVERY.code, VpnState.RECOVERING.code -> {
                                witnessedProgress = true
                                EngineEvent.RECONNECTING
                            }
                            VpnState.WAITING_FOR_NETWORK.code -> {
                                witnessedProgress = true
                                EngineEvent.WAITING_FOR_NETWORK
                            }
                            else -> phase
                        }
                    } while (transition == phase)
                    transition
                } ?: throw TrustTunnelConnectionException(
                    if (phase == EngineEvent.CONNECTING && recoveryDeadline == null) TrustTunnelConnectionError.NOT_CONFIRMED
                    else TrustTunnelConnectionError.RECOVERY_TIMEOUT
                )
                phase = next
                when (phase) {
                    EngineEvent.CONNECTED -> {
                        wasConnected = true
                        recoveryDeadline = null
                    }
                    EngineEvent.RECONNECTING, EngineEvent.WAITING_FOR_NETWORK ->
                        if (recoveryDeadline == null) recoveryDeadline = clockMillis() + recoveryTimeoutMillis
                    else -> Unit
                }
                onEvent(id, phase)
            }
        }

        override suspend fun disconnect(id: Long): StopResult {
            if (sdk.usesLegacyEvents) {
                legacyStopping.set(true)
                legacyStates.cancel()
                closeObserver()
            }
            try {
                val disposition = withContext(worker) {
                    calls.withLock {
                        if (!sdk.usesLegacyEvents) observe(id, null)
                        sdk.stop(id)
                    }
                }
                return when (disposition) {
                    TrustTunnelStop.LEGACY_REQUESTED -> StopResult.LEGACY_STOP_REQUESTED
                    TrustTunnelStop.WAIT_FOR_RELEASE -> {
                        released.await()
                        StopResult.RELEASED
                    }
                }
            } finally {
                closeObserver()
            }
        }

        private fun closeObserver() {
            observer.getAndSet(null)?.close()
        }

        private fun observe(id: Long, onEvent: ((Long, EngineEvent) -> Unit)?) {
            if (observer.get() != null || legacyStopping.get()) return
            val legacy = sdk.usesLegacyEvents
            val report = if (legacy) null else onEvent
            val connect = started
            val stop = released
            observer.set(sdk.observe(id) { event ->
                if (legacy && startRequested.get() && event is TrustTunnelEvent.LegacyState) {
                    legacyStates.trySend(event.code)
                }
                if (event is TrustTunnelEvent.Scoped && event.id == id) {
                    when (event.state) {
                        TrustTunnelEvent.State.CONNECTED -> connect.complete(Unit)
                        TrustTunnelEvent.State.DOWN -> report?.invoke(id, EngineEvent.DOWN)
                        TrustTunnelEvent.State.RELEASED -> {
                            connect.completeExceptionally(
                                TrustTunnelConnectionException(TrustTunnelConnectionError.NOT_CONFIRMED)
                            )
                            stop.complete(Unit)
                            report?.invoke(id, EngineEvent.DOWN)
                        }
                    }
                }
            })
            if (legacyStopping.get()) closeObserver()
        }
    }
}
