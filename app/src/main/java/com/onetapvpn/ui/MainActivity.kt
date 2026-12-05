package com.onetapvpn.ui

import android.Manifest
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.Crossfade
import androidx.compose.ui.graphics.Color
import com.onetapvpn.engine.SessionPhase
import com.onetapvpn.profiles.shouldSwitchProfile
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.VpnService
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.onetapvpn.engine.AppVpnService
import com.onetapvpn.engine.FreeTurnVkSession
import com.onetapvpn.engine.displayText
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.parser.SubscriptionFailure
import com.onetapvpn.parser.subscriptionUri
import com.onetapvpn.profiles.CatalogProfile
import com.onetapvpn.update.AppRelease
import com.onetapvpn.update.AppUpdateJob
import com.onetapvpn.update.AppUpdates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.UUID

class MainActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_TILE_REQUEST = "com.onetapvpn.extra.TILE_REQUEST"
        private val tileRequestToken = UUID.randomUUID().toString()

        internal fun tileConnectIntent(context: android.content.Context): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_TILE_REQUEST, tileRequestToken)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        private fun consumeTileRequest(intent: Intent): Boolean {
            val matches = intent.getStringExtra(EXTRA_TILE_REQUEST) == tileRequestToken
            intent.removeExtra(EXTRA_TILE_REQUEST)
            return matches
        }
    }

    private var connectFromTile by mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        connectFromTile = consumeTileRequest(intent)
    }

    private val model by lazy { ViewModelProvider(this)[ConnectionViewModel::class.java] }
    private val screen get() = model.screen
    private val pendingVpn get() = model.vpnPermission
    private val session by lazy { AppVpnService.states(applicationContext) }

    private val updates by lazy { AppUpdates(applicationContext) }

    private class RelayDraftSelection(val entry: CatalogProfile, val draft: FreeTurnImport.RelayDraft)
    private var confirmFileHttp by mutableStateOf<Uri?>(null)
    private var vkAuth by mutableStateOf(false)
    private var relayDraft by mutableStateOf<RelayDraftSelection?>(null)

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? -> uri?.let { loadProfilesFrom(it) } }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendingVpn.consumePermission()?.let(::prepareVpn)
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val profile = pendingVpn.consumePermission() ?: return@registerForActivityResult
        if (result.resultCode == RESULT_OK) startVpn(profile)
        else screen.message = "Разрешение на VPN не получено"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        connectFromTile = savedInstanceState == null && consumeTileRequest(intent)
        AppUpdateJob.schedule(applicationContext)
        setContent {
            val current by produceState(session.value, session) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    session.collect { value = it }
                }
            }
            LaunchedEffect(connectFromTile, screen.loadingCatalog) {
                if (connectFromTile && !screen.loadingCatalog) {
                    connectFromTile = false
                    if (!session.value.canDisconnect) requestConnect()
                }
            }
            val entries = screen.profiles
            val snapshot = current
            var refresh by remember(entries, snapshot) { mutableIntStateOf(0) }
            var latencies by remember(entries, snapshot, refresh) { mutableStateOf<Map<UUID, LatencyResult>>(emptyMap()) }
            var measuring by remember(entries, snapshot, refresh) { mutableStateOf(refresh > 0) }
            LaunchedEffect(refresh, entries, snapshot) {
                try {
                    val requested = refresh > 0
                    val network = if (requested) physicalNetwork(applicationContext) else null
                    val slots = Semaphore(4)
                    val results = withContext(Dispatchers.IO) {
                        entries.map { entry ->
                            async {
                                slots.withPermit {
                                    val active = snapshot.phase == SessionPhase.CONNECTED && snapshot.catalogId == entry.id
                                    val result = when {
                                        active && requested -> probeThroughVpn(applicationContext)
                                        active -> null
                                        else -> measureProfileLatency(network, entry.profile)
                                            .takeIf { requested || it == LatencyResult.AfterConnection }
                                    }
                                    result?.let { entry.id to it }
                                }
                            }
                        }.awaitAll().filterNotNull().toMap()
                    }
                    if (session.value == snapshot && (!requested || physicalNetwork(applicationContext) == network)) {
                        latencies = results
                    }
                } finally {
                    measuring = false
                }
            }
            val trafficSample by AppVpnService.traffic.collectAsState()
            val traffic = trafficSample?.takeIf { it.attemptId == current.attemptId && current.phase == SessionPhase.CONNECTED }?.display
            val update = produceState(updates.visible()) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        value = updates.visible()
                        withContext(Dispatchers.IO) { updates.refresh() }
                        value = updates.visible()
                        delay(60_000)
                    }
                }
            }
            var dismissedTag by remember(update.value?.tag) { mutableStateOf<String?>(null) }
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    var subscriptionDialog by remember { mutableStateOf(false) }
                    if (vkAuth) {
                        FreeTurnVkDialog(activityWindow = window, onDismiss = { vkAuth = false })
                        return@Surface
                    }
                    MainScreen(
                        update = update.value?.takeUnless { it.tag == dismissedTag },
                        onDownloadUpdate = { release ->
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.url))
                                    .addCategory(Intent.CATEGORY_BROWSABLE))
                            } catch (_: android.content.ActivityNotFoundException) {
                                screen.message = "Браузер недоступен"
                            }
                        },
                        onSnoozeUpdate = { release ->
                            updates.snooze(release)
                            dismissedTag = release.tag
                        },
                        profiles = screen.profiles,
                        selectedId = screen.selected?.id,
                        selectedProfile = screen.selected?.profile,
                        statusMessage = screen.message,
                        storageMessage = screen.storageMessage,
                        loadingCatalog = screen.loadingCatalog,
                        canChangeCatalog = screen.canChangeCatalog,
                        vpnStatus = current.displayText(),
                        phase = current.phase,
                        canDisconnect = current.canDisconnect,
                        traffic = traffic,
                        latencies = latencies,
                        measuring = measuring,
                        onRefreshLatency = { refresh++ },
                        onPickFile = { filePicker.launch("*/*") },
                        onPickSubscription = { subscriptionDialog = true },
                        onCancelSubscription = if (screen.loadingSubscription) screen::cancelSubscription else null,
                        onSelectProfile = { id ->
                            val previous = screen.selected?.id
                            if (!pendingVpn.awaitingPermission && session.value.phase != SessionPhase.DISCONNECTING) {
                                screen.select(id)
                                val active = session.value
                                if (screen.selected?.id == id &&
                                    shouldSwitchProfile(active.canDisconnect, active.catalogId, previous, id)) requestConnect()
                            }
                        },
                        onClearCatalog = if (screen.canClearCatalog) {
                            {
                                relayDraft = null
                                screen.clearCatalog()
                            }
                        } else null,
                        onConnectClick = {
                            val active = session.value
                            if (active.canDisconnect) active.attemptId?.let { AppVpnService.stop(this, it) }
                            else if (active.phase != SessionPhase.DISCONNECTING) requestConnect()
                        },
                        onOpenVk = { vkAuth = true },
                        freeTurnMode = screen.freeTurnMode,
                        onFreeTurnMode = { mode ->
                            if (screen.freeTurnMode != mode && !pendingVpn.awaitingPermission) {
                                screen.freeTurnMode = mode
                                if (current.engine == Engine.FREETURN && current.canDisconnect) requestConnect()
                            }
                        }
                    )
                    if (subscriptionDialog) {
                        SubscriptionDialog(onDismiss = { subscriptionDialog = false }) { url, cleartext ->
                            subscriptionDialog = false
                            screen.importSubscription(url, cleartext)
                        }
                    }
                    confirmFileHttp?.let { uri ->
                        AlertDialog(
                            onDismissRequest = { confirmFileHttp = null },
                            title = { Text("Загрузка подписок по HTTP") },
                            text = { Text("Файл содержит URL подписок с незашифрованным соединением.") },
                            confirmButton = {
                                TextButton(onClick = {
                                    confirmFileHttp = null
                                    loadProfilesFrom(uri, httpConfirmed = true)
                                }) { Text("Продолжить") }
                            },
                            dismissButton = {
                                TextButton(onClick = { confirmFileHttp = null }) { Text("Отмена") }
                            }
                        )
                    }
                    relayDraft?.let { edit ->
                        FreeTurnRelayDialog(edit.draft, onDismiss = { relayDraft = null }) { ready ->
                            relayDraft = null
                            val completed = edit.entry.profile.copy(rawLink = ready.link, label = ready.profile.mode.label)
                            if (screen.replaceSelected(edit.entry, completed)) requestConnect()
                        }
                    }
                }
            }
        }
    }

    private fun loadProfilesFrom(uri: Uri, httpConfirmed: Boolean = false) {
        val resolver = applicationContext.contentResolver
        screen.import(httpConfirmed, onHttpConfirmation = { confirmFileHttp = uri }) { resolver.openInputStream(uri) }
    }

    private fun requestConnect() {
        if (pendingVpn.awaitingPermission || !screen.canChangeCatalog) return
        val entry = screen.selected ?: run {
            Toast.makeText(this, "Выберите профиль", Toast.LENGTH_SHORT).show()
            return
        }
        var profile = entry.profile

        if (profile.engine == Engine.FREETURN) {
            when (val imported = FreeTurnLinkParser.parse(profile.rawLink, screen.freeTurnMode)) {
                is FreeTurnImport.RelayDraft -> {
                    relayDraft = RelayDraftSelection(entry, imported)
                    return
                }
                is FreeTurnImport.Invalid -> {
                    screen.message = imported.error.message
                    return
                }
                is FreeTurnImport.Valid -> {
                    val mode = imported.profile.mode
                    if (!mode.canConnect(mode == FreeTurnMode.DIRECT || FreeTurnVkSession.available(applicationContext))) {
                        screen.message = "Для FreeTurn Relay войдите в VK"
                        vkAuth = true
                        return
                    }
                    profile = profile.copy(rawLink = imported.link, label = mode.label)
                }
            }
        }
        requestNotifications(profile.copy(catalogId = entry.id))
    }

    private fun requestNotifications(profile: ServerProfile) {
        val granted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (shouldRequestNotificationPermission(Build.VERSION.SDK_INT, granted)) {
            if (pendingVpn.beginPermission(profile)) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            prepareVpn(profile)
        }
    }

    private fun prepareVpn(profile: ServerProfile) {
        // Обязательный системный шаг: VpnService.prepare() возвращает Intent,
        // только если разрешение ещё не выдано этому приложению — если null,
        // можно стартовать сразу.
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            if (pendingVpn.beginPermission(profile)) vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startVpn(profile)
        }
    }

    private fun startVpn(profile: ServerProfile) {
        try {
            AppVpnService.start(this, profile)
        } catch (_: Exception) {
            screen.message = "Не удалось запустить подключение VPN."
        }
    }
}

@Composable
private fun MainScreen(
    update: AppRelease?,
    onDownloadUpdate: (AppRelease) -> Unit,
    onSnoozeUpdate: (AppRelease) -> Unit,
    profiles: List<CatalogProfile>,
    selectedId: UUID?,
    selectedProfile: ServerProfile?,
    statusMessage: String,
    storageMessage: String?,
    loadingCatalog: Boolean,
    canChangeCatalog: Boolean,
    onPickFile: () -> Unit,
    onPickSubscription: () -> Unit,
    onCancelSubscription: (() -> Unit)?,
    onSelectProfile: (UUID) -> Unit,
    onClearCatalog: (() -> Unit)?,
    onConnectClick: () -> Unit,
    onOpenVk: () -> Unit,
    freeTurnMode: FreeTurnMode,
    onFreeTurnMode: (FreeTurnMode) -> Unit,
    vpnStatus: String? = null,
    phase: SessionPhase,
    canDisconnect: Boolean,
    traffic: TrafficDisplay?,
    latencies: Map<UUID, LatencyResult>,
    measuring: Boolean,
    onRefreshLatency: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("OneTap VPN", fontSize = 26.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 16.dp))

        OutlinedButton(onClick = onPickFile, enabled = canChangeCatalog, modifier = Modifier.fillMaxWidth()) {
            Text("Загрузить файл со ссылками (.txt)")
        }
        OutlinedButton(onClick = onPickSubscription, enabled = canChangeCatalog, modifier = Modifier.fillMaxWidth()) {
            Text("Импортировать подписку")
        }
        if (onCancelSubscription != null) {
            TextButton(onClick = onCancelSubscription) { Text("Отменить загрузку подписки") }
        }
        if (onClearCatalog != null) {
            TextButton(onClick = onClearCatalog) { Text("Очистить сохранённые профили") }
        }

        update?.let { release ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (release.engineUpdated) "Доступно обновление (вышла новая версия движка)"
                         else "Доступно обновление")
                    Row {
                        TextButton(onClick = { onDownloadUpdate(release) }) { Text("Скачать APK") }
                        TextButton(onClick = { onSnoozeUpdate(release) }) { Text("Позже") }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (profiles.isNotEmpty()) {
            TextButton(enabled = !measuring, onClick = onRefreshLatency) {
                Text(if (measuring) "Измеряем задержку…" else "Обновить задержку")
            }
        }
        if (profiles.isNotEmpty()) {
            Text("Выберите сервер:", fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.Start))
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(profiles, key = { it.id.toString() }) { entry ->
                    ProfileRow(
                        profile = entry.profile,
                        isSelected = entry.id == selectedId,
                        enabled = canChangeCatalog && phase != SessionPhase.DISCONNECTING,
                        result = latencies[entry.id],
                        measured = latencies.containsKey(entry.id),
                        onClick = { onSelectProfile(entry.id) }
                    )
                }
            }
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }

        vpnStatus?.let { Text(it) }
        val catalogMessage = if (loadingCatalog) "Загрузка сохранённых профилей…" else statusMessage
        Text(catalogMessage, modifier = Modifier.padding(vertical = 12.dp))
        storageMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        if (canDisconnect) {
            if (traffic == null) Text("Статистика трафика недоступна")
            else Text("↓ ${traffic.down} КБ/с · ↑ ${traffic.up} КБ/с · ${(traffic.received + traffic.sent) / 1000} КБ за сессию (оценка приложения)")
        }

        if (selectedProfile?.engine == Engine.FREETURN) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mode in FreeTurnMode.entries) {
                    FilterChip(
                        selected = mode == freeTurnMode,
                        enabled = canChangeCatalog,
                        onClick = { onFreeTurnMode(mode) },
                        label = { Text(if (mode == FreeTurnMode.RELAY) "Relay" else "Direct") }
                    )
                }
            }
        }
        TextButton(onClick = onOpenVk) { Text("Сессия VK для FreeTurn") }

        val buttonLabel = when (phase) {
            SessionPhase.CONNECTING -> "Подключение..."
            SessionPhase.DISCONNECTING -> "Отключение..."
            else -> if (canDisconnect) "Отключиться" else "Подключиться"
        }
        val buttonColor by animateColorAsState(
            if (canDisconnect) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
            label = "vpnButtonColor"
        )
        Button(
            onClick = onConnectClick,
            colors = ButtonDefaults.buttonColors(containerColor = buttonColor),
            enabled = phase != SessionPhase.DISCONNECTING && (canDisconnect || (selectedProfile != null && canChangeCatalog)),
            modifier = Modifier.fillMaxWidth().height(64.dp)
        ) {
            Crossfade(targetState = buttonLabel, label = "vpnButtonLabel") { label ->
                Text(label, fontSize = 18.sp)
            }
        }
    }
}

@Composable
private fun SubscriptionDialog(onDismiss: () -> Unit, onImport: (String, Boolean) -> Unit) {
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var httpConfirmation by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (httpConfirmation) "Загрузка по HTTP" else "Импорт подписки") },
        text = {
            if (httpConfirmation) {
                Text("URL и ответ будут переданы без шифрования. Продолжить загрузку?")
            } else {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it; error = null },
                    label = { Text("URL подписки") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    isError = error != null,
                    supportingText = { error?.let { Text(it) } }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (httpConfirmation) {
                    onImport(input, true)
                } else {
                    try {
                        if (subscriptionUri(input).scheme.equals("http", true)) httpConfirmation = true
                        else onImport(input, false)
                    } catch (failure: SubscriptionFailure) {
                        error = failure.reason.message
                    }
                }
            }) { Text(if (httpConfirmation) "Продолжить" else "Загрузить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
private fun ProfileRow(profile: ServerProfile, isSelected: Boolean, enabled: Boolean, result: LatencyResult?, measured: Boolean, onClick: () -> Unit) {
    val bg = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
    Surface(color = bg, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), enabled = enabled, onClick = onClick) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(profile.label, fontWeight = FontWeight.Medium)
            Text(profile.engine.name, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (measured) {
                val latency = (result as? LatencyResult.Measured)?.millis
                val quality = when {
                    result == LatencyResult.AfterConnection -> "Доступно после подключения"
                    latency == null -> "Недоступно"
                    latency < 100 -> "Быстро"
                    latency < 250 -> "Средне"
                    else -> "Медленно"
                }
                val color = when (quality) {
                    "Быстро" -> Color(0xFF218044)
                    "Медленно" -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(latency?.let { "$it мс · $quality" } ?: quality, color = color)
            }
        }
    }
}
