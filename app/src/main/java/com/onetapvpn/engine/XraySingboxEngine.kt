package com.onetapvpn.engine

import com.onetapvpn.parser.SingboxLink
import com.onetapvpn.parser.SingboxLinkParser
import com.onetapvpn.parser.SingboxWarning
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal interface SingboxRuntime {
    suspend fun prepare(config: String): PreparedVpnSession
}

internal class XraySingboxEngine(
    private val runtime: SingboxRuntime? = null,
    private val logReality: (String) -> Unit = {}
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
        val config = when (val result = buildSingboxConfig(profile)) {
            is SingboxConfig.Ready -> result.json
            SingboxConfig.Error.CERTIFICATE_PIN_UNAVAILABLE ->
                throw SessionFailure(SingboxWarning.CERTIFICATE_PIN.message, SessionError.INVALID_PROFILE)
        }
        realityDiagnostic(profile.outbound)?.let(logReality)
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

private val realityPublicKeyFormat = Regex("[A-Za-z0-9_-]{43}")
private val realityShortIdFormat = Regex("(?:[0-9a-f]{2}){0,8}")

private fun realityDiagnostic(outbound: JsonObject): String? {
    val tls = outbound["tls"] as? JsonObject ?: return null
    val reality = tls["reality"] as? JsonObject ?: return null
    val key = (reality["public_key"] as? JsonPrimitive)?.content.orEmpty()
    val sid = (reality["short_id"] as? JsonPrimitive)?.content.orEmpty()
    val hasSni = (tls["server_name"] as? JsonPrimitive)?.content?.isNotBlank() == true
    val hasUtls = ((tls["utls"] as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
    return "Reality pbkLen=${key.length} sidLen=${sid.length} hasSni=$hasSni hasUtls=$hasUtls " +
        "pbkBase64Url=${realityPublicKeyFormat.matches(key)} sidHex=${realityShortIdFormat.matches(sid)}"
}
