package com.onetapvpn.parser

import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.hc.core5.http.HttpVersion
import org.apache.hc.core5.http.config.Http1Config
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnection
import org.apache.hc.core5.http.message.BasicClassicHttpRequest

internal fun subscriptionUri(input: String): URI {
    return try {
        val uri = URI(input.trim()).let { URI(it.toASCIIString()) }
        require(uri.scheme.equals("https", true) || uri.scheme.equals("http", true))
        require(!uri.host.isNullOrEmpty() && uri.rawUserInfo == null && uri.rawFragment == null)
        require(uri.port == -1 || uri.port in 1..65535)
        require(uri.rawAuthority?.endsWith(':') != true)
        uri
    } catch (_: Exception) {
        throw SubscriptionFailure(SubscriptionError.INVALID_URL)
    }
}

internal sealed interface SubscriptionExchange {
    class Redirect(val location: String) : SubscriptionExchange
    class Body(val bytes: ByteArray) : SubscriptionExchange
}

internal fun interface SubscriptionTransport {
    suspend fun get(uri: URI): SubscriptionExchange
}

internal class SubscriptionImporter(
    private val transport: SubscriptionTransport = NetworkSubscriptionTransport,
    private val timeoutMillis: Long = SUBSCRIPTION_TOTAL_TIMEOUT_MS
) {
    suspend fun load(
        input: String,
        httpConfirmed: Boolean,
        requestPassword: (suspend (Boolean) -> CharArray?)? = null,
        confirmHttp: (suspend () -> Boolean)? = null
    ): LinkParser.ImportReport = load(input, httpConfirmed, requestPassword, confirmHttp, expandBundle = true)

    private suspend fun load(
        input: String,
        httpConfirmed: Boolean,
        requestPassword: (suspend (Boolean) -> CharArray?)?,
        confirmHttp: (suspend () -> Boolean)?,
        expandBundle: Boolean
    ): LinkParser.ImportReport {
        val initial = subscriptionUri(input)
        val allowHttp = allowHttp(initial.scheme.equals("http", true), httpConfirmed, confirmHttp)
        val (resolved, bytes) = try {
            withTimeoutOrNull(timeoutMillis) { download(initial) }
                ?: throw SubscriptionFailure(SubscriptionError.TIMEOUT)
        } catch (timeout: SocketTimeoutException) {
            throw SubscriptionFailure(SubscriptionError.TIMEOUT)
        } catch (failure: SubscriptionFailure) {
            throw failure
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw SubscriptionFailure(SubscriptionError.NETWORK)
        }
        val isBundle = BundleDecryptor.recognizes(bytes) ||
            initial.path.endsWith(".otvpn", true) || resolved.path.endsWith(".otvpn", true)
        val report = when {
            !isBundle -> decodeSubscription(bytes)
            expandBundle -> loadFile(bytes, allowHttp, bundleFile = true, requestPassword, confirmHttp)
            else -> combineSubscriptionParts(readParts(bytes, bundleFile = true, requestPassword))
        }
        return report.copy(sourceUrl = initial.toASCIIString())
    }

    suspend fun loadFile(
        bytes: ByteArray,
        httpConfirmed: Boolean = false,
        bundleFile: Boolean = false,
        requestPassword: (suspend (retry: Boolean) -> CharArray?)? = null,
        confirmHttp: (suspend () -> Boolean)? = null
    ): LinkParser.ImportReport {
        val isBundle = bundleFile || BundleDecryptor.recognizes(bytes)
        val parts = readParts(bytes, isBundle, requestPassword)
        val entries = parts.filterIsInstance<SubscriptionPart.Links>().flatMap { it.entries }
            .map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') }
        val needsHttp = entries.any {
            it.startsWith("http://", true) && !FreeTurnLinkParser.isBareCall(it)
        }
        val allowHttp = allowHttp(needsHttp, httpConfirmed, confirmHttp)

        return withTimeoutOrNull(timeoutMillis) {
            val result = ImportAccumulator()
            var failure: SubscriptionFailure? = null
            var sourceUrl: String? = null
            for (part in parts) when (part) {
                is SubscriptionPart.Yaml -> result.append(part.report)
                is SubscriptionPart.Links -> for (entry in part.entries) {
                    val link = entry.trim()
                    if (isSubscriptionUrl(link) && !FreeTurnLinkParser.isBareCall(link)) {
                        try {
                            val report = load(link, allowHttp, requestPassword, confirmHttp, expandBundle = !isBundle)
                            result.append(report)
                            if (entries.size == 1 && parts.none { it is SubscriptionPart.Yaml }) {
                                sourceUrl = report.sourceUrl
                            }
                        } catch (error: SubscriptionFailure) {
                            if (error.reason == SubscriptionError.IMPORT_CANCELLED) throw error
                            failure = failure ?: error
                            result.reject()
                        }
                    } else {
                        result.append(LinkParser.parseSubscription(sequenceOf(link), result.size))
                    }
                }
            }
            if (result.size == 0) failure?.let { throw it }
            result.result().copy(sourceUrl = sourceUrl)
        } ?: throw SubscriptionFailure(SubscriptionError.TIMEOUT)
    }

    private suspend fun allowHttp(
        needed: Boolean,
        confirmed: Boolean,
        confirm: (suspend () -> Boolean)?
    ): Boolean {
        if (confirmed || !needed) return confirmed
        if (confirm == null) throw SubscriptionFailure(SubscriptionError.HTTP_CONFIRMATION_REQUIRED)
        if (!confirm()) throw SubscriptionFailure(SubscriptionError.IMPORT_CANCELLED)
        return true
    }

    private suspend fun readParts(
        bytes: ByteArray,
        bundleFile: Boolean,
        requestPassword: (suspend (Boolean) -> CharArray?)?
    ): List<SubscriptionPart> {
        val content = if (bundleFile) decryptBundle(bytes, requestPassword) else bytes
        return try {
            currentCoroutineContext().ensureActive()
            subscriptionParts(content)
        } finally {
            if (content !== bytes) content.fill(0)
        }
    }

    private suspend fun decryptBundle(
        bytes: ByteArray,
        requestPassword: (suspend (Boolean) -> CharArray?)?
    ): ByteArray {
        if (BundleDecryptor.mode(bytes) == BundleMode.APP_KEY) return BundleDecryptor.decrypt(bytes)
        if (requestPassword == null) throw SubscriptionFailure(SubscriptionError.BUNDLE_PASSWORD_REQUIRED)
        var retry = false
        while (true) {
            val password = requestPassword(retry) ?: throw SubscriptionFailure(SubscriptionError.IMPORT_CANCELLED)
            try {
                currentCoroutineContext().ensureActive()
                return BundleDecryptor.decrypt(bytes, password)
            } catch (failure: SubscriptionFailure) {
                if (failure.reason != SubscriptionError.BUNDLE_AUTH_FAILED) throw failure
                retry = true
            } finally {
                password.fill('\u0000')
            }
        }
    }

    private suspend fun download(initial: URI): Pair<URI, ByteArray> {
        var uri = initial
        repeat(4) { hop ->
            when (val response = transport.get(uri)) {
                is SubscriptionExchange.Body -> return uri to response.bytes
                is SubscriptionExchange.Redirect -> {
                    if (hop == 3) throw SubscriptionFailure(SubscriptionError.REDIRECT)
                    val next = try {
                        subscriptionUri(uri.resolve(response.location).toString())
                    } catch (_: Exception) {
                        throw SubscriptionFailure(SubscriptionError.REDIRECT)
                    }
                    if (!next.scheme.equals(initial.scheme, true) ||
                        !next.host.equals(initial.host, true) || next.effectivePort != initial.effectivePort
                    ) throw SubscriptionFailure(SubscriptionError.REDIRECT)
                    uri = next
                }
            }
        }
        error("Redirect limit")
    }
}

private val URI.effectivePort get() = if (port >= 0) port else if (scheme.equals("https", true)) 443 else 80
internal const val SUBSCRIPTION_CONNECT_TIMEOUT_MS = 20_000
internal const val SUBSCRIPTION_READ_TIMEOUT_MS = 45_000
internal const val SUBSCRIPTION_TOTAL_TIMEOUT_MS = 70_000L

private object NetworkSubscriptionTransport : SubscriptionTransport {
    override suspend fun get(uri: URI): SubscriptionExchange =
        suspendCancellableCoroutine { continuation ->
            val request = if (uri.scheme.equals("https", true)) HttpsRequest(uri) else HttpRequest(uri)
            continuation.invokeOnCancellation { runCatching { request.close() } }
            Dispatchers.IO.dispatch(continuation.context) {
                if (!continuation.isActive) return@dispatch
                try {
                    continuation.resume(request.use { it.execute() })
                } catch (failure: Exception) {
                    continuation.resumeWithException(failure)
                }
            }
        }
}

private interface SubscriptionRequest : AutoCloseable {
    fun execute(): SubscriptionExchange
}

private class HttpsRequest(uri: URI) : SubscriptionRequest {
    private val connection = (uri.toURL().openConnection() as HttpsURLConnection).apply {
        connectTimeout = SUBSCRIPTION_CONNECT_TIMEOUT_MS
        readTimeout = SUBSCRIPTION_READ_TIMEOUT_MS
        instanceFollowRedirects = false
        useCaches = false
        setRequestProperty("Accept-Encoding", "gzip")
        setRequestProperty("Connection", "close")
    }

    override fun execute(): SubscriptionExchange = subscriptionResponse(
        connection.responseCode, connection.getHeaderField("Location")
    ) {
        readSubscriptionBody(connection.inputStream, connection.getHeaderField("Content-Encoding"))
    }

    override fun close() { connection.disconnect() }
}

private class HttpRequest(private val uri: URI) : SubscriptionRequest {
    private val socket = Socket(Proxy.NO_PROXY)

    override fun execute(): SubscriptionExchange {
        val host = uri.host.removeSurrounding("[", "]")
        socket.connect(InetSocketAddress(host, uri.effectivePort), SUBSCRIPTION_CONNECT_TIMEOUT_MS)
        socket.soTimeout = SUBSCRIPTION_READ_TIMEOUT_MS
        val config = Http1Config.custom().setMaxHeaderCount(64).setMaxLineLength(8192).build()
        val connection = DefaultBHttpClientConnection(config).apply { bind(socket) }
        val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
        val request = BasicClassicHttpRequest("GET", path).apply {
            version = HttpVersion.HTTP_1_1
            setHeader("Host", uri.rawAuthority)
            setHeader("Accept-Encoding", "gzip")
            setHeader("Connection", "close")
        }
        connection.sendRequestHeader(request)
        connection.flush()
        val response = connection.receiveResponseHeader()
        return subscriptionResponse(response.code, response.getFirstHeader("Location")?.value) {
            connection.receiveResponseEntity(response)
            readSubscriptionBody(response.entity.content, response.entity.contentEncoding)
        }
    }

    override fun close() { socket.close() }
}

private inline fun subscriptionResponse(code: Int, location: String?, body: () -> ByteArray): SubscriptionExchange =
    when (code) {
        in 200..299 -> SubscriptionExchange.Body(if (code == 204 || code == 205) byteArrayOf() else body())
        301, 302, 303, 307, 308 -> SubscriptionExchange.Redirect(
            location?.takeIf { it.isNotBlank() } ?: throw SubscriptionFailure(SubscriptionError.REDIRECT)
        )
        else -> throw SubscriptionFailure(SubscriptionError.NETWORK)
    }

// The request owns the underlying connection. Closing it also aborts partial bodies.
internal fun readSubscriptionBody(
    input: InputStream,
    encoding: String?,
    limit: Int = MAX_SUBSCRIPTION_BYTES
): ByteArray {
    val decoded = when (encoding?.trim()?.lowercase()) {
        null, "", "identity" -> input
        "gzip" -> GZIPInputStream(object : FilterInputStream(input) {
            override fun close() = Unit
        })
        else -> throw IOException()
    }
    try {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = decoded.read(buffer, 0, minOf(buffer.size, limit - output.size() + 1))
            if (count < 0) return output.toByteArray()
            if (count == 0) {
                val byte = decoded.read()
                if (byte == -1) return output.toByteArray()
                if (output.size() == limit) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
                output.write(byte)
                continue
            }
            if (count > limit - output.size()) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
            output.write(buffer, 0, count)
        }
    } finally {
        // Closing an unfinished Apache entity may drain it. The request closes the socket instead.
        if (decoded !== input) runCatching { decoded.close() }
    }
}
