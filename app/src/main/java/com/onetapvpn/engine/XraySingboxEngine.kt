package com.onetapvpn.engine

import com.onetapvpn.parser.SingboxLink
import com.onetapvpn.parser.SingboxLinkParser
import com.onetapvpn.parser.SingboxWarning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal interface SingboxRuntime {
    suspend fun prepare(config: String): PreparedVpnSession
}

internal class XraySingboxEngine(
    private val runtime: SingboxRuntime? = null,
    private val tunnelDns: () -> String? = { null }
) {
    suspend fun prepare(rawLink: String): PreparedVpnSession {
        val profile = when (val parsed = SingboxLinkParser.parse(rawLink)) {
            is SingboxLink.Valid -> parsed
            is SingboxLink.Invalid -> throw SessionFailure(parsed.reason.message, SessionError.INVALID_PROFILE)
        }
        if (profile.certificatePin != null) {
            throw SessionFailure(SingboxWarning.CERTIFICATE_PIN.message, SessionError.INVALID_PROFILE)
        }
        val backend = runtime ?: throw SessionFailure(
            "В этой сборке отсутствует совместимая нативная библиотека sing-box (libbox.aar).",
            SessionError.ENGINE
        )
        val config = when (val result = buildSingboxConfig(profile, tunnelDns())) {
            is SingboxConfig.Ready -> result.json
            SingboxConfig.Error.CERTIFICATE_PIN_UNAVAILABLE ->
                throw SessionFailure(SingboxWarning.CERTIFICATE_PIN.message, SessionError.INVALID_PROFILE)
            SingboxConfig.Error.DNS_UNAVAILABLE ->
                throw SessionFailure("Не настроен DNS для туннеля sing-box.", SessionError.NETWORK)
        }
        val prepared = try {
            backend.prepare(config)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SessionFailure) {
            throw failure
        } catch (_: Exception) {
            throw SessionFailure("Не удалось проверить конфигурацию sing-box.", SessionError.INVALID_PROFILE)
        } catch (_: LinkageError) {
            throw SessionFailure("Не удалось загрузить sing-box для архитектуры устройства.", SessionError.ENGINE)
        }
        return object : PreparedVpnSession {
            override val reportsConnectionState = prepared.reportsConnectionState
            private val stopLock = Mutex()
            private var released = false

            override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) {
                try {
                    prepared.connect(id) { eventId, event -> if (id == eventId) onEvent(id, event) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: SessionFailure) {
                    throw failure
                } catch (_: Exception) {
                    throw SessionFailure("Не удалось запустить sing-box.", SessionError.START)
                } catch (_: LinkageError) {
                    throw SessionFailure("Не удалось запустить нативную библиотеку sing-box.", SessionError.ENGINE)
                }
            }

            override suspend fun disconnect(id: Long): StopResult = stopLock.withLock {
                if (released) return@withLock StopResult.RELEASED
                val result = try {
                    prepared.disconnect(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    StopResult.FAILED
                } catch (_: LinkageError) {
                    StopResult.FAILED
                }
                if (result == StopResult.RELEASED) released = true
                if (result == StopResult.LEGACY_STOP_REQUESTED) StopResult.FAILED else result
            }
        }
    }
}
