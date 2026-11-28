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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.onetapvpn.engine.AppVpnService
import com.onetapvpn.engine.AndroidFreeTurn
import com.onetapvpn.engine.displayText
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser

class MainActivity : ComponentActivity() {

    private val screen by lazy { ViewModelProvider(this)[ConnectionViewModel::class.java].screen }
    private val session by lazy { AppVpnService.states(applicationContext) }

    private var resumed by mutableStateOf(false)
    private var blockedCaptcha by mutableStateOf<Long?>(null)
    private class RelayDraftSelection(val profile: ServerProfile, val draft: FreeTurnImport.RelayDraft)
    private var relayDraft by mutableStateOf<RelayDraftSelection?>(null)

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? -> uri?.let { loadProfilesFrom(it) } }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        screen.consumePermission()?.let(::prepareVpn)
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val profile = screen.consumePermission() ?: return@registerForActivityResult
        if (result.resultCode == RESULT_OK) startVpn(profile)
        else screen.message = "Разрешение на VPN не получено"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readCaptchaAction(intent)
        setContent {
            val captcha by AndroidFreeTurn.captcha.state.collectAsState()
            val current by produceState(session.value, session) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    session.collect { value = it }
                }
            }
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(
                        profiles = screen.profiles,
                        selectedProfile = screen.selected,
                        statusMessage = screen.message,
                        vpnStatus = current.displayText(),
                        onDisconnect = current.attemptId?.takeIf { current.canDisconnect }?.let { id ->
                            { AppVpnService.stop(this, id) }
                        },
                        onPickFile = { filePicker.launch("text/plain") },
                        onSelectProfile = { screen.selected = it },
                        onConnectClick = { requestConnect() },
                        onOpenCaptcha = if (captcha?.id != null && captcha?.id == blockedCaptcha) {
                            { blockedCaptcha = null }
                        } else null
                    )
                    captcha?.takeIf { resumed && it.id != blockedCaptcha }?.let { request ->
                        FreeTurnCaptchaDialog(request) { AndroidFreeTurn.captcha.cancel(request.id) }
                    }
                    relayDraft?.takeIf { captcha == null }?.let { edit ->
                        FreeTurnRelayDialog(edit.draft, onDismiss = { relayDraft = null }) { ready ->
                            relayDraft = null
                            val previous = edit.profile
                            val completed = previous.copy(rawLink = ready.link, label = ready.profile.mode.label)
                            if (screen.replaceSelected(previous, completed)) requestNotifications(completed)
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
        if (screen.awaitingPermission) return
        val profile = screen.selected ?: run {
            Toast.makeText(this, "Выберите профиль", Toast.LENGTH_SHORT).show()
            return
        }

        if (profile.engine == Engine.FREETURN) {
            when (val imported = FreeTurnLinkParser.parse(profile.rawLink)) {
                is FreeTurnImport.RelayDraft -> {
                    relayDraft = RelayDraftSelection(profile, imported)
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
            if (screen.beginPermission(profile)) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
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
            if (screen.beginPermission(profile)) vpnPermissionLauncher.launch(prepareIntent)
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
fun MainScreen(
    profiles: List<ServerProfile>,
    selectedProfile: ServerProfile?,
    statusMessage: String,
    onPickFile: () -> Unit,
    onSelectProfile: (ServerProfile) -> Unit,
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

        OutlinedButton(onClick = onPickFile, modifier = Modifier.fillMaxWidth()) {
            Text("Загрузить файл со ссылками (.txt)")
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (profiles.isNotEmpty()) {
            Text("Выберите сервер:", fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.Start))
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(profiles) { profile ->
                    ProfileRow(
                        profile = profile,
                        isSelected = profile == selectedProfile,
                        onClick = { onSelectProfile(profile) }
                    )
                }
            }
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }

        vpnStatus?.let { Text(it) }
        Text(statusMessage, modifier = Modifier.padding(vertical = 12.dp))

        if (onDisconnect != null) OutlinedButton(onClick = onDisconnect) { Text("Отключить") }

        if (onOpenCaptcha != null) TextButton(onClick = onOpenCaptcha) { Text("Открыть ручную проверку") }

        Button(
            onClick = onConnectClick,
            enabled = selectedProfile != null,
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
fun ProfileRow(profile: ServerProfile, isSelected: Boolean, onClick: () -> Unit) {
    val bg = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
    Surface(color = bg, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), onClick = onClick) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(profile.label, fontWeight = FontWeight.Medium)
            Text(profile.engine.name, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
