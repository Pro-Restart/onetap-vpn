package com.onetapvpn.ui

import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.onetapvpn.engine.FreeTurnCaptcha
import com.onetapvpn.engine.FreeTurnCaptchaUrl
import java.io.ByteArrayInputStream
import kotlinx.coroutines.delay

@Composable
internal fun FreeTurnCaptchaDialog(request: FreeTurnCaptcha.Request, cancel: () -> Unit) {
    key(request.id) {
        var loadFailed by remember { mutableStateOf(false) }
        val remaining by produceState(remainingSeconds(request), request.id) {
            while (value > 0) {
                delay(250)
                value = remainingSeconds(request)
            }
        }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text("Ручная проверка FreeTurn") },
            text = {
                Column {
                    Text("Осталось: ${remaining / 60}:${(remaining % 60).toString().padStart(2, '0')}")
                    if (loadFailed) Text("Не удалось загрузить страницу проверки.")
                    AndroidView(
                        factory = { context ->
                            WebView(context).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = false
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                settings.javaScriptCanOpenWindowsAutomatically = false
                                settings.setSupportMultipleWindows(false)
                                CookieManager.getInstance().setAcceptCookie(false)
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                                isSaveEnabled = false
                                webViewClient = LocalCaptchaClient { loadFailed = true }
                                if (FreeTurnCaptchaUrl.isLocal(request.url)) loadUrl(request.url)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(360.dp),
                        onReset = null,
                        onRelease = { view ->
                            view.stopLoading()
                            view.clearHistory()
                            view.removeAllViews()
                            view.destroy()
                        }
                    )
                }
            },
            confirmButton = { TextButton(onClick = cancel) { Text("Отменить подключение") } },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
        )
    }
}

private fun remainingSeconds(request: FreeTurnCaptcha.Request): Long =
    (request.deadlineMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0).let { (it + 999) / 1000 }

private class LocalCaptchaClient(private val onLoadFailure: () -> Unit) : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        !FreeTurnCaptchaUrl.isLocal(request.url.toString())

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        if (FreeTurnCaptchaUrl.isLocal(request.url.toString())) return null
        return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) onLoadFailure()
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
        if (request.isForMainFrame) onLoadFailure()
    }
}
