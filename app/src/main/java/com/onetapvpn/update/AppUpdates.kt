package com.onetapvpn.update

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.json.*

private const val CHECK_INTERVAL = 6 * 60 * 60 * 1000L
internal const val MAX_APK_BYTES = 256L * 1024 * 1024

private val versionPattern = Regex("""v?(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?""")

internal data class ReleaseApk(val name: String, val url: URI, val size: Long, val sha256: String?)

internal data class AppRelease(
    val tag: String,
    val publishedAt: String?,
    val notes: String,
    val assets: List<ReleaseApk>
) {
    fun isNewerThan(installed: String): Boolean =
        versionPattern.matches(installed) && compareVersions(tag, installed) > 0

    fun apkFor(abis: Iterable<String>): ReleaseApk? {
        return abis.firstNotNullOfOrNull { abi ->
            val suffix = when (abi) {
                "arm64-v8a" -> ".apk"
                "armeabi-v7a" -> "-armeabi-v7a.apk"
                else -> return@firstNotNullOfOrNull null
            }
            APK_NAMES.firstNotNullOfOrNull { prefix -> assets.firstOrNull { it.name == "$prefix-$tag$suffix" } }
        }
    }
}

private fun compareVersions(leftTag: String, rightTag: String): Int {
    val left = versionPattern.matchEntire(leftTag)?.groupValues ?: return -1
    val right = versionPattern.matchEntire(rightTag)?.groupValues ?: return 1
    for (index in 1..3) {
        val comparison = left[index].toBigInteger().compareTo(right[index].toBigInteger())
        if (comparison != 0) return comparison
    }
    val leftSuffix = left[4].removePrefix("-")
    val rightSuffix = right[4].removePrefix("-")
    if (leftSuffix.isEmpty() || rightSuffix.isEmpty()) return leftSuffix.isEmpty().compareTo(rightSuffix.isEmpty())
    val leftParts = leftSuffix.split('.')
    val rightParts = rightSuffix.split('.')
    for ((a, b) in leftParts.zip(rightParts)) {
        val numberA = a.toBigIntegerOrNull()
        val numberB = b.toBigIntegerOrNull()
        val comparison = when {
            numberA != null && numberB != null -> numberA.compareTo(numberB)
            numberA != null -> -1
            numberB != null -> 1
            else -> a.compareTo(b)
        }
        if (comparison != 0) return comparison
    }
    return leftParts.size.compareTo(rightParts.size)
}

internal fun parseAppRelease(body: String, source: UpdateSource = UpdateSource.DEFAULT): AppRelease? =
    parseReleaseJson(body) { parseRelease(it as? JsonObject ?: return@parseReleaseJson null, source) }

internal fun parseReleaseResponse(body: String, source: UpdateSource): AppRelease? =
    if (!source.includePrereleases) parseAppRelease(body, source)
    else parseReleaseJson(body) { json ->
        (json as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let { obj -> parseRelease(obj, source) } }
            ?.maxWithOrNull { left, right -> compareVersions(left.tag, right.tag) }
    }

private inline fun parseReleaseJson(body: String, parse: (JsonElement) -> AppRelease?): AppRelease? =
    try {
        parse(Json.parseToJsonElement(body))
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.net.URISyntaxException) {
        null
    }

private fun parseRelease(release: JsonObject, source: UpdateSource): AppRelease? {
    return try {
        val tag = (release["tag_name"] as? JsonPrimitive)?.contentOrNull ?: return null
        val version = versionPattern.matchEntire(tag) ?: return null
        val prerelease = (release["prerelease"] as? JsonPrimitive)?.booleanOrNull ?: return null
        if ((release["draft"] as? JsonPrimitive)?.booleanOrNull != false) return null
        if (!source.includePrereleases && (prerelease || version.groupValues[4].isNotEmpty())) return null
        val url = (release["html_url"] as? JsonPrimitive)?.contentOrNull ?: return null
        val uri = URI(url)
        if (uri.scheme != "https" || uri.rawAuthority != "github.com" ||
            !uri.path.equals("/${source.repository}/releases/tag/$tag", ignoreCase = true) ||
            uri.rawQuery != null || uri.rawFragment != null
        ) return null
        val notes = (release["body"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val published = (release["published_at"] as? JsonPrimitive)?.contentOrNull
        val assets = (release["assets"] as? JsonArray).orEmpty().mapNotNull { parseApk(it, tag, source) }
        AppRelease(tag, published, notes.replace(Regex("""(?s)<!--.*?-->"""), "").trim(), assets)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.net.URISyntaxException) {
        null
    }
}

private val APK_NAMES = listOf("Kyssnet", "OneTapVPN")

private fun parseApk(element: JsonElement, tag: String, source: UpdateSource): ReleaseApk? {
    val asset = element as? JsonObject ?: return null
    val name = (asset["name"] as? JsonPrimitive)?.contentOrNull ?: return null
    if (APK_NAMES.none { name == "$it-$tag.apk" || name == "$it-$tag-armeabi-v7a.apk" }) return null
    val url = (asset["browser_download_url"] as? JsonPrimitive)?.contentOrNull ?: return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.rawAuthority != "github.com" ||
        !uri.path.equals("/${source.repository}/releases/download/$tag/$name", ignoreCase = true) ||
        uri.rawQuery != null || uri.rawFragment != null
    ) return null
    val size = (asset["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..MAX_APK_BYTES } ?: return null
    val digest = (asset["digest"] as? JsonPrimitive)?.contentOrNull
    if (digest != null && !digest.matches(Regex("sha256:[0-9a-f]{64}"))) return null
    return ReleaseApk(name, uri, size, digest?.removePrefix("sha256:"))
}

internal enum class ReleaseCheck { AVAILABLE, NO_RELEASE, FAILED, RATE_LIMITED }

internal class AppUpdates(context: Context) {
    private val cache = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)

    private fun snapshot(): UpdateCache {
        val values = cache.all
        val source = UpdateSource.parse(values["repository"] as? String ?: UpdateSource.PRIMARY,
            values["prereleases"] == true) ?: UpdateSource.DEFAULT
        return UpdateCache(source, values["release"] as? String, values["last_check"] as? Long ?: 0,
            values["retry_at"] as? Long ?: 0, values["rate_limit_until"] as? Long ?: 0)
    }

    fun source(): UpdateSource = snapshot().source
    fun forks(selected: String, force: Boolean = false): List<String> = forkCache.repositories(selected, force)
    fun latest(): AppRelease? = snapshot().latest()

    fun selectSource(selected: UpdateSource) = synchronized(stateLock) {
        val previous = snapshot()
        val updated = previous.withSource(selected)
        if (updated != previous) {
            revision++
            checkLock = Any()
            cache.edit().putString("repository", updated.source.repository)
                .putBoolean("prereleases", updated.source.includePrereleases)
                .remove("release").remove("last_check").remove("retry_at").remove("rate_limit_until").apply()
        }
    }

    fun refresh(force: Boolean = false): ReleaseCheck {
        val (guard, generation) = synchronized(stateLock) { checkLock to revision }
        return synchronized(guard) {
            val previous = synchronized(stateLock) { if (revision == generation) snapshot() else null }
                ?: return@synchronized ReleaseCheck.FAILED
            refresh(previous, generation, force)
        }
    }

    private fun refresh(previous: UpdateCache, generation: Long, force: Boolean): ReleaseCheck {
        val now = System.currentTimeMillis()
        if (now < previous.rateLimitUntil) return ReleaseCheck.RATE_LIMITED
        if (!force && now < previous.retryAt) return ReleaseCheck.FAILED
        if (!force && now - previous.lastCheck in 0 until CHECK_INTERVAL)
            return if (previous.latest() == null) ReleaseCheck.NO_RELEASE else ReleaseCheck.AVAILABLE
        return try {
            val connection = previous.source.endpoint.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                when (connection.responseCode) {
                    200 -> {
                        val body = connection.inputStream.use(::readReleaseBody)
                        when {
                            body != null && parseReleaseResponse(body, previous.source) != null -> {
                                commit(generation) { putLong("last_check", now).remove("retry_at").putString("release", body) }
                                ReleaseCheck.AVAILABLE
                            }
                            body != null && previous.source.includePrereleases &&
                                runCatching { Json.parseToJsonElement(body) is JsonArray }.getOrDefault(false) ->
                                noRelease(now, generation)
                            else -> defer(now, generation)
                        }
                    }
                    404 -> noRelease(now, generation)
                    403, 429 -> {
                        val retryAfter = connection.getHeaderField("Retry-After")?.toLongOrNull()
                        val reset = connection.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()
                        val delay = retryAfter ?: reset?.let { it - now / 1000 } ?: 3600L
                        commit(generation) { putLong("rate_limit_until", now + delay.coerceIn(60, 86_400) * 1000) }
                        ReleaseCheck.RATE_LIMITED
                    }
                    else -> defer(now, generation)
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: java.io.IOException) {
            defer(now, generation)
        }
    }

    private fun noRelease(now: Long, generation: Long): ReleaseCheck {
        commit(generation) { putLong("last_check", now).remove("retry_at").remove("release") }
        return ReleaseCheck.NO_RELEASE
    }

    private fun defer(now: Long, generation: Long): ReleaseCheck {
        commit(generation) { putLong("retry_at", now + CHECK_INTERVAL) }
        return ReleaseCheck.FAILED
    }

    private fun commit(generation: Long, edit: android.content.SharedPreferences.Editor.() -> Unit) =
        synchronized(stateLock) {
            if (generation == revision) cache.edit().apply(edit).apply()
        }

    private companion object {
        val forkCache = UpdateForks()
        var checkLock = Any()
        val stateLock = Any()
        var revision = 0L
    }
}


internal fun readReleaseBody(stream: InputStream): String? {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = stream.read(buffer)
        if (count < 0) return result.toString("UTF-8")
        if (result.size() + count > 2 * 1024 * 1024) return null
        result.write(buffer, 0, count)
    }
}
