package com.onetapvpn.ui

import android.content.Intent
import android.net.VpnService
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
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
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.LinkParser

class MainActivity : ComponentActivity() {

    private var profilesState = mutableStateOf<List<ServerProfile>>(emptyList())
    private var selectedProfileState = mutableStateOf<ServerProfile?>(null)
    private var statusMessageState = mutableStateOf("Загрузите файл со ссылками")

    private var pendingProfile: ServerProfile? = null
    private var resumed by mutableStateOf(false)
    private var blockedCaptcha by mutableStateOf<Long?>(null)
    private class RelayDraftSelection(val profile: ServerProfile, val draft: FreeTurnImport.RelayDraft)
    private var relayDraft by mutableStateOf<RelayDraftSelection?>(null)

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? -> uri?.let { loadProfilesFrom(it) } }

    // Системный запрос разрешения на создание VPN-интерфейса.
    // БЕЗ этого шага VpnService.Builder().establish() всегда будет падать —
    // именно это было незаметно пропущено раньше (permission на СЕРВИС и
    // permission на VPN-туннель — разные вещи: BIND_VPN_SERVICE защищает
    // сервис, а VpnService.prepare()/этот launcher — это согласие пользователя
    // на сам перехват трафика).
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            pendingProfile?.let { startVpn(it) }
        } else {
            statusMessageState.value = "Разрешение на VPN не получено"
        }
        pendingProfile = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readCaptchaAction(intent)
        setContent {
            val captcha by AndroidFreeTurn.captcha.state.collectAsState()
            val freeTurnError by AndroidFreeTurn.userError.collectAsState()
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(
                        profiles = profilesState.value,
                        selectedProfile = selectedProfileState.value,
                        statusMessage = freeTurnError?.takeIf { selectedProfileState.value?.engine == Engine.FREETURN }
                            ?: statusMessageState.value,
                        onPickFile = { filePicker.launch("text/plain") },
                        onSelectProfile = { selectedProfileState.value = it },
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
                            if (selectedProfileState.value !== previous) return@FreeTurnRelayDialog
                            val completed = previous.copy(rawLink = ready.link, label = ready.profile.mode.label)
                            profilesState.value = profilesState.value.map { if (it === previous) completed else it }
                            selectedProfileState.value = completed
                            prepareVpn(completed)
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
        AndroidFreeTurn.userError.value = null
        try {
            val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: run { statusMessageState.value = "Не удалось прочитать файл"; return }

            val report = LinkParser.parseWithReport(content)
            val parsed = report.profiles
            profilesState.value = parsed
            selectedProfileState.value = parsed.firstOrNull()
            val count = if (parsed.isEmpty()) "Ни одна ссылка не распознана" else "Распознано профилей: ${parsed.size}"
            val errors = report.freeTurnErrors.groupingBy { it }.eachCount()
                .entries.joinToString("\n") { "${it.key.message} (${it.value})" }
            statusMessageState.value = listOf(count, errors).filter { it.isNotEmpty() }.joinToString("\n")
        } catch (_: Exception) {
            statusMessageState.value = "Не удалось прочитать файл"
        }
    }

    private fun requestConnect() {
        val profile = selectedProfileState.value ?: run {
            Toast.makeText(this, "Выберите профиль", Toast.LENGTH_SHORT).show()
            return
        }

        if (profile.engine == Engine.FREETURN) {
            AndroidFreeTurn.userError.value = null
            when (val imported = FreeTurnLinkParser.parse(profile.rawLink)) {
                is FreeTurnImport.RelayDraft -> {
                    relayDraft = RelayDraftSelection(profile, imported)
                    return
                }
                is FreeTurnImport.Invalid -> {
                    statusMessageState.value = imported.error.message
                    return
                }
                is FreeTurnImport.Valid -> Unit
            }
        }
        prepareVpn(profile)
    }

    private fun prepareVpn(profile: ServerProfile) {
        // Обязательный системный шаг: VpnService.prepare() возвращает Intent,
        // только если разрешение ещё не выдано этому приложению — если null,
        // можно стартовать сразу.
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            pendingProfile = profile
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startVpn(profile)
        }
    }

    private fun startVpn(profile: ServerProfile) {
        try {
            AndroidFreeTurn.userError.value = null
            AppVpnService.start(this, profile)
            statusMessageState.value = "Запуск подключения через ${profile.engine}…"
        } catch (e: Exception) {
            if (profile.engine != Engine.FREETURN) throw e
            statusMessageState.value = "Не удалось запустить подключение FreeTurn."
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
    onOpenCaptcha: (() -> Unit)? = null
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

        Text(statusMessage, modifier = Modifier.padding(vertical = 12.dp))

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
