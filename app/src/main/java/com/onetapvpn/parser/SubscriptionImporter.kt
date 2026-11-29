package com.onetapvpn.parser

import com.onetapvpn.model.ServerProfile
import java.io.BufferedInputStream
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
import java.util.zip.InflaterInputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.hc.core5.http.HttpVersion
import org.apache.hc.core5.http.config.Http1Config
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnection
import org.apache.hc.core5.http.message.BasicClassicHttpRequest

internal fun subscriptionUri(input: String): URI {
    return try {
        val parsed = URI(input.trim().removePrefix("\uFEFF").trimStart())
        // Fragments are local to the URL and must not be sent to the server.
        val uri = URI(parsed.toASCIIString().substringBefore('#'))
        require(uri.scheme.equals("https", true) || uri.scheme.equals("http", true))
        require(!uri.host.isNullOrEmpty() && uri.rawUserInfo == null)
        require(uri.port == -1 || uri.port in 1..65535)
        require(uri.rawAuthority?.endsWith(':') != true)
        uri
    } catch (_: Exception) {
        throw SubscriptionFailure(SubscriptionError.INVALID_URL)
    }
}

internal sealed interface SubscriptionExchange {
    class Redirect(val location: String) : SubscriptionExchange
    class Body(val bytes: ByteArray, val metadata: SubscriptionResponseMetadata) : SubscriptionExchange
}

internal fun interface SubscriptionTransport {
    suspend fun get(uri: URI): SubscriptionExchange
}

internal class SubscriptionImporter(
    private val transport: SubscriptionTransport = NetworkSubscriptionTransport,
    private val timeoutMillis: Long = 20_000
) {
    suspend fun loadFile(content: String, confirmHttp: suspend () -> Boolean): LinkParser.ImportReport {
        val profiles = mutableListOf<ServerProfile>()
        val freeTurnErrors = mutableListOf<FreeTurnImportError>()
        val warnings = mutableSetOf<SingboxWarning>()
        val errors = mutableSetOf<SingboxLinkError>()
        val subscriptionErrorMessages = mutableListOf<String>()
        var unrecognized = 0
        var httpConfirmed: Boolean? = null

        for (raw in content.lineSequence()) {
            currentCoroutineContext().ensureActive()
            val line = raw.trim().removePrefix("\uFEFF").trimStart()
            if (line.isEmpty() || line.startsWith('#')) continue
            val cleartext = line.startsWith("http://", ignoreCase = true)
            val httpsSubscription = line.startsWith("https://", ignoreCase = true) &&
                !FreeTurnLinkParser.isBareCall(line)
            val report = if (cleartext || httpsSubscription) {
                try {
                    // Validate before asking for consent and before issuing a network request.
                    subscriptionUri(line)
                    if (cleartext && httpConfirmed == null) httpConfirmed = confirmHttp()
                    load(line, httpConfirmed == true)
                } catch (failure: SubscriptionFailure) {
                    subscriptionErrorMessages.add(failure.message)
                    continue
                }
            } else {
                LinkParser.parseWithReport(line)
            }
            profiles.addAll(report.profiles)
            freeTurnErrors.addAll(report.freeTurnErrors)
            warnings.addAll(report.singboxWarnings)
            errors.addAll(report.singboxErrors)
            unrecognized += report.unrecognized
        }
        return LinkParser.ImportReport(profiles, freeTurnErrors, unrecognized, warnings, errors, subscriptionErrorMessages)
    }

    suspend fun load(input: String, httpConfirmed: Boolean): LinkParser.ImportReport {
        val initial = subscriptionUri(input)
        if (initial.scheme.equals("http", true) && !httpConfirmed) {
            throw SubscriptionFailure(SubscriptionError.HTTP_CONFIRMATION_REQUIRED)
        }
        return try {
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
    }

    private suspend fun download(initial: URI): LinkParser.ImportReport {
        var uri = initial
        repeat(4) { hop ->
            when (val response = transport.get(uri)) {
                is SubscriptionExchange.Body -> return decodeSubscription(response.bytes, metadata = response.metadata)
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
private const val CONNECT_TIMEOUT = 5_000
private const val READ_TIMEOUT = 10_000
private const val SUBSCRIPTION_USER_AGENT = "sing-box/1.14.4"
private const val SUBSCRIPTION_ACCEPT = "text/plain, */*"
private const val SUBSCRIPTION_ACCEPT_ENCODING = "gzip, deflate"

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
        connectTimeout = CONNECT_TIMEOUT
        readTimeout = READ_TIMEOUT
        instanceFollowRedirects = false
        useCaches = false
        setRequestProperty("User-Agent", SUBSCRIPTION_USER_AGENT)
        setRequestProperty("Accept", SUBSCRIPTION_ACCEPT)
        // Android leaves decoding to the caller when Accept-Encoding is set explicitly.
        setRequestProperty("Accept-Encoding", SUBSCRIPTION_ACCEPT_ENCODING)
        setRequestProperty("Connection", "close")
    }

    override fun execute(): SubscriptionExchange = subscriptionResponse(
        code = connection.responseCode,
        location = connection.getHeaderField("Location"),
        contentType = connection.getHeaderField("Content-Type"),
        contentEncoding = connection.getHeaderField("Content-Encoding")
    ) {
        connection.inputStream
    }

    override fun close() { connection.disconnect() }
}

private class HttpRequest(private val uri: URI) : SubscriptionRequest {
    private val socket = Socket(Proxy.NO_PROXY)

    override fun execute(): SubscriptionExchange {
        val host = uri.host.removeSurrounding("[", "]")
        socket.connect(InetSocketAddress(host, uri.effectivePort), CONNECT_TIMEOUT)
        socket.soTimeout = READ_TIMEOUT
        val config = Http1Config.custom().setMaxHeaderCount(64).setMaxLineLength(8192).build()
        val connection = DefaultBHttpClientConnection(config).apply { bind(socket) }
        val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
        val request = BasicClassicHttpRequest("GET", path).apply {
            version = HttpVersion.HTTP_1_1
            setHeader("Host", uri.rawAuthority)
            setHeader("User-Agent", SUBSCRIPTION_USER_AGENT)
            setHeader("Accept", SUBSCRIPTION_ACCEPT)
            setHeader("Accept-Encoding", SUBSCRIPTION_ACCEPT_ENCODING)
            setHeader("Connection", "close")
        }
        connection.sendRequestHeader(request)
        connection.flush()
        val response = connection.receiveResponseHeader()
        return subscriptionResponse(
            code = response.code,
            location = response.getFirstHeader("Location")?.value,
            contentType = response.getFirstHeader("Content-Type")?.value,
            contentEncoding = response.getFirstHeader("Content-Encoding")?.value
        ) {
            connection.receiveResponseEntity(response)
            response.entity.content
        }
    }

    override fun close() { socket.close() }
}

private inline fun subscriptionResponse(
    code: Int,
    location: String?,
    contentType: String?,
    contentEncoding: String?,
    body: () -> InputStream
): SubscriptionExchange =
    when (code) {
        in 200..299 -> SubscriptionExchange.Body(
            if (code == 204 || code == 205) byteArrayOf() else readSubscriptionBody(body(), contentEncoding),
            SubscriptionResponseMetadata(code, contentType, contentEncoding)
        )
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
    // Closing an unfinished Apache entity may drain it. The request closes the socket instead.
    val source = BufferedInputStream(object : FilterInputStream(input) {
        override fun close() = Unit
    })
    val decoded = when (val coding = encoding?.trim()?.lowercase().orEmpty()) {
        "gzip", "x-gzip" -> GZIPInputStream(source)
        "deflate" -> InflaterInputStream(source)
        else -> {
            source.mark(2)
            val gzip = source.read() == 0x1f && source.read() == 0x8b
            source.reset()
            when {
                gzip -> GZIPInputStream(source)
                coding.isEmpty() || coding == "identity" -> source
                else -> throw IOException()
            }
        }
    }
    decoded.use {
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
    }
}
