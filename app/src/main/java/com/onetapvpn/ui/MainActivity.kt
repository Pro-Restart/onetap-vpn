package com.onetapvpn.ui

import android.Manifest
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
import com.onetapvpn.engine.AndroidFreeTurn
import com.onetapvpn.engine.displayText
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser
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

    private val model by lazy { ViewModelProvider(this)[ConnectionViewModel::class.java] }
    private val screen get() = model.screen
    private val pendingVpn get() = model.vpnPermission
    private val session by lazy { AppVpnService.states(applicationContext) }

    private val updates by lazy { AppUpdates(applicationContext) }

    private var resumed by mutableStateOf(false)
    private var blockedCaptcha by mutableStateOf<Long?>(null)
    private class RelayDraftSelection(val entry: CatalogProfile, val draft: FreeTurnImport.RelayDraft)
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
        AppUpdateJob.schedule(applicationContext)
        readCaptchaAction(intent)
        setContent {
            val captcha by AndroidFreeTurn.captcha.state.collectAsState()
            val current by produceState(session.value, session) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    session.collect { value = it }
                }
            }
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
                        onDisconnect = current.attemptId?.takeIf { current.canDisconnect }?.let { id ->
                            { AppVpnService.stop(this, id) }
                        },
                        onPickFile = { filePicker.launch("text/plain") },
                        onPickSubscription = { subscriptionDialog = true },
                        onCancelSubscription = if (screen.loadingSubscription) screen::cancelSubscription else null,
                        onSelectProfile = screen::select,
                        onClearCatalog = if (screen.canClearCatalog) {
                            {
                                relayDraft = null
                                screen.clearCatalog()
                            }
                        } else null,
                        onConnectClick = { requestConnect() },
                        onOpenCaptcha = if (captcha?.id != null && captcha?.id == blockedCaptcha) {
                            { blockedCaptcha = null }
                        } else null
                    )
                    if (subscriptionDialog) {
                        SubscriptionDialog(onDismiss = { subscriptionDialog = false }) { url, cleartext ->
                            subscriptionDialog = false
                            screen.importSubscription(url, cleartext)
                        }
                    }
                    captcha?.takeIf { resumed && it.id != blockedCaptcha }?.let { request ->
                        FreeTurnCaptchaDialog(request) { AndroidFreeTurn.captcha.cancel(request.id) }
                    }
                    relayDraft?.takeIf { captcha == null }?.let { edit ->
                        FreeTurnRelayDialog(edit.draft, onDismiss = { relayDraft = null }) { ready ->
                            relayDraft = null
                            val completed = edit.entry.profile.copy(rawLink = ready.link, label = ready.profile.mode.label)
                            if (screen.replaceSelected(edit.entry, completed)) requestNotifications(completed)
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readCaptchaAction(intent)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        AndroidFreeTurn.activityVisible.value = true
    }

    override fun onPause() {
        resumed = false
        AndroidFreeTurn.activityVisible.value = false
        super.onPause()
    }

    private fun readCaptchaAction(intent: Intent?) {
        val request = AndroidFreeTurn.captcha.state.value
        blockedCaptcha = request?.id?.takeIf {
            intent?.action == AppVpnService.ACTION_CAPTCHA && intent.getLongExtra(AppVpnService.EXTRA_CAPTCHA_ID, -1L) != it
        }
    }

    private fun loadProfilesFrom(uri: Uri) {
        val resolver = applicationContext.contentResolver
        screen.import { resolver.openInputStream(uri) }
    }

    private fun requestConnect() {
        if (pendingVpn.awaitingPermission || !screen.canChangeCatalog) return
        val entry = screen.selected ?: run {
            Toast.makeText(this, "Выберите профиль", Toast.LENGTH_SHORT).show()
            return
        }
        val profile = entry.profile

        if (profile.engine == Engine.FREETURN) {
            when (val imported = FreeTurnLinkParser.parse(profile.rawLink)) {
                is FreeTurnImport.RelayDraft -> {
                    relayDraft = RelayDraftSelection(entry, imported)
                    return
                }
                is FreeTurnImport.Invalid -> {
                    screen.message = imported.error.message
                    return
                }
                is FreeTurnImport.Valid -> Unit
            }
        }
        requestNotifications(profile)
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
    onOpenCaptcha: (() -> Unit)? = null,
    vpnStatus: String? = null,
    onDisconnect: (() -> Unit)? = null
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
            Text("Выберите сервер:", fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.Start))
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(profiles, key = { it.id.toString() }) { entry ->
                    ProfileRow(
                        profile = entry.profile,
                        isSelected = entry.id == selectedId,
                        enabled = canChangeCatalog,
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

        if (onDisconnect != null) OutlinedButton(onClick = onDisconnect) { Text("Отключить") }

        if (onOpenCaptcha != null) TextButton(onClick = onOpenCaptcha) { Text("Открыть ручную проверку") }

        Button(
            onClick = onConnectClick,
            enabled = selectedProfile != null && canChangeCatalog,
            modifier = Modifier.fillMaxWidth().height(64.dp)
        ) {
            Text(
                text = selectedProfile?.let { "Подключиться (${it.engine})" } ?: "Подключиться",
                fontSize = 18.sp
            )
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
private fun ProfileRow(profile: ServerProfile, isSelected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val bg = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
    Surface(color = bg, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), enabled = enabled, onClick = onClick) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(profile.label, fontWeight = FontWeight.Medium)
            Text(profile.engine.name, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
