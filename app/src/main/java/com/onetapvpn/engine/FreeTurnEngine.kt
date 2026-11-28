package com.onetapvpn.engine

import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.FreeTurnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal enum class FreeTurnError(message: String) {
    ABI("FreeTurn доступен только на ARM Android."),
    RELEASE_UNVERIFIED("FreeTurn пока доступен только в тестовой сборке."),
    PERMISSION("VPN-разрешение FreeTurn отсутствует или отозвано."),
    CONFIG("Ядро FreeTurn отклонило конфигурацию."),
    TUN("Не удалось создать VPN-интерфейс FreeTurn."),
    PROTECT("Не удалось защитить сокет FreeTurn."),
    START("Не удалось запустить ядро FreeTurn."),
    TIMEOUT("FreeTurn не подтвердил подключение в срок."),
    NETWORK("Соединение FreeTurn потеряно."),
    RECOVERY_TIMEOUT("FreeTurn не восстановил соединение в срок."),
    CAPTCHA("Получен недопустимый запрос ручной проверки FreeTurn."),
    CAPTCHA_TIMEOUT("Время ручной проверки FreeTurn истекло."),
    CAPTCHA_CANCELLED("Ручная проверка FreeTurn отменена.");

    val userMessage = message
}

internal class FreeTurnFailure(val code: FreeTurnError) : SessionFailure(code.userMessage, when (code) {
    FreeTurnError.PERMISSION -> SessionError.PERMISSION
    FreeTurnError.NETWORK -> SessionError.NETWORK
    FreeTurnError.RECOVERY_TIMEOUT -> SessionError.RECOVERY_TIMEOUT
    FreeTurnError.CONFIG -> SessionError.INVALID_PROFILE
    FreeTurnError.START, FreeTurnError.TIMEOUT -> SessionError.START
    else -> SessionError.ENGINE
})

internal fun requireFreeTurnProfile(link: String): FreeTurnProfile = when (val result = FreeTurnLinkParser.parse(link)) {
    is FreeTurnImport.Valid -> result.profile
    is FreeTurnImport.RelayDraft -> throw SessionFailure("Заполните данные профиля FreeTurn Relay перед подключением.")
    is FreeTurnImport.Invalid -> throw SessionFailure(result.error.message)
}

internal fun freeTurnUnavailable(abi: String?, debug: Boolean): FreeTurnError? = when {
    abi != "arm64-v8a" && abi != "armeabi-v7a" -> FreeTurnError.ABI
    !debug -> FreeTurnError.RELEASE_UNVERIFIED
    else -> null
}

internal sealed interface FreeTurnSignal {
    data class Status(
        val transportReady: Boolean,
        val handshake: Boolean,
        val phase: String = if (transportReady) "connected" else "connecting",
        val handshakeAgeSec: Long = -1,
        val observedAtMillis: Long = 0
    ) : FreeTurnSignal
    data class Network(val route: Any?) : FreeTurnSignal
    data class Failed(val code: FreeTurnError) : FreeTurnSignal
    class Captcha(val url: String, val manual: Boolean) : FreeTurnSignal
}

internal interface FreeTurnRun {
    suspend fun start()
    fun requestStop()
    suspend fun awaitRelease(): Boolean
}

internal inline fun <T : AutoCloseable> handoffFreeTurnTun(open: () -> T?, send: (T) -> Unit) {
    val descriptor = open() ?: throw FreeTurnFailure(FreeTurnError.TUN)
    descriptor.use(send)
}

internal class FreeTurnEngine(
    private val mode: FreeTurnMode,
    private val open: ((FreeTurnSignal) -> Unit) -> FreeTurnRun,
    private val captcha: FreeTurnCaptcha,
    private val clockMillis: () -> Long,
    private val connectTimeoutMillis: Long = 30_000,
    private val captchaTimeoutMillis: Long = 180_000,
    private val releaseTimeoutMillis: Long = 10_000,
    private val networkAvailable: Flow<Any?> = flowOf(Unit),
    private val recoveryTimeoutMillis: Long = 120_000
) : PreparedVpnSession {
    override val reportsConnectionState = true
    private val lock = Mutex()
    private val signals = Channel<FreeTurnSignal>(Channel.UNLIMITED)
    private var run: FreeTurnRun? = null
    private var stopping = false

    override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) {
        val active = lock.withLock {
            if (stopping) throw CancellationException()
            check(run == null)
            open { signals.trySend(it) }.also { run = it }
        }
        try {
            val startAt = clockMillis()
            withTimeoutOrNull(connectTimeoutMillis) { active.start() }
                ?: throw FreeTurnFailure(FreeTurnError.TIMEOUT)
            coroutineScope {
                val networkObserver = launch {
                    networkAvailable.collect { signals.trySend(FreeTurnSignal.Network(it)) }
                }
                try {
                    awaitConnection(id, startAt, onEvent)
                } finally {
                    networkObserver.cancel()
                }
            }
        } finally {
            captcha.close(id)
        }
    }

    private suspend fun awaitConnection(id: Long, startAt: Long, onEvent: (Long, EngineEvent) -> Unit) {
        var phase = EngineEvent.CONNECTING
        var network: Any? = Unit
        var networkKnown = false
        var everConnected = false
        var recoveryStarted: Long? = null
        var handshakeAfter: Long? = null
        var previousHandshakeUpperBound: Long? = null
        var remainingStart = (connectTimeoutMillis - (clockMillis() - startAt)).coerceAtLeast(0)
        var startDeadline = startAt + connectTimeoutMillis
        var captchaDeadline: Long? = null
        var waitingCaptcha = false

        fun show(next: EngineEvent) {
            if (next == phase) return
            phase = next
            onEvent(id, next)
        }

        fun waitForRecovery(now: Long) {
            if (recoveryStarted == null) recoveryStarted = now
            if (everConnected && handshakeAfter == null) handshakeAfter = now
            show(if (network == null) EngineEvent.WAITING_FOR_NETWORK else
                if (everConnected) EngineEvent.RECONNECTING else EngineEvent.CONNECTING)
        }

        while (true) {
            val now = clockMillis()
            val recoveryDeadline = recoveryStarted?.plus(recoveryTimeoutMillis) ?: Long.MAX_VALUE
            val connectionDeadline = if (!everConnected && network != null && !waitingCaptcha) startDeadline else Long.MAX_VALUE
            val manualDeadline = if (waitingCaptcha) checkNotNull(captchaDeadline) else Long.MAX_VALUE
            val deadline = minOf(recoveryDeadline, connectionDeadline, manualDeadline)
            val signal = if (deadline > now) withTimeoutOrNull(deadline - now) { signals.receive() } else null
            when (signal) {
                null -> throw FreeTurnFailure(when (deadline) {
                    manualDeadline -> FreeTurnError.CAPTCHA_TIMEOUT
                    recoveryDeadline -> FreeTurnError.RECOVERY_TIMEOUT
                    else -> FreeTurnError.TIMEOUT
                })
                is FreeTurnSignal.Failed -> throw FreeTurnFailure(signal.code)
                is FreeTurnSignal.Network -> {
                    val wasAvailable = network != null
                    val changed = networkKnown && network != signal.route
                    networkKnown = true
                    network = signal.route
                    if (network == null || (changed && everConnected)) {
                        if (!everConnected && wasAvailable && !waitingCaptcha) {
                            remainingStart = (startDeadline - now).coerceAtLeast(0)
                        }
                        if (everConnected && changed) handshakeAfter = now
                        waitForRecovery(now)
                    } else if (!wasAvailable) {
                        if (!waitingCaptcha) startDeadline = now + remainingStart
                        show(EngineEvent.CONNECTING)
                    }
                }
                is FreeTurnSignal.Status -> if (networkKnown && network != null && !waitingCaptcha && signal.phase != "captcha") {
                    val requiredAfter = handshakeAfter
                    // The SDK reports a whole-second age, so compare time bounds rather than
                    // treating two reports of the same handshake as independent samples.
                    val upperBound = signal.handshakeAgeSec.takeIf { it >= 0 }
                        ?.let { signal.observedAtMillis - it * 1000 }
                    val fresh = requiredAfter == null || (upperBound != null &&
                        (upperBound - 1000 >= requiredAfter ||
                            previousHandshakeUpperBound?.let { upperBound - 1000 > it } == true))
                    if (signal.phase == "connected" && signal.transportReady && signal.handshake && fresh) {
                        everConnected = true
                        recoveryStarted = null
                        handshakeAfter = null
                        previousHandshakeUpperBound = upperBound
                        show(EngineEvent.CONNECTED)
                    } else if (everConnected) {
                        waitForRecovery(now)
                    }
                    Unit
                }
                is FreeTurnSignal.Captcha -> {
                    if (signal.url.isEmpty()) {
                        if (waitingCaptcha) {
                            waitingCaptcha = false
                            captcha.close(id)
                            if (network != null) startDeadline = now + remainingStart
                        }
                        continue
                    }
                    if (mode != FreeTurnMode.RELAY || !signal.manual || !FreeTurnCaptchaUrl.isLocal(signal.url)) {
                        throw FreeTurnFailure(FreeTurnError.CAPTCHA)
                    }
                    if (captchaDeadline == null) captchaDeadline = now + captchaTimeoutMillis
                    if (captchaDeadline <= now) throw FreeTurnFailure(FreeTurnError.CAPTCHA_TIMEOUT)
                    if (!waitingCaptcha && !everConnected && network != null) {
                        remainingStart = (startDeadline - now).coerceAtLeast(0)
                    }
                    waitingCaptcha = true
                    if (network != null && everConnected) waitForRecovery(now)
                    captcha.show(id, signal.url, captchaDeadline) {
                        signals.trySend(FreeTurnSignal.Failed(FreeTurnError.CAPTCHA_CANCELLED))
                    }
                }
            }
        }
    }

    override suspend fun disconnect(id: Long): StopResult {
        val active = lock.withLock {
            if (!stopping) {
                stopping = true
                captcha.close(id)
                signals.cancel()
                run?.requestStop()
            }
            run
        } ?: return StopResult.RELEASED
        return when (withTimeoutOrNull(releaseTimeoutMillis) { active.awaitRelease() }) {
            true -> StopResult.RELEASED
            false -> StopResult.FAILED
            null -> StopResult.TIMED_OUT
        }
    }
}
