package com.onetapvpn.ui

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.onetapvpn.engine.FreeTurnCaptcha
import com.onetapvpn.engine.FreeTurnCaptchaUrl
import java.io.ByteArrayInputStream

@Composable
internal fun FreeTurnCaptchaDialog(request: FreeTurnCaptcha.Request, cancel: () -> Unit) {
    key(request.id) {
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text("Ручная проверка FreeTurn") },
            text = {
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
                            webViewClient = LocalCaptchaClient()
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
            },
            confirmButton = { TextButton(onClick = cancel) { Text("Отменить подключение") } },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
        )
    }
}

private class LocalCaptchaClient : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        !FreeTurnCaptchaUrl.isLocal(request.url.toString())

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        if (FreeTurnCaptchaUrl.isLocal(request.url.toString())) return null
        return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
    }
}
