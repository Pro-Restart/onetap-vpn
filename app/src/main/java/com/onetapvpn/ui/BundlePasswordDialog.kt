package com.onetapvpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.onetapvpn.parser.BundleDecryptor

@Composable
internal fun BundlePasswordDialog(retry: Boolean, onCancel: () -> Unit, onSubmit: (CharArray) -> Unit) {
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Пароль файла .otvpn") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (retry) Text("Неверный пароль или файл повреждён.")
                OutlinedTextField(
                    value = password,
                    onValueChange = { if (it.length <= BundleDecryptor.MAX_PASSWORD_LENGTH) password = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Пароль") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                )
            }
        },
        confirmButton = {
            TextButton(enabled = password.isNotEmpty(), onClick = {
                val entered = password.toCharArray()
                password = ""
                onSubmit(entered)
            }) { Text("Открыть файл") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Отмена") } }
    )
}
