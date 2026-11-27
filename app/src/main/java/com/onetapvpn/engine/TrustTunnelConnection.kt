package com.onetapvpn.engine

import com.adguard.trusttunnel.VpnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal enum class TrustTunnelConnectionError(val notificationMessage: String) {
    INVALID_LINK("Не удалось разобрать ссылку TrustTunnel."),
    EMPTY_CONFIG("Конфигурация TrustTunnel пуста."),
    MALFORMED_CONFIG("Неверный формат конфигурации TrustTunnel."),
    INVALID_CONFIG("В конфигурации TrustTunnel отсутствуют или неверно заданы обязательные поля."),
    NOT_CONFIRMED("TrustTunnel не подтвердил подключение. SDK не сообщил причину.")
}

internal class TrustTunnelConnectionException(val error: TrustTunnelConnectionError) :
    IllegalStateException(error.notificationMessage)

internal fun trustTunnelErrorMessage(error: Exception): String =
    (error as? TrustTunnelConnectionException)?.error?.notificationMessage
        ?: "Не удалось запустить TrustTunnel."

internal class TrustTunnelConnection(private val timeoutMillis: Long) {
    @Volatile
    var isConnected = false
        private set

    @Volatile
    private var connectionResult: CompletableDeferred<Unit>? = null

    suspend fun connect(
        rawLink: String,
        decode: (String) -> String,
        start: (String) -> Unit,
        stop: () -> Unit
    ) {
        val decoded = try {
            decode(rawLink)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw TrustTunnelConnectionException(TrustTunnelConnectionError.INVALID_LINK)
        }
        val config = when (val result = buildTrustTunnelConfig(decoded)) {
            is TrustTunnelConfigResult.Ready -> result.toml
            TrustTunnelConfigResult.Invalid.EMPTY ->
                throw TrustTunnelConnectionException(TrustTunnelConnectionError.EMPTY_CONFIG)
            TrustTunnelConfigResult.Invalid.MALFORMED_TOML ->
                throw TrustTunnelConnectionException(TrustTunnelConnectionError.MALFORMED_CONFIG)
            TrustTunnelConfigResult.Invalid.INVALID_STRUCTURE ->
                throw TrustTunnelConnectionException(TrustTunnelConnectionError.INVALID_CONFIG)
        }

        val result = CompletableDeferred<Unit>()
        connectionResult = result
        try {
            start(config)
            if (withTimeoutOrNull(timeoutMillis) { result.await() } == null) {
                try {
                    stop()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A failed stop does not establish the reason the SDK did not connect.
                }
                throw TrustTunnelConnectionException(TrustTunnelConnectionError.NOT_CONFIRMED)
            }
        } finally {
            connectionResult = null
        }
    }

    fun cancelPending() {
        connectionResult?.cancel()
    }

    fun onStateChanged(state: Int) {
        isConnected = state == VpnState.CONNECTED.code
        if (isConnected) connectionResult?.complete(Unit)
    }
}
