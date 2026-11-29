package com.onetapvpn.parser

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

internal class SubscriptionFailure(val reason: SubscriptionError) : Exception(reason.message)

internal fun decodeSubscription(
    bytes: ByteArray,
    limit: Int = MAX_SUBSCRIPTION_BYTES
): LinkParser.ImportReport {
    if (bytes.size > limit) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
    val text = utf8(bytes)
    rejectHtml(text)
    val decoded = if (text.lineSequence().any { uriStart.containsMatchIn(it.trimStart()) }) {
        text
    } else {
        val compact = text.filterNot { it in " \t\n\r" }
        val decoder = if ('-' in compact || '_' in compact) Base64.getUrlDecoder() else Base64.getDecoder()
        val content = try {
            decoder.decode(compact)
        } catch (_: IllegalArgumentException) {
            throw SubscriptionFailure(SubscriptionError.INVALID_BODY)
        }
        if (content.size > limit) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
        utf8(content).also(::rejectHtml)
    }
    return LinkParser.parseSubscription(decoded.lineSequence())
}

private fun rejectHtml(text: String) {
    val start = text.trimStart { it.isWhitespace() || it == '\uFEFF' }
    if (start.startsWith("<html", ignoreCase = true) || start.startsWith("<!DOCTYPE", ignoreCase = true)) {
        throw SubscriptionFailure(SubscriptionError.HTML_BODY)
    }
}

private val uriStart = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

private fun utf8(bytes: ByteArray): String = try {
    bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
} catch (_: java.nio.charset.CharacterCodingException) {
    throw SubscriptionFailure(SubscriptionError.INVALID_BODY)
}
