package com.onetapvpn.parser

import com.onetapvpn.model.ServerProfile
import java.util.Base64

internal const val MAX_SUBSCRIPTION_BYTES = 1024 * 1024

internal enum class SubscriptionError(val message: String) {
    INVALID_URL("Введите корректный URL подписки с HTTP или HTTPS"),
    HTTP_CONFIRMATION_REQUIRED("Подтвердите загрузку подписки по HTTP"),
    REDIRECT("Недопустимое перенаправление подписки"),
    NETWORK("Не удалось загрузить подписку"),
    TIMEOUT("Время загрузки подписки истекло"),
    TOO_LARGE("Размер подписки превышает 1 МиБ"),
    INVALID_BODY("Ожидается список URI в UTF-8 или Base64"),
    BUNDLE_INVALID("Файл .otvpn повреждён или имеет неподдерживаемый формат"),
    BUNDLE_PASSWORD_REQUIRED("Для этого файла .otvpn нужен пароль"),
    BUNDLE_AUTH_FAILED("Неверный пароль или файл .otvpn повреждён"),
    IMPORT_CANCELLED("Импорт файла отменён")
}

internal class SubscriptionFailure(val reason: SubscriptionError) : Exception(reason.message)

internal sealed interface SubscriptionPart {
    class Links(val entries: List<String>) : SubscriptionPart
    class Yaml(val report: LinkParser.ImportReport) : SubscriptionPart
}

internal fun isSubscriptionUrl(value: String): Boolean =
    value.startsWith("http://", true) || value.startsWith("https://", true)

internal fun decodeSubscription(bytes: ByteArray, limit: Int = MAX_SUBSCRIPTION_BYTES): LinkParser.ImportReport =
    combineSubscriptionParts(subscriptionParts(bytes, limit))

internal fun subscriptionParts(bytes: ByteArray, limit: Int = MAX_SUBSCRIPTION_BYTES): List<SubscriptionPart> {
    if (bytes.size > limit) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
    val raw = utf8(bytes)
    val text = if (raw.lineSequence().any { uriStart.containsMatchIn(it.trimStart()) } ||
        MihomoProfiles.subscription(raw) != null) raw else {
        val compact = raw.filterNot { it in " \t\n\r" }
        val decoder = if ('-' in compact || '_' in compact) Base64.getUrlDecoder() else Base64.getDecoder()
        val decoded = try {
            decoder.decode(compact)
        } catch (_: IllegalArgumentException) {
            throw SubscriptionFailure(SubscriptionError.INVALID_BODY)
        }
        if (decoded.size > limit) throw SubscriptionFailure(SubscriptionError.TOO_LARGE)
        utf8(decoded)
    }
    fun links(content: String) = SubscriptionPart.Links(LinkParser.subscriptionEntries(content).toList())
    val lines = text.lines()
    val firstYaml = lines.indexOfFirst { proxiesKey.containsMatchIn(it) }
    if (firstYaml >= 0) {
        val start = lines.indexOfFirst { it.isNotBlank() && !it.trimStart().startsWith('#') }
        val prefixEnd = (start until firstYaml).firstOrNull { lines[it].isNotBlank() && !lines[it].trimStart().startsWith('#') &&
            !uriStart.containsMatchIn(lines[it].trimStart()) }
            ?: firstYaml
        val end = (firstYaml + 1 until lines.size).firstOrNull { uriStart.containsMatchIn(lines[it]) } ?: lines.size
        val yaml = lines.subList(prefixEnd, end).joinToString("\n")
        return listOf(
            links(lines.take(prefixEnd).joinToString("\n")),
            SubscriptionPart.Yaml(yamlReport(yaml)),
            links(lines.drop(end).joinToString("\n"))
        )
    }
    MihomoProfiles.subscription(text)?.let { return listOf(SubscriptionPart.Yaml(toReport(it))) }
    return listOf(links(text))
}

internal fun combineSubscriptionParts(parts: List<SubscriptionPart>): LinkParser.ImportReport =
    ImportAccumulator().apply {
        for (part in parts) append(when (part) {
            is SubscriptionPart.Links -> LinkParser.parseSubscription(part.entries.asSequence(), size)
            is SubscriptionPart.Yaml -> part.report
        })
    }.result()

internal class ImportAccumulator {
    private val profiles = mutableListOf<ServerProfile>()
    private val errors = mutableListOf<FreeTurnImportError>()
    private var unrecognized = 0
    private var rejected = 0
    val size get() = profiles.size

    fun append(report: LinkParser.ImportReport) {
        profiles.addAll(report.profiles)
        errors.addAll(report.freeTurnErrors)
        unrecognized += report.unrecognized
        rejected += report.mihomoRejected
    }

    fun reject() { unrecognized++ }

    fun result() = LinkParser.ImportReport(profiles, errors, unrecognized, rejected)
}

private fun yamlReport(text: String): LinkParser.ImportReport = MihomoProfiles.subscription(text)
    ?.let(::toReport) ?: LinkParser.ImportReport(emptyList(), emptyList(), 1, 1)

private fun toReport(yaml: MihomoProfiles.Subscription) =
    LinkParser.ImportReport(yaml.proxies, emptyList(), yaml.rejected, yaml.rejected)

private val uriStart = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
private val proxiesKey = Regex("""^\s*(?:proxies|"proxies"|'proxies')\s*:""")

private fun utf8(bytes: ByteArray): String = try {
    bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
} catch (_: java.nio.charset.CharacterCodingException) {
    throw SubscriptionFailure(SubscriptionError.INVALID_BODY)
}
