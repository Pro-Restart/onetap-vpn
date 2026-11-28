package com.onetapvpn.ui

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionScreenStateTest {
    @Test fun notificationPromptOnlyAppliesToMissingRuntimePermission() {
        assertFalse(shouldRequestNotificationPermission(32, granted = false))
        assertTrue(shouldRequestNotificationPermission(33, granted = false))
        assertFalse(shouldRequestNotificationPermission(33, granted = true))
    }

    @Test fun permissionConsumesOriginalOnceAndNewProcessStartsEmpty() = runTest {
        val state = ConnectionScreenState(backgroundScope)
        val first = ServerProfile(Engine.TRUSTTUNNEL, "tt://synthetic", "First")
        val second = ServerProfile(Engine.TRUSTTUNNEL, "tt://synthetic-other", "Second")
        assertTrue(state.beginPermission(first))
        state.selected = second
        assertFalse(state.beginPermission(second))
        assertEquals(first, state.consumePermission())
        assertNull(state.consumePermission())
        assertNull(ConnectionScreenState(backgroundScope).consumePermission())
    }

    @Test fun actualBytesEnforceInclusiveLimitAndCloseStreams() = runTest {
        val exact = TrackedStream(MAX_PROFILE_BYTES)
        assertEquals(MAX_PROFILE_BYTES, readProfileText(exact).length)
        assertTrue(exact.closed)
        val oversized = TrackedStream(MAX_PROFILE_BYTES + 1)
        assertTrue(runCatching { readProfileText(oversized) }.exceptionOrNull() is ProfileFileTooLarge)
        assertTrue(oversized.closed)
        val broken = object : InputStream() {
            var closed = false
            override fun read(): Int = throw IOException("synthetic")
            override fun close() { closed = true }
        }
        assertTrue(runCatching { readProfileText(broken) }.exceptionOrNull() is IOException)
        assertTrue(broken.closed)
    }

    @Test fun laterImportWinsAndOversizePreservesSelection() = runTest {
        val state = ConnectionScreenState(backgroundScope, StandardTestDispatcher(testScheduler))
        var openedOld = false
        state.import { openedOld = true; ByteArrayInputStream("tt://old".toByteArray()) }
        state.import { ByteArrayInputStream("tt://current".toByteArray()) }
        runCurrent()
        assertFalse(openedOld)
        assertEquals("tt://current", state.selected?.rawLink)
        state.import { TrackedStream(MAX_PROFILE_BYTES + 1) }
        runCurrent()
        assertEquals("tt://current", state.selected?.rawLink)
        assertEquals("Размер файла превышает 1 МиБ", state.message)
    }

    @Test fun cancellationBetweenChunksClosesStreamWithoutReadingFurther() = runTest {
        var reads = 0
        var closed = false
        val job = launch {
            val running = coroutineContext[kotlinx.coroutines.Job]!!
            readProfileText(object : InputStream() {
                override fun read(): Int = error("Bulk reads expected")
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    reads++
                    buffer[offset] = 65
                    running.cancel()
                    return 1
                }
                override fun close() { closed = true }
            })
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(closed)
        assertEquals(1, reads)
    }

    private class TrackedStream(size: Int) : ByteArrayInputStream(ByteArray(size) { 65 }) {
        var closed = false
        override fun available() = 0
        override fun close() { closed = true }
    }
}
