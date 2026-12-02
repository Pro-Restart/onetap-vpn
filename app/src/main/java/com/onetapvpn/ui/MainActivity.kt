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
import androidx.lifecycle.lifecycleScope
import com.onetapvpn.engine.AppVpnService
import com.onetapvpn.engine.AndroidFreeTurn
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.LinkParser
import com.onetapvpn.parser.MihomoProfiles
import com.onetapvpn.parser.MihomoSubscription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var profilesState = mutableStateOf<List<ServerProfile>>(emptyList())
    private var selectedProfileState = mutableStateOf<ServerProfile?>(null)
    private var statusMessageState = mutableStateOf("Импортируйте файл или подписку")
    private var importJob: Job? = null

    private var pendingProfile: ServerProfile? = null
    private var resumed by mutableStateOf(false)
    private var blockedCaptcha by mutableStateOf<Long?>(null)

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
            var subscriptionDialog by remember { mutableStateOf(false) }
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(
                        profiles = profilesState.value,
                        selectedProfile = selectedProfileState.value,
                        statusMessage = freeTurnError?.takeIf { selectedProfileState.value?.engine == Engine.FREETURN }
                            ?: statusMessageState.value,
                        onPickFile = { filePicker.launch("*/*") },
                        onImportSubscription = { subscriptionDialog = true },
                        onSelectProfile = { selectedProfileState.value = it },
                        onConnectClick = { requestConnect() },
                        onOpenCaptcha = if (captcha?.id != null && captcha?.id == blockedCaptcha) {
                            { blockedCaptcha = null }
                        } else null
                    )
                    if (subscriptionDialog) {
                        var url by remember { mutableStateOf("") }
                        AlertDialog(
                            onDismissRequest = { subscriptionDialog = false },
                            title = { Text("Подписка Clash/Mihomo") },
                            text = {
                                OutlinedTextField(
                                    value = url,
                                    onValueChange = { url = it },
                                    label = { Text("URL подписки HTTPS") },
                                    singleLine = true,
                                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation()
                                )
                            },
                            confirmButton = {
                                TextButton(enabled = url.isNotBlank(), onClick = {
                                    subscriptionDialog = false
                                    loadSubscription(url)
                                }) { Text("Импортировать") }
                            },
                            dismissButton = { TextButton(onClick = { subscriptionDialog = false }) { Text("Отмена") } }
                        )
                    }
                    captcha?.takeIf { resumed && it.id != blockedCaptcha }?.let { request ->
                        FreeTurnCaptchaDialog(request) { AndroidFreeTurn.captcha.cancel(request.id) }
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

    private fun loadProfilesFrom(uri: Uri) = importProfiles("Не удалось прочитать файл") {
        val content = requireNotNull(contentResolver.openInputStream(uri)).use(MihomoSubscription::readText)
        LinkParser.parseWithReport(content)
    }

    private fun loadSubscription(url: String) = importProfiles("Не удалось импортировать подписку Mihomo") {
        val result = requireNotNull(MihomoProfiles.subscription(MihomoSubscription.download(url)))
        LinkParser.ImportReport(result.proxies, emptyList(), result.rejected)
    }

    private fun importProfiles(errorMessage: String, load: () -> LinkParser.ImportReport) {
        importJob?.cancel()
        AndroidFreeTurn.userError.value = null
        statusMessageState.value = "Импорт…"
        importJob = lifecycleScope.launch {
            try {
                val report = withContext(Dispatchers.IO) { load() }
                val parsed = report.profiles
                profilesState.value = parsed
                selectedProfileState.value = parsed.firstOrNull()
                val count = if (parsed.isEmpty()) "Профили не распознаны" else "Распознано профилей: ${parsed.size}"
                val errors = report.freeTurnErrors.groupingBy { it }.eachCount()
                    .entries.map { "${it.key.message} (${it.value})" }
                val mihomo = if (report.mihomoRejected > 0) listOf(
                    "Пропущено повреждённых или неподдерживаемых прокси: ${report.mihomoRejected}"
                ) else emptyList()
                statusMessageState.value = (listOf(count) + errors + mihomo).joinToString("\n")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                statusMessageState.value = errorMessage
            }
        }
    }

    private fun requestConnect() {
        val profile = selectedProfileState.value ?: run {
            Toast.makeText(this, "Выберите профиль", Toast.LENGTH_SHORT).show()
            return
        }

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
            statusMessageState.value = "Запуск подключения через ${profile.engine.displayName}…"
        } catch (e: Exception) {
            if (profile.engine != Engine.FREETURN && profile.engine != Engine.MIHOMO) throw e
            statusMessageState.value = "Не удалось запустить подключение ${profile.engine.displayName}."
        }
    }
}

@Composable
fun MainScreen(
    profiles: List<ServerProfile>,
    selectedProfile: ServerProfile?,
    statusMessage: String,
    onPickFile: () -> Unit,
    onImportSubscription: () -> Unit,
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
            Text("Импорт файла (.txt, .yaml)")
        }

        OutlinedButton(onClick = onImportSubscription, modifier = Modifier.fillMaxWidth()) {
            Text("Импорт HTTPS-подписки")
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
                text = selectedProfile?.let { "Подключиться (${it.engine.displayName})" } ?: "Подключиться",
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
            Text(profile.engine.displayName, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val Engine.displayName: String
    get() = if (this == Engine.MIHOMO) "Mihomo" else name
