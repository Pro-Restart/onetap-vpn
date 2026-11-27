package com.onetapvpn.engine

import com.adguard.trusttunnel.VpnServiceConfig
import com.adguard.trusttunnel.VpnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TrustTunnelConnectionTest {
    private val link = "tt://?synthetic-fixture"
    private val secret = "synthetic-private-value"

    @Test
    fun startsSdkWithCompletedTomlAndWaitsForConnected() = runBlocking {
        val connection = TrustTunnelConnection(timeoutMillis = 1_000)
        var starts = 0

        connection.connect(
            rawLink = link,
            decode = {
                assertEquals(link, it)
                syntheticTrustTunnelEndpoint
            },
            start = { toml ->
                starts++
                assertTrue(toml.startsWith("vpn_mode = \"general\"\n"))
                assertTrue(syntheticTrustTunnelEndpoint in toml)
                assertEquals(1350L, checkNotNull(VpnServiceConfig.parseToml(toml)).listener.tun.mtuSize)
                connection.onStateChanged(VpnState.CONNECTING.code)
                assertFalse(connection.isConnected)
                connection.onStateChanged(VpnState.CONNECTED.code)
            },
            stop = { error("Unexpected stop") }
        )

        assertEquals(1, starts)
        assertTrue(connection.isConnected)
    }

    @Test
    fun hidesDecoderExceptionAndNeverStartsSdk() {
        val error = failedConnection { throw IllegalArgumentException(secret) }
        assertEquals(TrustTunnelConnectionError.INVALID_LINK, error.error)
        assertEquals("Не удалось разобрать ссылку TrustTunnel.", trustTunnelErrorMessage(error))
        assertFalse(secret in error.toString())
        assertNull(error.cause)
    }

    @Test
    fun hidesParserInputAndNeverStartsOnInvalidConfiguration() {
        val malformed = failedConnection { "$syntheticTrustTunnelEndpoint\nparameter = [\"$secret\"" }
        assertEquals(TrustTunnelConnectionError.MALFORMED_CONFIG, malformed.error)
        assertEquals("Неверный формат конфигурации TrustTunnel.", trustTunnelErrorMessage(malformed))
        assertFalse(secret in malformed.toString())
        assertNull(malformed.cause)

        val incomplete = failedConnection { "[endpoint]\nhostname = \"$secret\"" }
        assertEquals(TrustTunnelConnectionError.INVALID_CONFIG, incomplete.error)
        assertFalse(secret in trustTunnelErrorMessage(incomplete))
        val empty = failedConnection { "\t\n " }
        assertEquals(TrustTunnelConnectionError.EMPTY_CONFIG, empty.error)
    }

    @Test
    fun stopsOnTimeoutAndDoesNotInventAReasonForSdkStates() {
        val connection = TrustTunnelConnection(timeoutMillis = 25)
        var stops = 0

        val failure = assertThrows(TrustTunnelConnectionException::class.java) {
            runBlocking {
                connection.connect(
                    rawLink = link,
                    decode = { syntheticTrustTunnelEndpoint },
                    start = {
                        connection.onStateChanged(VpnState.DISCONNECTED.code)
                        connection.onStateChanged(VpnState.WAITING_FOR_NETWORK.code)
                    },
                    stop = { stops++ }
                )
            }
        }

        assertEquals(1, stops)
        assertFalse(connection.isConnected)
        assertEquals(TrustTunnelConnectionError.NOT_CONFIRMED, failure.error)
        assertEquals("TrustTunnel не подтвердил подключение. SDK не сообщил причину.", trustTunnelErrorMessage(failure))
    }

    @Test
    fun hidesUnexpectedExceptionTextAtNotificationBoundary() {
        assertEquals("Не удалось запустить TrustTunnel.", trustTunnelErrorMessage(IllegalStateException(secret)))
    }

    @Test
    fun preservesSafeTimeoutErrorIfSdkStopThrows() {
        val failure = assertThrows(TrustTunnelConnectionException::class.java) {
            runBlocking {
                TrustTunnelConnection(timeoutMillis = 25).connect(
                    rawLink = link,
                    decode = { syntheticTrustTunnelEndpoint },
                    start = {},
                    stop = { throw IllegalStateException(secret) }
                )
            }
        }
        assertEquals(TrustTunnelConnectionError.NOT_CONFIRMED, failure.error)
        assertFalse(secret in failure.toString())
        assertNull(failure.cause)
    }

    @Test
    fun propagatesDecoderCancellation() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                TrustTunnelConnection(timeoutMillis = 1_000).connect(
                    rawLink = link,
                    decode = { throw CancellationException() },
                    start = { error("Unexpected start") },
                    stop = { error("Unexpected stop") }
                )
            }
        }
    }

    private fun failedConnection(decode: (String) -> String): TrustTunnelConnectionException =
        assertThrows(TrustTunnelConnectionException::class.java) {
            runBlocking {
                TrustTunnelConnection(timeoutMillis = 1_000).connect(
                    rawLink = link,
                    decode = decode,
                    start = { error("Unexpected start") },
                    stop = { error("Unexpected stop") }
                )
            }
        }
}
