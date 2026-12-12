package com.onetapvpn.ui

import android.Manifest
import com.onetapvpn.routing.AppBypassRepository
import com.onetapvpn.routing.RoscomRuleCache
import com.onetapvpn.engine.SessionPhase
import com.onetapvpn.profiles.shouldSwitchProfile
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import android.content.Intent
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.net.VpnService
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.onetapvpn.engine.AppVpnService
import com.onetapvpn.engine.FreeTurnVkSession
import com.onetapvpn.engine.displayText
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.isSubscriptionUrl
import com.onetapvpn.profiles.CatalogProfile
import com.onetapvpn.update.AppUpdateJob
import com.onetapvpn.update.AppUpdates
import com.onetapvpn.update.ReleaseCheck
import com.onetapvpn.BuildConfig
import com.onetapvpn.R
import com.onetapvpn.parser.ExternalImport
import com.onetapvpn.parser.parseExternalImport
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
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
    private var externalImports by mutableIntStateOf(0)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        connectFromTile = consumeTileRequest(intent)
        handleExternalImport(intent)
    }

    private val model by lazy { ViewModelProvider(this)[ConnectionViewModel::class.java] }
    private val screen get() = model.screen
    private val pendingVpn get() = model.vpnPermission
    private val session by lazy { AppVpnService.states(applicationContext) }

    private val updates by lazy { AppUpdates(applicationContext) }

    private class RelayDraftSelection(val entry: CatalogProfile, val draft: FreeTurnImport.RelayDraft)
    private data class PasswordPrompt(val retry: Boolean, val answer: CompletableDeferred<CharArray?>)
    private var passwordPrompt by mutableStateOf<PasswordPrompt?>(null)
    private var confirmFileHttp by mutableStateOf<CompletableDeferred<Boolean>?>(null)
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
        if (savedInstanceState == null) handleExternalImport(intent)
        AppUpdateJob.schedule(applicationContext)
        RoscomRuleCache.refresh(applicationContext, AppBypassRepository.get(this).settings.value.sites.routing)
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
            val bypass = remember { AppBypassRepository.get(applicationContext) }
            val bypassSettings by bypass.settings.collectAsState()
            var showBypass by remember { mutableStateOf(false) }
            val installed by produceState(emptyList<BypassApp>(), bypass, showBypass) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    value = withContext(Dispatchers.IO) { loadBypassApps(applicationContext, bypass) }
                }
            }
            val bypassCount = if (current.canDisconnect && current.engine == Engine.TRUSTTUNNEL) 0
                else installed.count { bypassSettings.isExcluded(it.packageName) }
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
            var latestRelease by remember { mutableStateOf(updates.latest()) }
            var updateResult by remember { mutableStateOf<ReleaseCheck?>(null) }
            var updateSource by remember { mutableStateOf(updates.source()) }
            var showUpdates by rememberSaveable { mutableStateOf(false) }
            LaunchedEffect(externalImports) {
                if (externalImports != 0) showUpdates = false
            }
            LaunchedEffect(updates, updateSource) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        updateResult = withContext(Dispatchers.IO) { updates.refresh() }
                        latestRelease = updates.latest()
                        delay(60_000)
                    }
                }
            }
            OneTapTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    if (vkAuth) {
                        FreeTurnVkDialog(activityWindow = window, onDismiss = { vkAuth = false })
                        return@Surface
                    }
                    if (showUpdates) {
                        UpdatesScreen(
                            updates, updateSource, latestRelease, updateResult,
                            onSourceChanged = { selected ->
                                if (selected != updateSource) {
                                    updates.selectSource(selected)
                                    latestRelease = null
                                    updateResult = null
                                    updateSource = selected
                                }
                            },
                            onChecked = {
                                latestRelease = updates.latest()
                                updateResult = it
                            },
                            onClose = { showUpdates = false }
                        )
                        return@Surface
                    }
                    MainScreen(
                        hasUpdate = latestRelease?.isNewerThan(BuildConfig.VERSION_NAME) == true,
                        onOpenUpdates = { showUpdates = true },
                        profiles = screen.profiles,
                        selectedId = screen.selected?.id,
                        selectedProfile = screen.selected?.profile,
                        statusMessage = screen.message,
                        storageMessage = screen.storageMessage,
                        loadingCatalog = screen.loadingCatalog,
                        canChangeCatalog = screen.canChangeCatalog,
                        vpnStatus = current.displayText(),
                        activeName = if (current.canDisconnect) screen.profiles
                            .firstOrNull { it.id == current.catalogId }?.let { catalogDisplayName(it, screen.profiles) }
                            ?: current.label else null,
                        phase = current.phase,
                        canDisconnect = current.canDisconnect,
                        traffic = traffic,
                        latencies = latencies,
                        measuring = measuring,
                        onRefreshLatency = { refresh++ },
                        bypassCount = bypassCount,
                        onOpenBypass = { showBypass = true },
                        onPickFile = { filePicker.launch("*/*") },
                        onPasteSubscription = ::pasteSubscription,
                        onRefreshSubscription = {
                            screen.refreshSubscription(::awaitBundlePassword, ::awaitHttpConsent)
                        },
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
                    if (showBypass) {
                        AppBypassSheet(installed, bypassSettings, bypass::update, onDismiss = { showBypass = false })
                    }
                    passwordPrompt?.let { prompt ->
                        BundlePasswordDialog(
                            retry = prompt.retry,
                            onCancel = { prompt.answer.complete(null) },
                            onSubmit = { if (!prompt.answer.complete(it)) it.fill('\u0000') }
                        )
                    }
                    confirmFileHttp?.let { answer ->
                        AlertDialog(
                            onDismissRequest = { answer.complete(false) },
                            title = { Text("Загрузка подписок по HTTP") },
                            text = { Text("Для загрузки подписки требуется незашифрованное HTTP-соединение.") },
                            confirmButton = {
                                TextButton(onClick = { answer.complete(true) }) { Text("Продолжить") }
                            },
                            dismissButton = {
                                TextButton(onClick = { answer.complete(false) }) { Text("Отмена") }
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

    private fun pasteSubscription() {
        val url = getSystemService(ClipboardManager::class.java)?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
        if (!isSubscriptionUrl(url) || FreeTurnLinkParser.isBareCall(url)) {
            screen.message = "Скопируйте ссылку подписки с HTTP или HTTPS и нажмите «Вставить»"
            return
        }
        screen.importSubscription(url, requestPassword = ::awaitBundlePassword, confirmHttp = ::awaitHttpConsent)
    }

    private fun handleExternalImport(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        vkAuth = false
        externalImports++
        when (val input = parseExternalImport(uri.toString())) {
            is ExternalImport.Subscription -> screen.importSubscription(input.url,
                requestPassword = ::awaitBundlePassword, confirmHttp = ::awaitHttpConsent)
            ExternalImport.Bundle -> loadProfilesFrom(uri, externalBundle = true)
            null -> screen.message = "Не удалось открыть ссылку или файл .otvpn"
        }
    }

    private fun loadProfilesFrom(uri: Uri, externalBundle: Boolean = false) {
        val resolver = applicationContext.contentResolver
        screen.import(
            bundleFile = {
                externalBundle || run {
                    val name = runCatching {
                        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        }
                    }.getOrNull() ?: uri.lastPathSegment
                    name?.endsWith(".otvpn", ignoreCase = true) == true
                }
            },
            requestPassword = ::awaitBundlePassword,
            confirmHttp = ::awaitHttpConsent
        ) {
            if (externalBundle && uri.scheme.equals("file", true)) openSharedBundle(uri)
            else resolver.openInputStream(uri)
        }
    }

    @Suppress("DEPRECATION")
    private fun openSharedBundle(uri: Uri): java.io.InputStream? {
        val path = uri.path ?: return null
        val file = File(path).canonicalFile
        val shared = Environment.getExternalStorageDirectory().canonicalFile.toPath()
        val relative = if (file.toPath().startsWith(shared)) shared.relativize(file.toPath()) else return null
        if (relative.getName(0).toString().equals("Android", ignoreCase = true) ||
            !file.name.endsWith(".otvpn", ignoreCase = true)
        ) return null
        return file.inputStream()
    }

    private suspend fun awaitBundlePassword(retry: Boolean): CharArray? {
        if (isDestroyed) return null
        val prompt = PasswordPrompt(retry, CompletableDeferred())
        passwordPrompt = prompt
        return try {
            prompt.answer.await()
        } finally {
            if (passwordPrompt === prompt) passwordPrompt = null
        }
    }

    private suspend fun awaitHttpConsent(): Boolean {
        if (isDestroyed) return false
        val answer = CompletableDeferred<Boolean>()
        confirmFileHttp = answer
        return try {
            answer.await()
        } finally {
            if (confirmFileHttp === answer) confirmFileHttp = null
        }
    }

    override fun onDestroy() {
        passwordPrompt?.answer?.complete(null)
        confirmFileHttp?.complete(false)
        super.onDestroy()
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
        requestNotifications(profile.copy(label = catalogDisplayName(entry, screen.profiles), catalogId = entry.id))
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun MainScreen(
    hasUpdate: Boolean,
    onOpenUpdates: () -> Unit,
    profiles: List<CatalogProfile>,
    selectedId: UUID?,
    selectedProfile: ServerProfile?,
    statusMessage: String,
    storageMessage: String?,
    loadingCatalog: Boolean,
    canChangeCatalog: Boolean,
    bypassCount: Int,
    onOpenBypass: () -> Unit,
    onPickFile: () -> Unit,
    onPasteSubscription: () -> Unit,
    onRefreshSubscription: () -> Unit,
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
    var selectingServer by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf<ProfileCategory?>(null) }
    var menuOpen by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background),
                actions = {
                    FilledTonalButton(
                        onClick = onOpenBypass,
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Обход", maxLines = 1)
                            Text("· $bypassCount", maxLines = 1)
                        }
                    }
                    Box {
                        IconButton(
                            onClick = { menuOpen = true },
                            modifier = Modifier.semantics {
                                contentDescription = if (hasUpdate) "Меню. Доступно обновление" else "Меню"
                            }
                        ) {
                            BadgedBox(badge = { if (hasUpdate) Badge() }) { Text("⋮", fontSize = 24.sp) }
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text("VK") }, onClick = {
                                menuOpen = false
                                onOpenVk()
                            })
                            DropdownMenuItem(
                                text = { Text("Обновления") },
                                trailingIcon = if (hasUpdate) { { Badge { Text("Новое") } } } else null,
                                onClick = {
                                    menuOpen = false
                                    onOpenUpdates()
                                }
                            )
                        }
                    }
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
                FlowRow(Modifier.fillMaxWidth()) {
                    TextButton(onClick = onPasteSubscription, enabled = canChangeCatalog && onCancelSubscription == null) {
                        Text("Вставить")
                    }
                    TextButton(onClick = onPickFile, enabled = canChangeCatalog) { Text("Загрузить файл") }
                    TextButton(
                        onClick = onRefreshSubscription,
                        enabled = canChangeCatalog && onCancelSubscription == null,
                        modifier = Modifier.semantics { contentDescription = "Обновить подписку" }
                    ) { Text("↻ Обновить") }
                }
                val catalogMessage = if (loadingCatalog) "Загрузка сохранённых профилей…" else statusMessage
                if (catalogMessage.isNotBlank()) {
                    Text(catalogMessage, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                storageMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
                if (onCancelSubscription != null) {
                    TextButton(onClick = onCancelSubscription) { Text("Отменить загрузку подписки") }
                }
                SelectedServerCard(
                    entry = current,
                    profiles = profiles,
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
