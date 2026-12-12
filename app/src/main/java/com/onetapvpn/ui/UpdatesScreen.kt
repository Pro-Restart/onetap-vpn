package com.onetapvpn.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.onetapvpn.BuildConfig
import com.onetapvpn.update.ApkProgress
import com.onetapvpn.update.AppRelease
import com.onetapvpn.update.AppUpdateInstaller
import com.onetapvpn.update.AppUpdates
import com.onetapvpn.update.ReleaseCheck
import com.onetapvpn.update.UpdateSource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdatesScreen(
    updates: AppUpdates,
    source: UpdateSource,
    release: AppRelease?,
    result: ReleaseCheck?,
    onSourceChanged: (UpdateSource) -> Unit,
    onChecked: (ReleaseCheck) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val installer = remember(context) { AppUpdateInstaller(context) }
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<ApkProgress?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var readyAsset by rememberSaveable { mutableStateOf<String?>(null) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    val asset = release?.apkFor(Build.SUPPORTED_ABIS.asIterable())
    val newer = release?.isNewerThan(BuildConfig.VERSION_NAME) == true
    val sourceEnabled = !checking && !downloading

    fun changeSource(selected: UpdateSource) {
        if (selected != source) {
            readyAsset = null
            message = null
            onSourceChanged(selected)
        }
    }

    fun openInstaller() {
        message = when {
            !installer.isReady() -> "Загруженный файл больше недоступен. Скачайте его снова."
            runCatching { context.startActivity(installer.intent()) }.isSuccess -> null
            else -> "Не удалось открыть системный установщик Android."
        }
    }

    val installPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) openInstaller()
        else message = "Разрешите установку из этого источника в настройках Android."
    }

    fun requestInstall() {
        if (context.packageManager.canRequestPackageInstalls()) {
            openInstaller()
        } else {
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null))
            if (runCatching { installPermission.launch(settings) }.isFailure)
                message = "Не удалось открыть настройки установки приложений."
        }
    }

    BackHandler(onBack = onClose)
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Обновления") }, navigationIcon = {
                TextButton(onClick = onClose) { Text("Назад") }
            })
        }
    ) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Установлено · ${BuildConfig.VERSION_NAME}")
            UpdateSourceCard(updates, source, sourceEnabled, ::changeSource)
            Text(release?.let { "Последний выпуск · ${it.tag}" } ?: "Последний выпуск", style = MaterialTheme.typography.titleLarge)
            release?.publishedAt?.let(::releaseDate)?.let { Text("Дата выпуска · $it") }
            val status = when {
                checking -> "Проверяем обновления…"
                result == ReleaseCheck.FAILED -> "Не удалось проверить обновления. Попробуйте ещё раз."
                result == ReleaseCheck.RATE_LIMITED -> "GitHub временно ограничил число запросов. Попробуйте позже."
                result == ReleaseCheck.NO_RELEASE -> "Публичных выпусков пока нет."
                newer && asset == null -> "В выпуске нет APK для этого устройства."
                newer -> "Доступно обновление"
                release != null -> "Установлена актуальная версия"
                else -> "Проверяем наличие выпусков…"
            }
            Text(status)
            OutlinedButton(enabled = !checking && !downloading, onClick = {
                checking = true
                message = null
                scope.launch {
                    try {
                        onChecked(withContext(Dispatchers.IO) { updates.refresh(force = true) })
                    } finally {
                        checking = false
                    }
                }
            }) { Text("Проверить обновления") }
            if (newer && asset != null) {
                Button(enabled = !downloading && !checking, onClick = {
                    message = null
                    if (readyAsset == asset.url.toASCIIString() && installer.isReady()) {
                        requestInstall()
                    } else {
                        progress = ApkProgress(0, asset.size)
                        downloading = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { installer.download(asset) { progress = it } }
                                readyAsset = asset.url.toASCIIString()
                                lifecycle.withResumed { requestInstall() }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                message = "Не удалось скачать или проверить APK. Попробуйте ещё раз."
                            } finally {
                                downloading = false
                                progress = null
                            }
                        }
                    }
                }) { Text("Скачать и установить") }
            }
            progress?.let { sample ->
                LinearProgressIndicator(progress = { sample.percent / 100f }, modifier = Modifier.fillMaxWidth())
                Text(String.format(Locale.getDefault(), "%d%% · %.1f / %.1f МБ",
                    sample.percent, sample.bytes / 1_000_000.0, sample.total / 1_000_000.0))
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (release != null) {
                HorizontalDivider()
                Text("Список изменений", style = MaterialTheme.typography.titleMedium)
                Text(release.notes.ifBlank { "Описание выпуска отсутствует." })
            }
        }
    }
}

@Composable
private fun UpdateSourceCard(updates: AppUpdates, source: UpdateSource, enabled: Boolean, onChange: (UpdateSource) -> Unit) {
    var input by rememberSaveable(source.repository) { mutableStateOf(source.repository) }
    var expanded by remember { mutableStateOf(false) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var repositories by remember { mutableStateOf(listOf(UpdateSource.PRIMARY, source.repository).distinct()) }
    LaunchedEffect(updates, refresh) {
        loading = true
        try {
            repositories = withContext(Dispatchers.IO) { updates.forks(source.repository, force = refresh > 0) }
        } finally {
            loading = false
        }
    }
    val parsed = UpdateSource.parse(input, source.includePrereleases)
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Источник обновлений", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                        Text(source.repository + if (source.isPrimary) " (основной) ▾" else " ▾")
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        (repositories + source.repository).distinctBy { it.lowercase(Locale.ROOT) }.forEach { repo ->
                            DropdownMenuItem(text = { Text(if (repo == UpdateSource.PRIMARY) "$repo (основной)" else repo) },
                                onClick = {
                                    expanded = false
                                    manual = false
                                    UpdateSource.parse(repo, source.includePrereleases)?.let(onChange)
                                })
                        }
                        DropdownMenuItem(text = { Text("Указать другой репозиторий вручную…") }, onClick = {
                            expanded = false
                            manual = true
                        })
                    }
                }
                TextButton(onClick = { refresh++ }, enabled = enabled && !loading) { Text("↻") }
            }
            if (manual) {
                OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Свой форк · owner/repo") },
                isError = input.isNotBlank() && parsed == null,
                supportingText = if (input.isNotBlank() && parsed == null) {
                    { Text("Введите репозиторий в формате owner/repo") }
                } else null,
                singleLine = true
                )
                TextButton(enabled = enabled && parsed != null, onClick = {
                    parsed?.let(onChange)
                    manual = false
                }) { Text("Сохранить репозиторий") }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Включать пререлизы", Modifier.weight(1f))
                Switch(checked = source.includePrereleases, enabled = enabled, onCheckedChange = {
                    UpdateSource.parse(source.repository, it)?.let(onChange)
                })
            }
        }
    }
}

private fun releaseDate(value: String): String? = runCatching {
    DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
        .withZone(ZoneId.systemDefault())
        .format(Instant.parse(value))
}.getOrNull()
