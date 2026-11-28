package com.onetapvpn.engine

import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.FreeTurnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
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
    CAPTCHA("Получен недопустимый запрос ручной проверки FreeTurn."),
    CAPTCHA_TIMEOUT("Время ручной проверки FreeTurn истекло."),
    CAPTCHA_CANCELLED("Ручная проверка FreeTurn отменена.");

    val userMessage = message
}

internal class FreeTurnFailure(val code: FreeTurnError) : SessionFailure(code.userMessage)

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
    data class Status(val transportReady: Boolean, val handshake: Boolean) : FreeTurnSignal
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
    private val releaseTimeoutMillis: Long = 10_000
) : PreparedVpnSession {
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
            awaitConnection(id, startAt, onEvent)
        } finally {
            captcha.close(id)
        }
    }

    private suspend fun awaitConnection(id: Long, startAt: Long, onEvent: (Long, EngineEvent) -> Unit) {
        var remainingStart = connectTimeoutMillis - (clockMillis() - startAt)
        var deadline = clockMillis() + remainingStart
        var captchaDeadline: Long? = null
        var waitingCaptcha = false
        var connected = false
        while (true) {
            val timeout = when {
                waitingCaptcha -> checkNotNull(captchaDeadline) - clockMillis()
                connected -> Long.MAX_VALUE
                else -> deadline - clockMillis()
            }
            val signal = if (timeout > 0) withTimeoutOrNull(timeout) { signals.receive() } else null
            when (signal) {
                null -> throw FreeTurnFailure(if (waitingCaptcha) FreeTurnError.CAPTCHA_TIMEOUT else FreeTurnError.TIMEOUT)
                is FreeTurnSignal.Failed -> throw FreeTurnFailure(signal.code)
                is FreeTurnSignal.Status -> if (!waitingCaptcha) {
                    if (!connected && signal.transportReady && signal.handshake) {
                        connected = true
                        onEvent(id, EngineEvent.CONNECTED)
                    } else if (connected && !signal.transportReady) {
                        throw FreeTurnFailure(FreeTurnError.NETWORK)
                    }
                    Unit
                }
                is FreeTurnSignal.Captcha -> {
                    val now = clockMillis()
                    if (signal.url.isEmpty()) {
                        if (waitingCaptcha) {
                            waitingCaptcha = false
                            captcha.close(id)
                            deadline = now + remainingStart
                        }
                        continue
                    }
                    if (mode != FreeTurnMode.RELAY || !signal.manual || !FreeTurnCaptchaUrl.isLocal(signal.url)) {
                        throw FreeTurnFailure(FreeTurnError.CAPTCHA)
                    }
                    if (captchaDeadline == null) captchaDeadline = now + captchaTimeoutMillis
                    if (captchaDeadline <= now) throw FreeTurnFailure(FreeTurnError.CAPTCHA_TIMEOUT)
                    if (!waitingCaptcha && !connected) remainingStart = (deadline - now).coerceAtLeast(0)
                    waitingCaptcha = true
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
