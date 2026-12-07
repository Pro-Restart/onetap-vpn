package com.onetapvpn.engine

import com.onetapvpn.model.ServerProfile
import com.onetapvpn.model.Engine
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class SessionPhase { IDLE, CONNECTING, WAITING_FOR_NETWORK, CONNECTED, RECONNECTING, DISCONNECTING, ERROR }

internal data class SessionState(
    val phase: SessionPhase = SessionPhase.IDLE,
    val attemptId: Long? = null,
    val label: String? = null,
    val failure: SessionProblem? = null,
    val engine: Engine? = null,
    val catalogId: java.util.UUID? = null
) {
    val error get() = failure?.message
    val canDisconnect get() = attemptId != null && phase in setOf(
        SessionPhase.CONNECTING, SessionPhase.WAITING_FOR_NETWORK, SessionPhase.CONNECTED, SessionPhase.RECONNECTING
    )
}

internal enum class SessionError { INVALID_PROFILE, START, PERMISSION, NETWORK, RECOVERY_TIMEOUT, STOP_UNCONFIRMED, ENGINE }
internal data class SessionProblem(val kind: SessionError, val message: String)

internal fun SessionState.displayText(): String {
    val status = when (phase) {
        SessionPhase.IDLE -> "Отключено"
        SessionPhase.CONNECTING -> "Подключение…"
        SessionPhase.WAITING_FOR_NETWORK -> "Ожидание сети…"
        SessionPhase.CONNECTED -> "Подключено"
        SessionPhase.RECONNECTING -> "Восстановление соединения…"
        SessionPhase.DISCONNECTING -> "Отключение…"
        SessionPhase.ERROR -> "Ошибка VPN"
    }
    return error?.let { "$status. $it" } ?: status
}

internal enum class StopResult {
    RELEASED,
    // The existing TrustTunnel 1.3.0 integration can only report returning from stop().
    LEGACY_STOP_REQUESTED,
    FAILED,
    TIMED_OUT
}

internal enum class EngineEvent { CONNECTING, WAITING_FOR_NETWORK, CONNECTED, RECONNECTING, DOWN }

internal interface PreparedVpnSession {
    val reportsConnectionState: Boolean get() = false
    suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit)
    suspend fun disconnect(id: Long): StopResult
}

internal open class SessionFailure(val userMessage: String, val kind: SessionError = SessionError.ENGINE) : IllegalStateException(userMessage) {
    val problem get() = SessionProblem(kind, userMessage)
}

internal class SessionController(
    private val scope: CoroutineScope,
    private val prepare: suspend (ServerProfile) -> PreparedVpnSession,
    private val stopTimeoutMillis: Long = 5_000
) {
    class Owner internal constructor() {
        internal val stateUpdates = MutableStateFlow(SessionState())
        val state = stateUpdates.asStateFlow()
        internal val stopResult = CompletableDeferred<StopResult>()
    }

    private class Request(val owner: Owner, val profile: ServerProfile) {
        val label get() = profile.label
        val engine get() = profile.engine
        val catalogId get() = profile.catalogId
        var job: Job? = null
    }

    private class Candidate(val request: Request, val engine: PreparedVpnSession)

    private class Attempt(val id: Long, val candidate: Candidate) {
        val owner get() = candidate.request.owner
        var connectJob: Job? = null
        var stopTimer: Job? = null
        var stopping = false
        var stopResult: StopResult? = null
        var connectionError: SessionProblem? = null
    }

    private val commands = Channel<() -> Unit>(Channel.UNLIMITED)
    private val latestOwner = AtomicReference<Owner?>()
    private val attemptIds = AtomicLong()
    private val updates = MutableStateFlow(SessionState())
    val state = updates.asStateFlow()
    private var owner: Owner? = null
    private var pending: Request? = null
    private var next: Candidate? = null
    private var active: Attempt? = null

    init {
        require(stopTimeoutMillis > 0)
        scope.launch {
            for (command in commands) command()
        }
    }

    fun attach(): Owner {
        val attached = Owner()
        latestOwner.set(attached)
        enqueue {
            owner?.let(::finishOwner)
            owner = attached
            updates.value = attached.state.value
        }
        return attached
    }

    fun isLatest(owner: Owner): Boolean = latestOwner.get() === owner

    fun connect(owner: Owner, profile: ServerProfile, expectedAttempt: Long? = null) = enqueue {
        connectInQueue(owner, profile, expectedAttempt)
    }

    fun restartForAppBypass(owner: Owner, apps: Boolean = true, sites: Boolean = false, prefixes: Boolean = false) = enqueue {
        val attempt = active ?: return@enqueue
        val needsRestart = when (attempt.candidate.request.engine) {
            Engine.MIHOMO -> apps || sites
            Engine.FREETURN -> apps
            Engine.TRUSTTUNNEL -> prefixes
            else -> false
        }
        if (!needsRestart || pending != null || next != null) return@enqueue
        connectInQueue(owner, attempt.candidate.request.profile, attempt.id)
    }

    private fun connectInQueue(owner: Owner, profile: ServerProfile, expectedAttempt: Long?) {
        if (this.owner !== owner) return
        val attempt = active
        if (expectedAttempt != null && (attempt?.id != expectedAttempt || attempt.stopping)) return
        if (attempt?.stopResult != null) {
            publish(owner, SessionState(SessionPhase.ERROR, failure = STOP_UNCONFIRMED))
            return
        }
        pending?.job?.cancel()
        val request = Request(owner, profile)
        pending = request
        request.job = scope.launch {
            try {
                val engine = prepare(profile)
                enqueue { prepared(request, engine) }
            } catch (e: CancellationException) {
                enqueue { preparationFailed(request, null) }
            } catch (e: Exception) {
                enqueue { preparationFailed(request, (e as? SessionFailure)?.problem ?: INVALID_PROFILE) }
            }
        }
    }

    fun disconnect(owner: Owner): CompletableDeferred<StopResult> = end(owner)

    suspend fun disconnectAttempt(owner: Owner, id: Long): StopResult? {
        val accepted = CompletableDeferred<Boolean>()
        enqueue {
            val attempt = active
            val matches = this.owner === owner && attempt != null && attempt.owner === owner && attempt.id == id &&
                !attempt.stopping
            if (matches) finishOwner(owner)
            accepted.complete(matches)
        }
        return if (accepted.await()) owner.stopResult.await() else null
    }

    fun revoke(owner: Owner): CompletableDeferred<StopResult> = end(owner)

    fun reportCommandFailure(owner: Owner, problem: SessionProblem) = enqueue {
        if (this.owner === owner) {
            val current = owner.state.value
            publish(owner, if (active?.owner === owner) current.copy(failure = problem)
                else SessionState(SessionPhase.ERROR, failure = problem))
        }
    }

    fun detach(owner: Owner) {
        latestOwner.compareAndSet(owner, null)
        end(owner)
    }

    private fun end(owner: Owner): CompletableDeferred<StopResult> {
        enqueue { finishOwner(owner) }
        return owner.stopResult
    }

    private fun finishOwner(closing: Owner) {
        if (owner === closing) {
            owner = null
            pending?.job?.cancel()
            pending = null
            next = null
        }
        val attempt = active
        if (attempt?.owner === closing) {
            attempt.stopResult?.let(closing.stopResult::complete) ?: beginStop(attempt)
        } else {
            closing.stopResult.complete(StopResult.RELEASED)
        }
    }

    private fun prepared(request: Request, engine: PreparedVpnSession) {
        if (pending !== request || owner !== request.owner) return
        pending = null
        val candidate = Candidate(request, engine)
        val attempt = active
        when {
            attempt == null -> start(candidate)
            attempt.stopResult != null -> publish(request.owner,
                SessionState(SessionPhase.ERROR, failure = STOP_UNCONFIRMED))
            else -> {
                next = candidate
                beginStop(attempt)
            }
        }
    }

    private fun preparationFailed(request: Request, error: SessionProblem?) {
        if (pending !== request) return
        pending = null
        if (error == null) return
        val previous = request.owner.stateUpdates.value
        publish(request.owner, if (active?.owner === request.owner) previous.copy(failure = error)
        else SessionState(SessionPhase.ERROR, failure = error))
    }

    private fun start(candidate: Candidate) {
        if (owner !== candidate.request.owner) return
        val attempt = Attempt(attemptIds.incrementAndGet(), candidate)
        active = attempt
        show(attempt, SessionPhase.CONNECTING)
        attempt.connectJob = scope.launch {
            try {
                candidate.engine.connect(attempt.id, ::report)
                if (!candidate.engine.reportsConnectionState) enqueue { connected(attempt) }
            } catch (_: CancellationException) {
                enqueue { if (active === attempt) beginStop(attempt) }
            } catch (e: Exception) {
                val message = (e as? SessionFailure)?.problem ?: CONNECT_FAILED
                enqueue {
                    if (active === attempt && !attempt.stopping) {
                        attempt.connectionError = message
                        beginStop(attempt)
                    }
                }
            }
        }
    }

    private fun report(id: Long, event: EngineEvent) = enqueue {
        val attempt = active?.takeIf { it.id == id && !it.stopping } ?: return@enqueue
        when (event) {
            EngineEvent.CONNECTED -> connected(attempt)
            EngineEvent.CONNECTING -> show(attempt, SessionPhase.CONNECTING)
            EngineEvent.WAITING_FOR_NETWORK -> show(attempt, SessionPhase.WAITING_FOR_NETWORK)
            EngineEvent.RECONNECTING -> show(attempt, SessionPhase.RECONNECTING)
            EngineEvent.DOWN -> {
                if (!attempt.stopping) attempt.connectionError = CONNECT_FAILED
                beginStop(attempt)
            }
        }
    }

    private fun connected(attempt: Attempt) {
        if (active === attempt && !attempt.stopping) show(attempt, SessionPhase.CONNECTED)
    }

    private fun beginStop(attempt: Attempt) {
        if (attempt.stopping) return
        attempt.stopping = true
        show(attempt, SessionPhase.DISCONNECTING, attempt.connectionError)
        attempt.stopTimer = scope.launch {
            delay(stopTimeoutMillis)
            enqueue { stopFinished(attempt, StopResult.TIMED_OUT) }
        }
        attempt.connectJob?.cancel()
        scope.launch {
            val result = withContext(NonCancellable) {
                try {
                    attempt.candidate.engine.disconnect(attempt.id)
                } catch (_: Exception) {
                    StopResult.FAILED
                }
            }
            enqueue { stopFinished(attempt, result) }
        }
    }

    private fun stopFinished(attempt: Attempt, result: StopResult) {
        if (active !== attempt) return
        attempt.stopTimer?.cancel()
        val wasReported = attempt.stopResult != null
        if (!wasReported) attempt.stopResult = result

        if (owner !== attempt.owner) attempt.owner.stopResult.complete(checkNotNull(attempt.stopResult))
        when (result) {
            StopResult.RELEASED, StopResult.LEGACY_STOP_REQUESTED -> {
                active = null
                val candidate = next
                next = null
                if (candidate != null) {
                    start(candidate)
                } else if (!wasReported) {
                    val error = attempt.connectionError
                    show(attempt, if (error == null) SessionPhase.IDLE else SessionPhase.ERROR, error)
                }
            }
            StopResult.FAILED, StopResult.TIMED_OUT -> if (!wasReported) {
                val candidateOwner = next?.request?.owner ?: pending?.owner
                next = null
                pending?.job?.cancel()
                pending = null
                val message = attempt.connectionError?.let { STOP_UNCONFIRMED.copy(message = "${it.message} ${STOP_UNCONFIRMED.message}") } ?: STOP_UNCONFIRMED
                show(attempt, SessionPhase.ERROR, message)
                if (candidateOwner != null && candidateOwner !== attempt.owner && owner === candidateOwner) {
                    publish(candidateOwner, SessionState(SessionPhase.ERROR, failure = STOP_UNCONFIRMED))
                }
            }
        }
    }

    private fun show(attempt: Attempt, phase: SessionPhase, error: SessionProblem? = null) {
        publish(attempt.owner, SessionState(
            phase, attempt.id, attempt.candidate.request.label, error, attempt.candidate.request.engine, attempt.candidate.request.catalogId
        ))
    }

    private fun publish(owner: Owner, value: SessionState) {
        owner.stateUpdates.value = value
        val latest = latestOwner.get()
        if (latest === owner || latest == null) updates.value = value
    }

    private fun enqueue(command: () -> Unit) {
        commands.trySend(command)
    }

    private companion object {
        val INVALID_PROFILE = SessionProblem(SessionError.INVALID_PROFILE, "Не удалось проверить VPN-профиль.")
        val CONNECT_FAILED = SessionProblem(SessionError.START, "Не удалось подключить VPN.")
        val STOP_UNCONFIRMED = SessionProblem(SessionError.STOP_UNCONFIRMED, "Остановка VPN не подтверждена.")
    }
}
