package com.onetapvpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.LinkParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal class ConnectionViewModel : ViewModel() {
    val screen = ConnectionScreenState(viewModelScope)
}

internal class ConnectionScreenState(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO
) {
    var profiles by mutableStateOf<List<ServerProfile>>(emptyList())
        private set
    var selected by mutableStateOf<ServerProfile?>(null)
    var message by mutableStateOf("Загрузите файл со ссылками")
    private var pending: ServerProfile? = null
    val awaitingPermission get() = pending != null
    private var importing: Job? = null

    fun beginPermission(profile: ServerProfile): Boolean {
        if (pending != null) return false
        pending = profile
        return true
    }

    fun consumePermission(): ServerProfile? = pending.also { pending = null }

    fun replaceSelected(previous: ServerProfile, completed: ServerProfile): Boolean {
        if (selected !== previous) return false
        profiles = profiles.map { if (it === previous) completed else it }
        selected = completed
        return true
    }

    fun import(open: () -> InputStream?) {
        importing?.cancel()
        importing = scope.launch {
            try {
                val report = withContext(io) {
                    val stream = open() ?: throw IOException()
                    val content = readProfileText(stream)
                    ensureActive()
                    LinkParser.parseWithReport(content)
                }
                ensureActive()
                if (report.profiles.isNotEmpty()) {
                    profiles = report.profiles
                    selected = report.profiles.first()
                }
                val count = if (report.profiles.isEmpty()) "Ни одна ссылка не распознана"
                    else "Распознано профилей: ${report.profiles.size}"
                val errors = report.freeTurnErrors.groupingBy { it }.eachCount().entries
                    .joinToString("\n") { "${it.key.message} (${it.value})" }
                message = if (errors.isEmpty()) count else "$count\n$errors"
            } catch (e: CancellationException) {
                throw e
            } catch (_: ProfileFileTooLarge) {
                ensureActive()
                message = "Размер файла превышает 1 МиБ"
            } catch (_: Exception) {
                ensureActive()
                message = "Не удалось прочитать файл"
            }
        }
    }
}

internal const val MAX_PROFILE_BYTES = 1024 * 1024
internal class ProfileFileTooLarge : IOException()

internal fun shouldRequestNotificationPermission(sdk: Int, granted: Boolean): Boolean =
    sdk >= 33 && !granted

internal suspend fun readProfileText(stream: InputStream): String = stream.use { input ->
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
    output.toString(Charsets.UTF_8.name())
}
