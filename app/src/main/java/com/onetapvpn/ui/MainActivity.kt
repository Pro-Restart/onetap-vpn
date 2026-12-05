package com.onetapvpn.ui

import android.Manifest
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
            OneTapTheme {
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
                        activeName = if (current.canDisconnect) screen.profiles
                            .firstOrNull { it.id == current.catalogId }?.let(::catalogDisplayName)
                            ?: current.label?.let(::profileDisplayName) else null,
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
                        onOpenVk = { vkAuth = true }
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
                            val completed = edit.entry.profile.copy(rawLink = ready.link)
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
            when (val imported = entry.connectionConfig()) {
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
                        screen.message = "Для подключения через VK войдите в аккаунт"
                        vkAuth = true
                        return
                    }
                    profile = profile.copy(rawLink = imported.link)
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

@OptIn(ExperimentalMaterial3Api::class)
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
    vpnStatus: String,
    activeName: String?,
    phase: SessionPhase,
    canDisconnect: Boolean,
    traffic: TrafficDisplay?,
    latencies: Map<UUID, LatencyResult>,
    measuring: Boolean,
    onRefreshLatency: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val current = profiles.firstOrNull { it.id == selectedId }
    val category = remember(current) { current?.let(::profileCategory) }
    val selectionEnabled = canChangeCatalog && phase != SessionPhase.DISCONNECTING
    var importing by remember { mutableStateOf(false) }
    var selectingServer by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf<ProfileCategory?>(null) }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = { Text("OneTap VPN", style = MaterialTheme.typography.titleLarge) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background),
                actions = {
                    Box {
                        TextButton(onClick = { importing = true }, enabled = canChangeCatalog) { Text("Импорт") }
                        DropdownMenu(expanded = importing, onDismissRequest = { importing = false }) {
                            DropdownMenuItem(text = { Text("Импорт подписки") }, onClick = {
                                importing = false
                                onPickSubscription()
                            })
                            DropdownMenuItem(text = { Text("Загрузить файл") }, onClick = {
                                importing = false
                                onPickFile()
                            })
                        }
                    }
                    TextButton(onClick = onOpenVk) { Text("VK") }
                }
            )
        }
    ) { insets ->
        BoxWithConstraints(
            Modifier.fillMaxSize().padding(insets).padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            val landscape = maxWidth > maxHeight && maxWidth >= 500.dp
            val compact = maxHeight < 560.dp
            val connection: @Composable () -> Unit = {
                ConnectionPanel(
                    phase = phase, status = vpnStatus, activeName = activeName, canDisconnect = canDisconnect,
                    enabled = phase != SessionPhase.DISCONNECTING &&
                        (canDisconnect || (selectedProfile != null && canChangeCatalog)),
                    traffic = traffic, compact = compact, onClick = onConnectClick
                )
            }
            val server: @Composable () -> Unit = {
                val catalogMessage = if (loadingCatalog) "Загрузка сохранённых профилей…" else statusMessage
                if (catalogMessage.isNotBlank()) {
                    Text(catalogMessage, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                storageMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
                if (onCancelSubscription != null) {
                    TextButton(onClick = onCancelSubscription) { Text("Отменить загрузку подписки") }
                }
                update?.let { release ->
                    Row {
                        TextButton(onClick = { onDownloadUpdate(release) }) { Text("Скачать обновление") }
                        TextButton(onClick = { onSnoozeUpdate(release) }) { Text("Позже") }
                    }
                }
                SelectedServerCard(
                    entry = current,
                    category = category,
                    latency = current?.let { latencies[it.id] },
                    enabled = selectionEnabled && profiles.isNotEmpty(),
                    onOpen = { selectingServer = true },
                    onHelp = { help = category }
                )
            }
            if (landscape) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { connection() }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) { server() }
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Spacer(Modifier.weight(1f))
                    connection()
                    Spacer(Modifier.weight(1f))
                    server()
                }
            }
        }
    }

    if (selectingServer) {
        ServerSelectionSheet(
            profiles = profiles, selectedId = selectedId, latencies = latencies,
            enabled = selectionEnabled, measuring = measuring, onRefreshLatency = onRefreshLatency,
            onSelect = { id ->
                selectingServer = false
                onSelectProfile(id)
            },
            onClearCatalog = onClearCatalog?.let { clear ->
                { selectingServer = false; clear() }
            },
            onDismiss = { selectingServer = false }
        )
    }
    help?.let { ProtocolHelpCard(it, onDismiss = { help = null }) }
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
                    modifier = Modifier.fillMaxWidth(),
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
