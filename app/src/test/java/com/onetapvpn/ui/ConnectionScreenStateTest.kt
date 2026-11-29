package com.onetapvpn.ui

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.SubscriptionExchange
import com.onetapvpn.parser.SubscriptionImporter
import com.onetapvpn.parser.SubscriptionResponseMetadata
import com.onetapvpn.parser.SubscriptionTransport
import com.onetapvpn.profiles.CatalogError
import com.onetapvpn.profiles.CatalogResult
import com.onetapvpn.profiles.ProfileCatalog
import com.onetapvpn.profiles.ProfileCatalogStore
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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

    @Test fun permissionConsumesOriginalOnceAndNewViewModelStartsWithoutAPendingRequest() {
        val pending = PendingVpnPermission()
        val first = ServerProfile(Engine.TRUSTTUNNEL, "tt://synthetic", "First")
        val second = ServerProfile(Engine.TRUSTTUNNEL, "tt://synthetic-other", "Second")
        assertTrue(pending.beginPermission(first))
        assertFalse(pending.beginPermission(second))
        assertEquals(first, pending.consumePermission())
        assertNull(pending.consumePermission())
        assertNull(PendingVpnPermission().consumePermission())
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
        val store = FakeCatalogStore()
        val state = ConnectionScreenState(backgroundScope, store, StandardTestDispatcher(testScheduler))
        runCurrent()
        var openedOld = false
        state.import { openedOld = true; ByteArrayInputStream("tt://old".toByteArray()) }
        state.import { ByteArrayInputStream("tt://current".toByteArray()) }
        runCurrent()
        assertFalse(openedOld)
        assertEquals("tt://current", state.selected?.profile?.rawLink)
        state.import { TrackedStream(MAX_PROFILE_BYTES + 1) }
        runCurrent()
        assertEquals("tt://current", state.selected?.profile?.rawLink)
        assertEquals("Размер файла превышает 1 МиБ", state.message)
        assertEquals(1, store.saves.size)
        state.import { importText("unknown") }
        runCurrent()
        assertEquals("tt://current", state.selected?.profile?.rawLink)
        assertEquals(1, store.saves.size)
    }

    @Test fun importSelectionAndEditAreSavedInOrderAndRestoredInANewScreen() = runTest {
        val store = FakeCatalogStore()
        val io = StandardTestDispatcher(testScheduler)
        val state = ConnectionScreenState(backgroundScope, store, io)
        assertTrue(state.loadingCatalog)
        runCurrent()
        assertNull(state.storageMessage)

        val pendingSave = CompletableDeferred<Unit>()
        store.waitBeforeSaving = pendingSave
        state.import { importText("tt://synthetic#Same\ntt://synthetic#Same") }
        runCurrent()
        val first = state.profiles.first()
        val last = state.profiles.last()
        state.select(last.id)
        val completed = last.profile.copy(rawLink = "tt://synthetic-completed")
        assertTrue(state.replaceSelected(last, completed))
        runCurrent()
        assertEquals(listOf(first.id), store.saves.map { it.selectedId })
        pendingSave.complete(Unit)
        runCurrent()
        assertEquals(listOf(first.id, last.id, last.id), store.saves.map { it.selectedId })

        val reopened = ConnectionScreenState(backgroundScope, store, io)
        runCurrent()
        assertEquals(state.profiles, reopened.profiles)
        assertEquals(last.id, reopened.selected?.id)
        assertEquals(completed, reopened.selected?.profile)
    }

    @Test fun filePickerResultDuringStartupIsImportedAfterTheStoredCatalogLoads() = runTest {
        val old = ProfileCatalog.imported(listOf(ServerProfile(Engine.TRUSTTUNNEL, "tt://old", "Old")))
        val loadGate = CompletableDeferred<Unit>()
        val store = FakeCatalogStore(old).apply { waitBeforeLoading = loadGate }
        val state = ConnectionScreenState(backgroundScope, store, StandardTestDispatcher(testScheduler))
        var opened = false
        state.import {
            opened = true
            importText("tt://new")
        }
        runCurrent()
        assertFalse(opened)
        loadGate.complete(Unit)
        runCurrent()
        assertTrue(opened)
        assertEquals("tt://new", store.snapshot?.selected?.profile?.rawLink)
    }

    @Test fun loadAndSaveFailuresKeepTheScreenUsableAndDoNotOverwriteTheStoredSnapshot() = runTest {
        val old = ProfileCatalog.imported(listOf(ServerProfile(Engine.TRUSTTUNNEL, "tt://old", "Old")))
        val store = FakeCatalogStore(old).apply {
            loadFailure = true
            saveFailure = true
        }
        val state = ConnectionScreenState(backgroundScope, store, StandardTestDispatcher(testScheduler))
        runCurrent()
        assertTrue(state.canChangeCatalog)
        assertTrue(state.canClearCatalog)
        assertEquals("Не удалось загрузить сохранённые профили", state.storageMessage)
        assertEquals(old, store.snapshot)

        state.import { importText("tt://new#New\ntt://other#Other") }
        runCurrent()
        assertEquals("tt://new#New", state.selected?.profile?.rawLink)
        state.select(state.profiles.last().id)
        runCurrent()
        assertEquals("tt://other#Other", state.selected?.profile?.rawLink)
        assertEquals("Изменения не сохранены для следующего запуска", state.storageMessage)
        assertEquals(old, store.snapshot)
    }

    @Test fun resetWaitsForQueuedWritesPreservesSelectionOnFailureAndCanBeRetried() = runTest {
        val store = FakeCatalogStore()
        val io = StandardTestDispatcher(testScheduler)
        val state = ConnectionScreenState(backgroundScope, store, io)
        runCurrent()
        state.import { importText("tt://synthetic") }
        runCurrent()
        val selected = state.selected
        val pendingSave = CompletableDeferred<Unit>()
        store.waitBeforeSaving = pendingSave
        state.import { importText("tt://another") }
        runCurrent()
        val updated = state.selected
        store.clearFailure = true
        state.clearCatalog()
        runCurrent()
        assertEquals(0, store.clearCalls)
        assertFalse(state.canChangeCatalog)
        assertEquals(selected?.id, store.snapshot?.selectedId)
        pendingSave.complete(Unit)
        runCurrent()
        assertEquals(1, store.clearCalls)
        assertEquals(updated, state.selected)
        assertEquals(updated?.id, store.snapshot?.selectedId)
        assertEquals("Не удалось очистить профили. Повторите попытку", state.storageMessage)

        store.clearFailure = false
        state.clearCatalog()
        runCurrent()
        assertNull(state.selected)
        assertNull(store.snapshot)
        assertNull(state.storageMessage)
        val reopened = ConnectionScreenState(backgroundScope, store, io)
        runCurrent()
        assertTrue(reopened.profiles.isEmpty())
    }

    @Test fun resetCanRemoveAnUnreadableSnapshotAndDiscardsAnImportAlreadyReading() = runTest {
        val store = FakeCatalogStore().apply { loadFailure = true }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val state = ConnectionScreenState(backgroundScope, store, dispatcher)
        runCurrent()
        var opened = false
        state.import {
            opened = true
            state.clearCatalog()
            importText("tt://late")
        }
        runCurrent()
        assertTrue(opened)
        assertEquals(1, store.clearCalls)
        assertTrue(state.profiles.isEmpty())
        assertTrue(store.saves.isEmpty())
        assertNull(state.storageMessage)
        state.import { importText("tt://new") }
        runCurrent()
        assertEquals("tt://new", store.snapshot?.selected?.profile?.rawLink)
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

    @Test fun subscriptionImportPersistsSelectionAndFailurePreservesPreviousCatalog() = runTest {
        val store = FakeCatalogStore()
        val io = StandardTestDispatcher(testScheduler)
        val importer = SubscriptionImporter(SubscriptionTransport { uri ->
            if (uri.path == "/bad") throw IOException("synthetic secret")
            SubscriptionExchange.Body(
                "tt://synthetic#First\nvless://id@example.com:443#Last".toByteArray(), SubscriptionResponseMetadata(200)
            )
        })
        val state = ConnectionScreenState(backgroundScope, store, io, importer)
        runCurrent()
        state.importSubscription("https://example.com/list?token=synthetic")
        runCurrent()
        assertEquals(listOf("First", "Last"), state.profiles.map { it.profile.label })
        assertEquals("First", state.selected?.profile?.label)
        state.select(state.profiles.last().id)
        runCurrent()
        state.importSubscription("https://example.com/bad")
        runCurrent()
        assertEquals("Не удалось загрузить подписку", state.message)
        assertEquals("Last", state.selected?.profile?.label)
        val reopened = ConnectionScreenState(backgroundScope, store, io, importer)
        runCurrent()
        assertEquals(state.profiles, reopened.profiles)
        assertEquals(state.selected, reopened.selected)
    }

    @Test fun txtImportExpandsHttpsSubscriptionsInPlaceAndReportsHtml() = runTest {
        val store = FakeCatalogStore()
        val requests = mutableListOf<String>()
        val importer = SubscriptionImporter(SubscriptionTransport { uri ->
            requests.add(uri.path)
            val body = if (uri.path == "/html") "<!DOCTYPE html><title>3x-ui</title>"
                else "# Servers\nvless://synthetic@example.com:443#Second\nhy2://synthetic@example.net#Third"
            SubscriptionExchange.Body(body.toByteArray(), SubscriptionResponseMetadata(200))
        })
        val state = ConnectionScreenState(backgroundScope, store, StandardTestDispatcher(testScheduler), importer)
        runCurrent()
        state.import {
            importText("tt://synthetic#First\r\nhttps://example.org/list?token=synthetic\r\n" +
                "https://example.org/html\r\nhttps://example.org/call/join/test_code\r\ntt://synthetic#Fourth")
        }
        runCurrent()
        assertEquals(listOf("/list", "/html"), requests)
        assertEquals(listOf("First", "Second", "Third", "Fourth"), state.profiles.map { it.profile.label })
        assertEquals(state.profiles, store.snapshot?.entries)
        assertEquals("First", state.selected?.profile?.label)
        assertTrue(state.message.contains("Сервер вернул HTML-страницу вместо списка серверов"))
        assertFalse(state.message.contains("token"))
    }

    @Test fun txtImportAsksOnceBeforeSendingAnyCleartextRequests() = runTest {
        var requests = 0
        val importer = SubscriptionImporter(SubscriptionTransport {
            requests++
            SubscriptionExchange.Body("tt://synthetic#Remote".toByteArray(), SubscriptionResponseMetadata(200))
        })
        val state = ConnectionScreenState(backgroundScope, FakeCatalogStore(), StandardTestDispatcher(testScheduler), importer)
        runCurrent()
        state.import { importText("http://example.org/a\nhttp://example.org/b\ntt://synthetic#Local") }
        runCurrent()
        assertTrue(state.awaitingFileHttpConfirmation)
        assertEquals(0, requests)
        state.answerFileHttpConfirmation(false)
        runCurrent()
        assertFalse(state.awaitingFileHttpConfirmation)
        assertEquals(0, requests)
        assertEquals("Local", state.selected?.profile?.label)
        state.import { importText("http://example.org/a\nhttp://example.org/b") }
        runCurrent()
        state.answerFileHttpConfirmation(true)
        runCurrent()
        assertFalse(state.awaitingFileHttpConfirmation)
        assertEquals(2, requests)
        assertEquals(listOf("Remote", "Remote"), state.profiles.map { it.profile.label })
    }

    @Test fun subscriptionsAreCancelledByUserFileImportAndReset() = runTest {
        val store = FakeCatalogStore()
        var cancelled = 0
        val importer = SubscriptionImporter(SubscriptionTransport {
            try {
                awaitCancellation()
            } finally {
                cancelled++
            }
        })
        val state = ConnectionScreenState(backgroundScope, store, StandardTestDispatcher(testScheduler), importer)
        runCurrent()
        state.import { importText("tt://old") }
        runCurrent()
        state.importSubscription("https://example.com/list")
        runCurrent()
        assertTrue(state.loadingSubscription)
        state.cancelSubscription()
        runCurrent()
        assertEquals(1, cancelled)
        assertFalse(state.loadingSubscription)
        assertEquals("tt://old", state.selected?.profile?.rawLink)

        state.importSubscription("https://example.com/list")
        runCurrent()
        state.import { importText("tt://replacement") }
        runCurrent()
        assertEquals(2, cancelled)
        assertEquals("tt://replacement", store.snapshot?.selected?.profile?.rawLink)

        state.importSubscription("https://example.com/list")
        runCurrent()
        state.clearCatalog()
        runCurrent()
        assertEquals(3, cancelled)
        assertNull(store.snapshot)
        assertTrue(state.profiles.isEmpty())
    }

    @Test fun aLateSubscriptionResponseCannotRepopulateAClearedCatalog() = runTest {
        val store = FakeCatalogStore()
        val late = CompletableDeferred<Unit>()
        val importer = SubscriptionImporter(SubscriptionTransport {
            withContext(NonCancellable) { late.await() }
            SubscriptionExchange.Body("tt://late".toByteArray(), SubscriptionResponseMetadata(200))
        })
        val state = ConnectionScreenState(backgroundScope, store, StandardTestDispatcher(testScheduler), importer)
        runCurrent()
        state.import { importText("tt://old") }
        runCurrent()
        state.importSubscription("https://example.com/list")
        runCurrent()
        state.clearCatalog()
        runCurrent()
        late.complete(Unit)
        runCurrent()
        assertNull(store.snapshot)
        assertTrue(state.profiles.isEmpty())
        assertEquals("Сохранённые профили очищены", state.message)
    }

    private fun importText(content: String) = ByteArrayInputStream(content.toByteArray())

    private class FakeCatalogStore(var snapshot: ProfileCatalog? = null) : ProfileCatalogStore {
        val saves = mutableListOf<ProfileCatalog>()
        var loadFailure = false
        var saveFailure = false
        var clearFailure = false
        var clearCalls = 0
        var waitBeforeLoading: CompletableDeferred<Unit>? = null
        var waitBeforeSaving: CompletableDeferred<Unit>? = null
        private val failure = CatalogResult.Failure(CatalogError.STORAGE_UNAVAILABLE)

        override suspend fun load(): CatalogResult<ProfileCatalog?> {
            waitBeforeLoading?.await()
            return if (loadFailure) failure else CatalogResult.Success(snapshot)
        }

        override suspend fun save(catalog: ProfileCatalog): CatalogResult<Unit> {
            saves.add(catalog)
            waitBeforeSaving?.await()
            if (saveFailure) return failure
            snapshot = catalog
            return CatalogResult.Success(Unit)
        }

        override suspend fun clear(): CatalogResult<Unit> {
            clearCalls++
            if (clearFailure) return failure
            snapshot = null
            loadFailure = false
            return CatalogResult.Success(Unit)
        }
    }

    private class TrackedStream(size: Int) : ByteArrayInputStream(ByteArray(size) { 65 }) {
        var closed = false
        override fun available() = 0
        override fun close() { closed = true }
    }
}
