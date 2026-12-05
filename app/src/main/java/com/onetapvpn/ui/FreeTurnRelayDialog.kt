package com.onetapvpn.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser

@Composable
internal fun FreeTurnRelayDialog(
    draft: FreeTurnImport.RelayDraft,
    onDismiss: () -> Unit,
    onComplete: (FreeTurnImport.Valid) -> Unit
) {
    var call by remember(draft) { mutableStateOf("") }
    var config by remember(draft) { mutableStateOf("") }
    var error by remember(draft) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Настройка подключения через VK") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (draft.needsCall) {
                    OutlinedTextField(call, { call = it }, label = { Text("Ссылка или код звонка ВК") }, singleLine = true)
                }
                if (draft.needsTunnel) {
                    OutlinedTextField(config, { config = it }, label = { Text("Конфигурация WG/AWG") }, maxLines = 8)
                }
                error?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = (!draft.needsCall || call.isNotBlank()) && (!draft.needsTunnel || config.isNotBlank()),
                onClick = {
                    when (val result = FreeTurnLinkParser.complete(draft, call, config)) {
                        is FreeTurnImport.Valid -> onComplete(result)
                        is FreeTurnImport.Invalid -> error = result.error.message
                        is FreeTurnImport.RelayDraft -> error = "Заполните недостающие поля."
                    }
                }
            ) { Text("Подключиться") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    )
}
