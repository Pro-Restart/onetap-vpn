package com.onetapvpn.ui

import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import com.onetapvpn.engine.FreeTurnVkSession
import java.net.URI

private const val vkLogin = "https://id.vk.ru/account/"
private val vkCookieHosts = listOf(
    "vk.com", "m.vk.com", "id.vk.com", "vk.ru", "m.vk.ru", "id.vk.ru",
    "login.vk.com", "login.vk.ru", "oauth.vk.com"
)
private val vkLoginHosts = (vkCookieHosts + listOf("id.vk.ru", "id.vk.com", "vk.id", "www.vk.com")).toSet()

internal fun allowedVkLogin(url: String): Boolean = runCatching {
    val uri = URI(url)
    uri.scheme == "https" && uri.host?.lowercase() in vkLoginHosts &&
        uri.userInfo == null && uri.port in listOf(-1, 443)
}.getOrDefault(false)

@Composable
internal fun FreeTurnVkDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val jar = remember { CookieManager.getInstance() }
    var web by remember { mutableStateOf(false) }
    var view by remember { mutableStateOf<WebView?>(null) }
    var input by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var trustedPage by remember { mutableStateOf(false) }

    fun clearBrowser(done: () -> Unit) {
        view?.stopLoading()
        view?.clearCache(true)
        view?.clearFormData()
        WebStorage.getInstance().deleteAllData()
        clearing = true
        jar.removeAllCookies {
            jar.flush()
            clearing = false
            done()
        }
    }

    fun finish() {
        input = ""
        clearBrowser(onDismiss)
    }

    fun save() {
        val data = if (web) {
            jar.flush()
            val cookies = vkCookieHosts.mapNotNull { jar.getCookie("https://$it/") }
            FreeTurnVkSession.merge(cookies, view?.settings?.userAgentString.orEmpty())
        } else FreeTurnVkSession.parse(input)
        input = ""
        message = when {
            data == null -> if (web) "Завершите вход в VK и повторите сохранение" else
                "Сессия VK не найдена или имеет неверный формат"
            !FreeTurnVkSession.save(context, data) -> "Не удалось сохранить сессию. Отключите FreeTurn и повторите."
            else -> { finish(); null }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            view?.destroy()
            WebStorage.getInstance().deleteAllData()
            jar.removeAllCookies { jar.flush() }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!clearing) finish() },
        properties = DialogProperties(
            dismissOnBackPress = !web,
            dismissOnClickOutside = !web,
            securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn
        ),
        title = {
            Column {
                Text("Сессия VK для FreeTurn")
                if (web) TextButton(enabled = !clearing && trustedPage, onClick = ::save) {
                    Text("Сохранить сессию")
                }
            }
        },
        text = {
            Column {
                if (web) {
                    AndroidView(
                        modifier = Modifier.height(380.dp),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                view = this
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                jar.setAcceptThirdPartyCookies(this, true)
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                                        !allowedVkLogin(request.url.toString())

                                    override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                        trustedPage = false
                                        if (!allowedVkLogin(url)) view.stopLoading()
                                    }

                                    override fun onPageFinished(view: WebView, url: String) {
                                        trustedPage = allowedVkLogin(url)
                                    }

                                    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                                        trustedPage = false
                                        handler.cancel()
                                        message = "Ошибка проверки сертификата VK"
                                    }
                                }
                                loadUrl(vkLogin)
                            }
                        }
                    )
                } else {
                    TextButton(enabled = !clearing, onClick = { clearBrowser { web = true } }) { Text("Войти в VK") }
                    OutlinedTextField(
                        value = input,
                        onValueChange = { if (it.length <= 16_384) input = it },
                        label = { Text("Импорт cookies") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                }
                message?.let { Text(it) }
            }
        },
        confirmButton = {
            if (!web) TextButton(enabled = !clearing, onClick = ::save) { Text("Сохранить сессию") }
        },
        dismissButton = {
            TextButton(enabled = !clearing, onClick = {
                input = ""
                if (FreeTurnVkSession.clear(context)) finish()
                else message = "Отключите FreeTurn и повторите сброс сессии"
            }) { Text("Очистить сессию") }
            TextButton(enabled = !clearing, onClick = ::finish) { Text("Закрыть") }
        }
    )
}
