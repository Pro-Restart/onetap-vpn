package com.onetapvpn.parser

import java.nio.charset.CharacterCodingException
import java.util.Base64

internal const val MAX_SUBSCRIPTION_BYTES = 1024 * 1024

internal enum class SubscriptionError(val message: String) {
    INVALID_URL("Введите корректный URL подписки с HTTP или HTTPS"),
    HTTP_CONFIRMATION_REQUIRED("Подтвердите загрузку подписки по HTTP"),
    REDIRECT("Недопустимое перенаправление подписки"),
    NETWORK("Не удалось загрузить подписку"),
    TIMEOUT("Время загрузки подписки истекло"),
    TOO_LARGE("Размер подписки превышает 1 МиБ"),
    HTML_BODY("Сервер вернул HTML-страницу вместо списка серверов"),
    CLASH_BODY("В подписке Clash/Mihomo (YAML) не удалось найти подходящие профили VLESS или Hysteria2"),
    INVALID_BODY("Ожидается список URI в UTF-8 или Base64")
}

internal class SubscriptionResponseMetadata(
    val status: Int,
    val contentType: String? = null,
    val contentEncoding: String? = null
)

internal class SubscriptionFailure(
    val reason: SubscriptionError,
    override val message: String = reason.message
) : Exception(message)

internal fun decodeSubscription(
    bytes: ByteArray,
    limit: Int = MAX_SUBSCRIPTION_BYTES,
    metadata: SubscriptionResponseMetadata? = null
): LinkParser.ImportReport {
    if (bytes.size > limit) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
    fun fail(reason: SubscriptionError, prefix: String? = null): Nothing {
        val diagnostic = bodyDiagnostic(bytes, metadata, prefix)
        throw SubscriptionFailure(reason, "${reason.message} ($diagnostic)")
    }
    fun decodeText(text: String): LinkParser.ImportReport? {
        if (text.startsWith("<html", ignoreCase = true) || text.startsWith("<!DOCTYPE", ignoreCase = true)) {
            fail(SubscriptionError.HTML_BODY, "HTML")
        }
        if (ClashYamlParser.recognizes(text)) {
            val report = LinkParser.parseSubscription(ClashYamlParser.links(text).asSequence())
            if (report.profiles.isEmpty()) fail(SubscriptionError.CLASH_BODY, "proxies:")
            return report
        }
        return if (text.hasUriLine()) LinkParser.parseSubscription(text.lineSequence()) else null
    }

    val text = utf8(bytes) ?: fail(SubscriptionError.INVALID_BODY)
    decodeText(text)?.let { return it }

    val compact = text.filterNot(Char::isWhitespace)
    val decoder = if ('-' in compact || '_' in compact) Base64.getUrlDecoder() else Base64.getDecoder()
    val content = try {
        decoder.decode(compact)
    } catch (_: IllegalArgumentException) {
        fail(SubscriptionError.INVALID_BODY)
    }
    if (content.size > limit) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
    val decoded = utf8(content) ?: fail(SubscriptionError.INVALID_BODY)
    return decodeText(decoded) ?: fail(SubscriptionError.INVALID_BODY)
}

private val uriStart = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
private fun String.hasUriLine() = lineSequence().any { uriStart.containsMatchIn(it.trimStart()) }
private fun Char.isLeadingBodyWhitespace() = isWhitespace() || this == '\uFEFF'

private fun utf8(bytes: ByteArray): String? = try {
    bytes.decodeToString(throwOnInvalidSequence = true).trimStart(Char::isLeadingBodyWhitespace)
} catch (_: CharacterCodingException) {
    null
}

private val safeUriPrefixes = listOf("hysteria2://", "hy2://", "vless://", "tt://", "freeturn://", "https://", "http://")
private val base64Prefix = Regex("[A-Za-z0-9+/_=-]+")
private val safeContentTypes = setOf(
    "text/plain", "text/html", "text/xml", "application/xml", "application/xhtml+xml",
    "application/json", "text/json", "application/yaml", "text/yaml", "application/x-yaml",
    "text/x-yaml", "application/octet-stream", "application/gzip", "application/x-gzip"
)
private val safeEncodings = setOf("gzip", "x-gzip", "deflate", "identity", "br", "zstd", "compress", "x-compress")

private fun bodyDiagnostic(bytes: ByteArray, metadata: SubscriptionResponseMetadata?, prefix: String?): String {
    val status = metadata?.let { "HTTP ${it.status}, " }.orEmpty()
    val type = safeHeaderValue(metadata?.contentType?.substringBefore(';'), safeContentTypes)
    val encoding = safeHeaderValue(metadata?.contentEncoding, safeEncodings)
    val structure = prefix ?: safeBodyPrefix(bytes)
    return "$status${bytes.size} байт, Content-Type: $type, Content-Encoding: $encoding, префикс: $structure"
}

private fun safeHeaderValue(value: String?, allowed: Set<String>): String {
    val normalized = value?.trim()?.lowercase().orEmpty()
    return when {
        normalized.isEmpty() -> "не указан"
        normalized in allowed -> normalized
        else -> "неизвестный"
    }
}

private fun safeBodyPrefix(bytes: ByteArray): String {
    // Emit fixed markers so that both unknown schemes and arbitrary payloads stay private.
    val start = bytes.decodeToString(endIndex = minOf(bytes.size, 96))
        .trimStart(Char::isLeadingBodyWhitespace).take(24)
    val scheme = safeUriPrefixes.firstOrNull { start.startsWith(it, ignoreCase = true) }
    return when {
        scheme != null -> "$scheme***"
        start.isEmpty() -> "пустой"
        start.startsWith('{') -> "JSON ({…})"
        start.startsWith('[') -> "JSON ([…])"
        start.startsWith('<') -> "разметка"
        "://" in start || '@' in start -> "***"
        base64Prefix.matches(start.filterNot(Char::isWhitespace)) -> "Base64-подобный"
        else -> "неизвестный"
    }
}
