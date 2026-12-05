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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.URI

private const val vkLogin = "https://id.vk.ru/account/"
private const val vkMobile = "https://m.vk.com/"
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
    if (!opened) view.loadUrl(fallback ?: vkMobile)
}

private fun diagnosticHost(url: String): String =
    android.net.Uri.parse(url).host?.lowercase()?.takeIf { it in vkLoginHosts } ?: "<other>"

internal class VkAutoPickup {
    private var lastCandidate: String? = null

    fun shouldVerify(url: String?, cookies: String): Boolean {
        if (url == null || !allowedVkLogin(url)) return false
        val path = URI(url).path.orEmpty().lowercase()
        if (listOf("/auth", "/login", "/restore", "/register", "/oauth").any(path::startsWith)) return false
        val host = URI(url).host.lowercase()
        if (host !in setOf("vk.com", "m.vk.com", "vk.ru", "m.vk.ru", "id.vk.ru", "id.vk.com")) return false
        if (lastCandidate == cookies) return false
        lastCandidate = cookies
        return true
    }

    fun reset() { lastCandidate = null }
}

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
    var manual by remember { mutableStateOf(false) }
    var stored by remember { mutableStateOf(FreeTurnVkSession.read(context)) }
    val autoPickup = remember { VkAutoPickup() }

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

    fun logout(switchAccount: Boolean = false) {
        input = ""
        if (FreeTurnVkSession.clear(context)) {
            stored = null
            autoPickup.reset()
            trustedPage = false
            pageError = null
            message = null
            clearBrowser {
                web = switchAccount
                manual = false
                if (!switchAccount) onDismiss()
            }
        } else message = "Отключите VPN и повторите сброс сессии"
    }

    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var committing by remember { mutableStateOf(false) }
    var verificationJob by remember { mutableStateOf<Job?>(null) }
    fun save(automatic: Boolean = false, page: String? = null) {
        if (saving || clearing) return
        val data = if (web) {
            if (automatic && (page == null || !allowedVkLogin(page))) return
            jar.flush()
            val cookies = vkCookieHosts.mapNotNull { jar.getCookie("https://$it/") }
            FreeTurnVkSession.merge(cookies, view?.settings?.userAgentString.orEmpty())
        } else FreeTurnVkSession.parse(input)?.let {
            if (it.userAgent.isNotBlank()) it
            else FreeTurnVkSession.Session(it.cookies, WebSettings.getDefaultUserAgent(context))
        }
        if (!automatic) input = ""
        if (data == null) {
            if (!automatic) message = "Завершите вход в VK или проверьте формат cookies"
            return
        }
        if (automatic && !autoPickup.shouldVerify(page, data.cookies)) return
        saving = true
        message = "Проверяем вход в VK…"
        verificationJob = scope.launch {
            try {
                val verified = withContext(Dispatchers.IO) { VkSessionVerification.verify(data) }
                if (verified == null) {
                    message = if (automatic) null else "VK не подтвердил вход. Войдите заново и повторите сохранение."
                } else {
                    committing = true
                    if (withContext(Dispatchers.IO) {
                        ensureActive()
                        FreeTurnVkSession.save(context, verified)
                    }) {
                        stored = verified
                        view?.stopLoading()
                        web = false
                        manual = false
                        message = null
                    } else {
                        stored = FreeTurnVkSession.read(context)
                        message = "Не удалось сохранить сессию VK. Если туннель активен, отключите его и повторите."
                    }
                }
            } catch (_: IOException) {
                message = if (automatic) null else "Не удалось проверить вход в VK. Проверьте подключение к сети."
            } finally {
                committing = false
                saving = false
            }
        }
    }

    fun cancelWeb() {
        if (clearing || committing) return
        verificationJob?.cancel()
        view?.stopLoading()
        web = false
        message = null
    }

    fun checkPage(browser: WebView, page: String?) {
        if (view === browser && web && pageError == null) save(automatic = true, page = page)
    }

    DisposableEffect(Unit) {
        onDispose {
            jar.flush()
        }
    }

    if (web) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    view?.let { checkPage(it, it.url) }
                    delay(1_000)
                }
            }
        }
        BackHandler(onBack = ::cancelWeb)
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
                    TextButton(enabled = !clearing && !saving && trustedPage && pageError == null, onClick = { save() }) {
                        Text("Сохранить сессию")
                    }
                    TextButton(enabled = !clearing && !committing, onClick = ::cancelWeb) { Text("Закрыть") }
                }
                TextButton(enabled = !clearing && !saving, onClick = { logout() }) { Text("Выйти из аккаунта ВК") }
                TextButton(enabled = !clearing && !saving, onClick = { view?.loadUrl(vkMobile) }) {
                    Text("Открыть мобильный VK")
                }
                message?.let { Text(it) }
                pageError?.let {
                    Text(it)
                    TextButton(onClick = {
                        pageError = null
                        val browser = view
                        if (browser?.url?.let(::allowedVkLogin) == true) browser.reload()
                        else browser?.loadUrl(vkMobile)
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
                                    checkPage(view, url)
                                }

                                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                                    checkPage(view, url)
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
        title = { Text("Сессия VK") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val account = stored?.account
                if (stored != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        color = PanelInset,
                        border = BorderStroke(1.dp, PanelEdge)
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            val name = account?.name.orEmpty()
                            val username = account?.username.orEmpty()
                            val initials = name.split(' ').filter(String::isNotEmpty).take(2)
                                .map { it.first().uppercaseChar() }.joinToString("")
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    modifier = Modifier.size(44.dp),
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(initials.ifBlank { "VK" }, style = MaterialTheme.typography.titleMedium)
                                    }
                                }
                                Column {
                                    Text(name.ifBlank { "Аккаунт VK" }, style = MaterialTheme.typography.titleMedium)
                                    if (username.isNotBlank()) Text("@$username", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                StatusDot(StatusGreen)
                                Text("Сессия активна", color = StatusGreen, style = MaterialTheme.typography.labelLarge)
                            }
                            Text("Веб-сессия VK используется для подключения через звонок. Данные хранятся на этом устройстве.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    FilledTonalButton(
                        enabled = !clearing && !saving, onClick = { logout(switchAccount = true) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Сменить аккаунт")
                    }
                } else {
                    Text("Вход не выполнен")
                    Button(enabled = !clearing && !saving, onClick = {
                        autoPickup.reset()
                        pageError = null
                        message = null
                        web = true
                    }) { Text("Войти через VK") }
                }
                OutlinedButton(
                    enabled = !clearing && !saving, onClick = { manual = true }, modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Ввести cookies вручную")
                }
                if (manual) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { if (it.length <= 16_384) input = it },
                        label = { Text("Импорт cookies") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                    TextButton(enabled = !clearing && !saving, onClick = { save() }) { Text("Сохранить сессию") }
                }
                if (stored != null) {
                    TextButton(enabled = !clearing && !saving, onClick = { logout() }) { Text("Выйти из аккаунта") }
                }
                message?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(enabled = !clearing && !saving, onClick = ::finish) { Text("Закрыть") }
        }
    )
}
