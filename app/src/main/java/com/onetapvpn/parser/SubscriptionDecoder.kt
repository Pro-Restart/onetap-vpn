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
    INVALID_BODY("Ожидается список URI в UTF-8 или Base64")
}

internal class SubscriptionFailure(
    val reason: SubscriptionError,
    override val message: String = reason.message
) : Exception(message)

internal fun decodeSubscription(
    bytes: ByteArray,
    limit: Int = MAX_SUBSCRIPTION_BYTES,
    httpStatus: Int? = null
): LinkParser.ImportReport {
    if (bytes.size > limit) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
    fun invalidBody(): Nothing = throw SubscriptionFailure(
        SubscriptionError.INVALID_BODY,
        "${SubscriptionError.INVALID_BODY.message} (${bodyDiagnostic(bytes, httpStatus)})"
    )

    val text = utf8(bytes) ?: invalidBody()
    rejectHtml(text)
    if (text.hasUriLine()) return LinkParser.parseSubscription(text.lineSequence())

    val compact = text.filterNot(Char::isWhitespace)
    val decoder = if ('-' in compact || '_' in compact) Base64.getUrlDecoder() else Base64.getDecoder()
    val content = try {
        decoder.decode(compact)
    } catch (_: IllegalArgumentException) {
        invalidBody()
    }
    if (content.size > limit) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
    val decoded = utf8(content) ?: invalidBody()
    rejectHtml(decoded)
    if (!decoded.hasUriLine()) invalidBody()
    return LinkParser.parseSubscription(decoded.lineSequence())
}

private fun rejectHtml(text: String) {
    if (text.startsWith("<html", ignoreCase = true) || text.startsWith("<!DOCTYPE", ignoreCase = true)) {
        throw SubscriptionFailure(SubscriptionError.HTML_BODY)
    }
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

private fun bodyDiagnostic(bytes: ByteArray, httpStatus: Int?): String {
    // Classify the prefix with fixed labels only. A raw prefix could contain credentials.
    val start = bytes.decodeToString(endIndex = minOf(bytes.size, 64))
        .trimStart(Char::isLeadingBodyWhitespace).take(16)
    val structure = safeUriPrefixes.firstOrNull { start.startsWith(it, ignoreCase = true) } ?: when {
        start.isEmpty() -> "пустой"
        start.startsWith('{') || start.startsWith('[') -> "JSON-подобный"
        start.startsWith('<') -> "разметка"
        base64Prefix.matches(start.filterNot(Char::isWhitespace)) -> "Base64-подобный"
        else -> "неизвестный"
    }
    val status = httpStatus?.let { "HTTP $it, " }.orEmpty()
    return "$status${bytes.size} байт, префикс: $structure"
}
