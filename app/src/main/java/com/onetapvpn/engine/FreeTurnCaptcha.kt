package com.onetapvpn.engine

import java.net.URI
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class FreeTurnCaptcha {
    class Request(val attemptId: Long, val id: Long, val url: String, val deadlineMillis: Long)

    private val ids = AtomicLong()
    private val updates = MutableStateFlow<Request?>(null)
    val state = updates.asStateFlow()
    private var cancel: (() -> Unit)? = null

    @Synchronized
    fun show(attemptId: Long, url: String, deadlineMillis: Long, cancellation: () -> Unit) {
        val current = updates.value
        if (current?.attemptId == attemptId && current.url == url) return
        cancel = cancellation
        updates.value = Request(attemptId, ids.incrementAndGet(), url, deadlineMillis)
    }

    @Synchronized
    fun close(attemptId: Long) {
        if (updates.value?.attemptId != attemptId) return
        cancel = null
        updates.value = null
    }

    fun cancel(id: Long) {
        val action = synchronized(this) {
            val current = updates.value ?: return
            if (current.id != id) return
            val action = cancel
            close(current.attemptId)
            action
        }
        action?.invoke()
    }
}

internal object FreeTurnCaptchaUrl {
    fun isLocal(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val path = uri.rawPath ?: return false
        return uri.scheme == "http" && uri.host == "localhost" && uri.port == 8765 &&
            uri.rawUserInfo == null && path.startsWith('/') && !path.startsWith("//") &&
            !path.contains('\\')
    }
}

internal fun FreeTurnCaptcha.Request?.forNotification(activityVisible: Boolean, allowed: Boolean) =
    this?.takeIf { !activityVisible && allowed }
