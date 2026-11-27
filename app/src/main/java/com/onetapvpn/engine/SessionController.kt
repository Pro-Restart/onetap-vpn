package com.onetapvpn.engine

import com.onetapvpn.model.ServerProfile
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

internal enum class SessionPhase { IDLE, CONNECTING, CONNECTED, STOPPING, ERROR }

internal data class SessionState(
    val phase: SessionPhase = SessionPhase.IDLE,
    val attemptId: Long? = null,
    val label: String? = null,
    val error: String? = null
)

internal enum class StopResult {
    RELEASED,
    // The existing TrustTunnel 1.3.0 integration can only report returning from stop().
    LEGACY_STOP_REQUESTED,
    FAILED,
    TIMED_OUT
}

internal enum class EngineEvent { CONNECTED, DOWN }

internal interface PreparedVpnSession {
    suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit)
    suspend fun disconnect(id: Long): StopResult
}

internal open class SessionFailure(val userMessage: String) : IllegalStateException(userMessage)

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

    private class Request(val owner: Owner, val label: String) {
        var job: Job? = null
    }

    private class Candidate(val request: Request, val engine: PreparedVpnSession)

    private class Attempt(val id: Long, val candidate: Candidate) {
        val owner get() = candidate.request.owner
        var connectJob: Job? = null
        var stopTimer: Job? = null
        var stopping = false
        var stopResult: StopResult? = null
        var connectionError: String? = null
    }

    private val commands = Channel<() -> Unit>(Channel.UNLIMITED)
    private val latestOwner = AtomicReference<Owner?>()
    private val attemptIds = AtomicLong()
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
        }
        return attached
    }

    fun isLatest(owner: Owner): Boolean = latestOwner.get() === owner

    fun connect(owner: Owner, profile: ServerProfile) = enqueue {
        if (this.owner !== owner) return@enqueue
        val attempt = active
        if (attempt?.stopResult != null) {
            owner.stateUpdates.value = SessionState(SessionPhase.ERROR, error = STOP_UNCONFIRMED)
            return@enqueue
        }
        pending?.job?.cancel()
        val request = Request(owner, profile.label)
        pending = request
        request.job = scope.launch {
            try {
                val engine = prepare(profile)
                enqueue { prepared(request, engine) }
            } catch (e: CancellationException) {
                enqueue { preparationFailed(request, null) }
            } catch (e: Exception) {
                enqueue { preparationFailed(request, (e as? SessionFailure)?.userMessage ?: INVALID_PROFILE) }
            }
        }
    }

    fun disconnect(owner: Owner): CompletableDeferred<StopResult> = end(owner)

    fun revoke(owner: Owner): CompletableDeferred<StopResult> = end(owner)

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
            attempt.stopResult != null -> request.owner.stateUpdates.value =
                SessionState(SessionPhase.ERROR, error = STOP_UNCONFIRMED)
            else -> {
                next = candidate
                beginStop(attempt)
            }
        }
    }

    private fun preparationFailed(request: Request, error: String?) {
        if (pending !== request) return
        pending = null
        if (error == null) return
        val previous = request.owner.stateUpdates.value
        request.owner.stateUpdates.value = if (active?.owner === request.owner) previous.copy(error = error)
        else SessionState(SessionPhase.ERROR, error = error)
    }

    private fun start(candidate: Candidate) {
        if (owner !== candidate.request.owner) return
        val attempt = Attempt(attemptIds.incrementAndGet(), candidate)
        active = attempt
        show(attempt, SessionPhase.CONNECTING)
        attempt.connectJob = scope.launch {
            try {
                candidate.engine.connect(attempt.id, ::report)
                enqueue { connected(attempt) }
            } catch (_: CancellationException) {
                enqueue { if (active === attempt) beginStop(attempt) }
            } catch (e: Exception) {
                val message = (e as? SessionFailure)?.userMessage ?: CONNECT_FAILED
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
        val attempt = active?.takeIf { it.id == id } ?: return@enqueue
        when (event) {
            EngineEvent.CONNECTED -> connected(attempt)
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
        show(attempt, SessionPhase.STOPPING, attempt.connectionError)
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
                val message = attempt.connectionError?.let { "$it $STOP_UNCONFIRMED" } ?: STOP_UNCONFIRMED
                show(attempt, SessionPhase.ERROR, message)
                if (candidateOwner != null && candidateOwner !== attempt.owner && owner === candidateOwner) {
                    candidateOwner.stateUpdates.value = SessionState(SessionPhase.ERROR, error = STOP_UNCONFIRMED)
                }
            }
        }
    }

    private fun show(attempt: Attempt, phase: SessionPhase, error: String? = null) {
        attempt.owner.stateUpdates.value = SessionState(
            phase, attempt.id, attempt.candidate.request.label, error
        )
    }

    private fun enqueue(command: () -> Unit) {
        commands.trySend(command)
    }

    private companion object {
        const val INVALID_PROFILE = "Не удалось проверить VPN-профиль."
        const val CONNECT_FAILED = "Не удалось подключить VPN."
        const val STOP_UNCONFIRMED = "Остановка VPN не подтверждена."
    }
}
