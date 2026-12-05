package com.onetapvpn.ui

import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnLatencyTest {
    private class Response(val status: () -> Int) : HttpURLConnection(URL("https://example.com/")) {
        val closed = CountDownLatch(1)
        override fun connect() = Unit
        override fun getResponseCode() = status()
        override fun disconnect() = closed.countDown()
        override fun usingProxy() = false
    }

    @Test fun timeoutMarksTheProbeUnavailableAndClosesIt() = runBlocking {
        val response = Response { throw SocketTimeoutException() }
        assertEquals(LatencyResult.Unavailable, measureHttpLatency(response) { 0L })
        assertEquals(0L, response.closed.count)
    }

    @Test fun cancellingAnInflightProbeClosesTheConnectionAndDiscardsItsResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        lateinit var response: Response
        response = Response {
            started.complete(Unit)
            response.closed.await(2, TimeUnit.SECONDS)
            204
        }
        val pending = async { measureHttpLatency(response) { 0L } }
        started.await()
        pending.cancelAndJoin()
        assertEquals(0L, response.closed.count)
        assertTrue(pending.isCancelled)
    }
}
