package com.onetapvpn.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.LinkParser
import com.onetapvpn.parser.SubscriptionFailure
import com.onetapvpn.parser.SubscriptionImporter
import com.onetapvpn.profiles.AndroidProfileCatalogStore
import com.onetapvpn.profiles.CatalogProfile
import com.onetapvpn.profiles.CatalogResult
import com.onetapvpn.profiles.ProfileCatalog
import com.onetapvpn.profiles.ProfileCatalogStore
import com.onetapvpn.profiles.SubscriptionRepository
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal class ConnectionViewModel(application: Application) : AndroidViewModel(application) {
    val screen = ProcessProfileCatalog.get(application)
    val vpnPermission = PendingVpnPermission()

}

internal object ProcessProfileCatalog {
    private var state: ConnectionScreenState? = null

    @Synchronized
    fun get(application: Application): ConnectionScreenState = state ?: ConnectionScreenState(
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        AndroidProfileCatalogStore(application)
    ).also { state = it }
}

internal class PendingVpnPermission {
    private var pending: ServerProfile? = null
    val awaitingPermission get() = pending != null

    fun beginPermission(profile: ServerProfile): Boolean {
        if (pending != null) return false
        pending = profile
        return true
    }

    fun consumePermission(): ServerProfile? = pending.also { pending = null }
}

internal class ConnectionScreenState(
    private val scope: CoroutineScope,
    private val store: ProfileCatalogStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val subscriptionImporter: SubscriptionImporter = SubscriptionImporter()
) {

    private var catalog by mutableStateOf(ProfileCatalog())
    val profiles get() = catalog.entries
    val selected get() = catalog.selected
    var loadingCatalog by mutableStateOf(true)
        private set
    private var clearingCatalog by mutableStateOf(false)
    val canChangeCatalog get() = !loadingCatalog && !clearingCatalog
    val canClearCatalog get() = canChangeCatalog && (profiles.isNotEmpty() || storageMessage != null)
    var storageMessage by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf("Загрузите файл со ссылками")
    private var importing: Job? = null
    var loadingSubscription by mutableStateOf(false)
        private set
    private var importGeneration = 0L
    private val storageOperations = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            try {
                when (val result = withContext(io) { store.load() }) {
                    is CatalogResult.Success -> result.value?.let { catalog = it }
                    is CatalogResult.Failure -> storageMessage = "Не удалось загрузить сохранённые профили"
                }
                if (profiles.isNotEmpty()) message = "Выберите профиль"
                loadingCatalog = false
                for (operation in storageOperations) operation()
            } finally {
                storageOperations.cancel()
            }
        }
    }

    fun select(id: UUID) {
        if (!canChangeCatalog || catalog.selectedId == id) return
        val updated = catalog.select(id)
        if (updated !== catalog) save(updated)
    }

    fun replaceSelected(previous: CatalogProfile, completed: ServerProfile): Boolean {
        if (!canChangeCatalog || selected != previous) return false
        save(catalog.updateSelected(previous, completed))
        return true
    }

    fun clearCatalog() {
        if (!canClearCatalog) return
        clearingCatalog = true
        cancelImport()
        storageOperations.trySend {
            when (withContext(io) { store.clear() }) {
                is CatalogResult.Success -> {
                    catalog = ProfileCatalog()
                    message = "Сохранённые профили очищены"
                    storageMessage = null
                }
                is CatalogResult.Failure -> storageMessage = "Не удалось очистить профили. Повторите попытку"
            }
            clearingCatalog = false
        }
    }

    private fun save(updated: ProfileCatalog) {
        catalog = updated
        storageOperations.trySend {
            storageMessage = when (withContext(io) { store.save(updated) }) {
                is CatalogResult.Success -> null
                is CatalogResult.Failure -> "Изменения не сохранены для следующего запуска"
            }
        }
    }

    fun import(
        bundleFile: () -> Boolean = { false },
        requestPassword: (suspend (Boolean) -> CharArray?)? = null,
        confirmHttp: (suspend () -> Boolean)? = null,
        open: () -> InputStream?
    ) {
        // A file-picker result may arrive while a new process is restoring the catalog.
        if (loadingCatalog) {
            storageOperations.trySend { import(bundleFile, requestPassword, confirmHttp, open) }
            return
        }
        if (!canChangeCatalog) return
        runImport("Не удалось прочитать файл", subscription = false) {
            val stream = open() ?: throw IOException()
            val content = readProfileBytes(stream)
            coroutineContext.ensureActive()
            subscriptionImporter.loadFile(
                content,
                bundleFile = bundleFile(),
                requestPassword = requestPassword?.let { ask ->
                    { retry -> withContext(Dispatchers.Main.immediate) { ask(retry) } }
                },
                confirmHttp = confirmHttp?.let { ask ->
                    { withContext(Dispatchers.Main.immediate) { ask() } }
                }
            )
        }
    }

    fun importSubscription(
        url: String,
        httpConfirmed: Boolean = false,
        requestPassword: (suspend (Boolean) -> CharArray?)? = null,
        confirmHttp: (suspend () -> Boolean)? = null
    ) {
        if (loadingCatalog) {
            storageOperations.trySend { importSubscription(url, httpConfirmed, requestPassword, confirmHttp) }
            return
        }
        if (!canChangeCatalog) return
        runImport("Не удалось загрузить подписку", subscription = true) {
            subscriptionImporter.load(
                url, httpConfirmed,
                requestPassword = requestPassword?.let { ask ->
                    { retry -> withContext(Dispatchers.Main.immediate) { ask(retry) } }
                },
                confirmHttp = confirmHttp?.let { ask ->
                    { withContext(Dispatchers.Main.immediate) { ask() } }
                }
            )
        }
    }

    fun refreshSubscription(
        requestPassword: (suspend (Boolean) -> CharArray?)? = null,
        confirmHttp: (suspend () -> Boolean)? = null
    ) {
        if (!canChangeCatalog || loadingSubscription) return
        val url = catalog.subscriptionUrl
        if (url == null) {
            message = "Вставьте ссылку подписки, чтобы обновлять список серверов"
            return
        }
        importSubscription(url, requestPassword = requestPassword, confirmHttp = confirmHttp)
    }

    fun cancelSubscription() {
        if (!loadingSubscription) return
        cancelImport()
        message = "Загрузка подписки отменена"
    }

    private fun cancelImport() {
        importGeneration++
        importing?.cancel()
        loadingSubscription = false
    }

    private fun runImport(
        failureMessage: String,
        subscription: Boolean,
        read: suspend () -> LinkParser.ImportReport
    ) {
        cancelImport()
        val generation = importGeneration
        loadingSubscription = subscription
        importing = scope.launch {
            try {
                val (report, imported) = withContext(io) {
                    val parsed = read()
                    ensureActive()
                    val importedCatalog = parsed.profiles.takeIf { it.isNotEmpty() }?.let { ProfileCatalog.imported(it) }
                    parsed to importedCatalog
                }
                ensureActive()
                if (generation != importGeneration) return@launch
                if (imported != null) save(SubscriptionRepository.replace(catalog, imported, report.sourceUrl))
                val count = if (report.profiles.isEmpty()) "Ни одна ссылка не распознана"
                    else "Распознано профилей: ${report.profiles.size}"
                val details = buildList {
                    add(count)
                    if (report.unrecognized > 0) add("Не распознано: ${report.unrecognized}")
                    report.freeTurnErrors.groupingBy { it }.eachCount().forEach { (error, total) ->
                        add("${error.message} ($total)")
                    }
                    if (!subscription && report.mihomoRejected > 0) add("Не распознано профилей Mihomo: ${report.mihomoRejected}")
                }
                message = details.joinToString("\n")
            } catch (e: CancellationException) {
                throw e
            } catch (failure: SubscriptionFailure) {
                ensureActive()
                message = failure.reason.message
            } catch (_: ProfileFileTooLarge) {
                ensureActive()
                message = "Размер файла превышает 1 МиБ"
            } catch (_: Exception) {
                ensureActive()
                message = failureMessage
            } finally {
                if (generation == importGeneration) loadingSubscription = false
            }
        }
    }
}

internal const val MAX_PROFILE_BYTES = 1024 * 1024
internal class ProfileFileTooLarge : IOException()

internal fun shouldRequestNotificationPermission(sdk: Int, granted: Boolean): Boolean =
    sdk >= 33 && !granted

internal suspend fun readProfileText(stream: InputStream): String = readProfileBytes(stream).toString(Charsets.UTF_8)

private suspend fun readProfileBytes(stream: InputStream): ByteArray = stream.use { input ->
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        coroutineContext.ensureActive()
        val count = input.read(buffer, 0, minOf(buffer.size, MAX_PROFILE_BYTES + 1 - output.size()))
        if (count < 0) break
        if (count == 0) {
            val next = input.read()
            if (next < 0) break
            output.write(next)
        } else {
            output.write(buffer, 0, count)
        }
        if (output.size() > MAX_PROFILE_BYTES) throw ProfileFileTooLarge()
    }
    output.toByteArray()
}
