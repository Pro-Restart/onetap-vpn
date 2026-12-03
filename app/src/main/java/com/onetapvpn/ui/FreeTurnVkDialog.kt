package com.onetapvpn.ui

import android.net.http.SslError
import android.content.Intent
import android.util.Log
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.onetapvpn.BuildConfig
import com.onetapvpn.engine.FreeTurnVkSession
import com.onetapvpn.engine.VkSessionVerification
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.URI

private const val vkLogin = "https://m.vk.com/"
private const val vkPackage = "com.vkontakte.android"
private val vkAppSchemes = setOf("vk", "vkauthorize")
private val vkCookieHosts = listOf(
    "vk.com", "m.vk.com", "id.vk.com", "vk.ru", "m.vk.ru", "id.vk.ru",
    "login.vk.com", "login.vk.ru", "oauth.vk.com"
)
// CookieManager matches Domain=.vk.com and Domain=.vk.ru on their canonical HTTPS hosts.
private val vkLoginHosts = (vkCookieHosts + listOf("id.vk.ru", "id.vk.com", "vk.id", "www.vk.com")).toSet()

internal fun allowedVkLogin(url: String): Boolean = runCatching {
    val uri = URI(url)
    uri.scheme == "https" && uri.host?.lowercase() in vkLoginHosts &&
        uri.userInfo == null && uri.port in listOf(-1, 443)
}.getOrDefault(false)

private const val vkAuthTag = "VkAuthWebView"

internal fun vkBrowserUserAgent(default: String): String =
    default.replace("; wv", "").replace(Regex(""" Version/4\.0(?= |$)"""), "")

internal fun isVkAppLink(scheme: String?, packageName: String?): Boolean =
    scheme?.lowercase() in vkAppSchemes && (packageName == null || packageName == vkPackage)

private fun openVkApp(view: WebView, request: WebResourceRequest) {
    val parsed = if (request.url.scheme.equals("intent", true)) {
        runCatching { Intent.parseUri(request.url.toString(), Intent.URI_INTENT_SCHEME) }.getOrNull()
    } else Intent(Intent.ACTION_VIEW, request.url)
    val fallback = parsed?.getStringExtra("browser_fallback_url")?.takeIf(::allowedVkLogin)
    val data = parsed?.data
    val opened = data != null && isVkAppLink(data.scheme, parsed.`package`) &&
        parsed.component?.packageName.let { it == null || it == vkPackage } &&
        runCatching {
            view.context.startActivity(Intent(Intent.ACTION_VIEW, data)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .setPackage(vkPackage))
        }.isSuccess
    if (!opened) view.loadUrl(fallback ?: vkLogin)
}

private fun diagnosticHost(url: String): String =
    android.net.Uri.parse(url).host?.lowercase()?.takeIf { it in vkLoginHosts } ?: "<other>"

@Composable
internal fun FreeTurnVkDialog(activityWindow: Window, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val jar = remember { CookieManager.getInstance() }
    var web by remember { mutableStateOf(false) }
    var view by remember { mutableStateOf<WebView?>(null) }
    var input by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var trustedPage by remember { mutableStateOf(false) }
    var pageError by remember { mutableStateOf<String?>(null) }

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
        view?.stopLoading()
        jar.flush()
        onDismiss()
    }

    fun logout() {
        input = ""
        if (FreeTurnVkSession.clear(context)) clearBrowser(onDismiss)
        else message = "Отключите FreeTurn и повторите сброс сессии"
    }

    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var signedIn by remember { mutableStateOf(FreeTurnVkSession.available(context)) }

    fun save() {
        if (saving || clearing) return
        val data = if (web) {
            jar.flush()
            val cookies = vkCookieHosts.mapNotNull { jar.getCookie("https://$it/") }
            FreeTurnVkSession.merge(cookies, view?.settings?.userAgentString.orEmpty())
        } else FreeTurnVkSession.parse(input)
        input = ""
        if (data == null) {
            message = "Завершите вход в VK или проверьте формат cookies"
            return
        }
        saving = true
        message = "Проверяем вход в VK…"
        scope.launch {
            try {
                val verified = withContext(Dispatchers.IO) { VkSessionVerification.verify(data) }
                if (verified == null) {
                    message = "VK не подтвердил вход. Войдите заново и повторите сохранение."
                } else if (withContext(Dispatchers.IO) { FreeTurnVkSession.save(context, verified) }) {
                    signedIn = true
                    view?.stopLoading()
                    web = false
                    message = null
                } else {
                    signedIn = FreeTurnVkSession.available(context)
                    message = "FreeTurn не принял сессию. Если туннель активен, отключите его и повторите."
                }
            } catch (_: IOException) {
                message = "Не удалось проверить вход в VK. Проверьте подключение к сети."
            } finally {
                saving = false
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            jar.flush()
        }
    }

    if (web) {
        BackHandler { if (!clearing && !saving) finish() }
        DisposableEffect(activityWindow) {
            val secure = WindowManager.LayoutParams.FLAG_SECURE
            val wasSecure = activityWindow.attributes.flags and secure != 0
            if (!BuildConfig.DEBUG) activityWindow.addFlags(secure)
            onDispose {
                if (!BuildConfig.DEBUG && !wasSecure) activityWindow.clearFlags(secure)
            }
        }
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row {
                    TextButton(enabled = !clearing && !saving && trustedPage && pageError == null, onClick = ::save) {
                        Text("Сохранить сессию")
                    }
                    TextButton(enabled = !clearing && !saving, onClick = ::finish) { Text("Закрыть") }
                }
                TextButton(enabled = !clearing && !saving, onClick = ::logout) { Text("Выйти из аккаунта ВК") }
                TextButton(enabled = !clearing && !saving, onClick = { view?.loadUrl(vkLogin) }) {
                    Text("Открыть мобильный VK")
                }
                message?.let { Text(it) }
                pageError?.let {
                    Text(it)
                    TextButton(onClick = {
                        pageError = null
                        val browser = view
                        if (browser?.url?.let(::allowedVkLogin) == true) browser.reload()
                        else browser?.loadUrl(vkLogin)
                    }) { Text("Повторить") }
                }
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxSize(),
                    onReset = null,
                    onRelease = { browser ->
                        browser.stopLoading()
                        browser.destroy()
                        if (view === browser) view = null
                    },
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            setBackgroundColor(android.graphics.Color.WHITE)
                            view = this
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.databaseEnabled = true
                            settings.loadsImagesAutomatically = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.javaScriptCanOpenWindowsAutomatically = true
                            settings.setSupportMultipleWindows(false)
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            settings.userAgentString = vkBrowserUserAgent(settings.userAgentString)
                            jar.setAcceptCookie(true)
                            jar.setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                private var mainDocument: String? = null

                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val scheme = request.url.scheme?.lowercase()
                                    if (scheme == "http" || scheme == "https") return false
                                    if (scheme == "intent" || scheme in vkAppSchemes) {
                                        if (request.isForMainFrame && request.hasGesture() &&
                                            view.url?.let(::allowedVkLogin) == true) {
                                            openVkApp(view, request)
                                        }
                                    }
                                    return request.url.toString() != "about:blank"
                                }

                                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                    mainDocument = url.substringBefore('#')
                                    trustedPage = false
                                    pageError = null
                                    Log.d(vkAuthTag, "pageStarted host=${diagnosticHost(url)}")
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    trustedPage = pageError == null && allowedVkLogin(url)
                                    Log.d(vkAuthTag, "pageFinished host=${diagnosticHost(url)}")
                                }

                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (!request.isForMainFrame) return
                                    Log.d(vkAuthTag, "loadError code=${error.errorCode}")
                                    pageError = "Не удалось загрузить страницу входа VK"
                                }

                                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                    if (!request.isForMainFrame) return
                                    Log.d(vkAuthTag, "httpError code=${response.statusCode}")
                                    pageError = "Сервер входа VK вернул ошибку"
                                }

                                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                                    handler.cancel()
                                    // This callback has no request or main-frame flag.
                                    // Reject the resource and show a page error only for the document.
                                    if (error.url?.substringBefore('#') == mainDocument) {
                                        trustedPage = false
                                        pageError = "Ошибка проверки сертификата VK"
                                    }
                                }
                            }
                            loadUrl(vkLogin)
                        }
                    }
                )
            }
        }
        return
    }

    AlertDialog(
        onDismissRequest = { if (!clearing && !saving) finish() },
        properties = DialogProperties(securePolicy = if (BuildConfig.DEBUG) SecureFlagPolicy.SecureOff else SecureFlagPolicy.SecureOn),
        title = {
            Column {
                Text("Сессия VK для FreeTurn")
                if (signedIn) Text("Выполнен вход в VK", color = Color(0xFF288448))
                else Text("Вход не выполнен")
            }
        },
        text = {
            Column {
                TextButton(enabled = !clearing && !saving, onClick = { web = true }) { Text("Войти в VK") }
                OutlinedTextField(
                    value = input,
                    onValueChange = { if (it.length <= 16_384) input = it },
                    label = { Text("Импорт cookies") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true
                )
                message?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(enabled = !clearing && !saving, onClick = ::save) { Text("Сохранить сессию") }
        },
        dismissButton = {
            TextButton(enabled = !clearing && !saving, onClick = ::logout) { Text("Очистить сессию") }
            TextButton(enabled = !clearing && !saving, onClick = ::finish) { Text("Закрыть") }
        }
    )
}
