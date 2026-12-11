package com.onetapvpn.update

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.json.*

private const val REPOSITORY = "Pro-Restart/onetap-vpn"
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
    fun isNewerThan(installed: String): Boolean {
        val candidate = versionPattern.matchEntire(tag) ?: return false
        val current = versionPattern.matchEntire(installed) ?: return false
        if (candidate.groupValues[4].isNotEmpty()) return false
        for (index in 1..3) {
            val left = candidate.groupValues[index].toBigInteger()
            val right = current.groupValues[index].toBigInteger()
            if (left != right) return left > right
        }
        return current.groupValues[4].isNotEmpty()
    }

    fun apkFor(abis: Iterable<String>): ReleaseApk? {
        return abis.firstNotNullOfOrNull { abi ->
            val name = when (abi) {
                "arm64-v8a" -> "OneTapVPN-$tag.apk"
                "armeabi-v7a" -> "OneTapVPN-$tag-armeabi-v7a.apk"
                else -> return@firstNotNullOfOrNull null
            }
            assets.firstOrNull { it.name == name }
        }
    }
}

internal fun parseAppRelease(body: String): AppRelease? {
    return try {
        val release = Json.parseToJsonElement(body) as? JsonObject ?: return null
        val tag = (release["tag_name"] as? JsonPrimitive)?.contentOrNull ?: return null
        val version = versionPattern.matchEntire(tag) ?: return null
        if (version.groupValues[4].isNotEmpty()) return null
        if ((release["draft"] as? JsonPrimitive)?.booleanOrNull != false ||
            (release["prerelease"] as? JsonPrimitive)?.booleanOrNull != false
        ) return null
        val url = (release["html_url"] as? JsonPrimitive)?.contentOrNull ?: return null
        val uri = URI(url)
        if (uri.scheme != "https" || uri.rawAuthority != "github.com" ||
            uri.path != "/$REPOSITORY/releases/tag/$tag" || uri.rawQuery != null || uri.rawFragment != null
        ) return null
        val notes = (release["body"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val published = (release["published_at"] as? JsonPrimitive)?.contentOrNull
        val assets = (release["assets"] as? JsonArray).orEmpty().mapNotNull { parseApk(it, tag) }
        AppRelease(tag, published, notes.replace(Regex("""(?s)<!--.*?-->"""), "").trim(), assets)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.net.URISyntaxException) {
        null
    }
}

private fun parseApk(element: JsonElement, tag: String): ReleaseApk? {
    val asset = element as? JsonObject ?: return null
    val name = (asset["name"] as? JsonPrimitive)?.contentOrNull ?: return null
    if (name != "OneTapVPN-$tag.apk" && name != "OneTapVPN-$tag-armeabi-v7a.apk") return null
    val url = (asset["browser_download_url"] as? JsonPrimitive)?.contentOrNull ?: return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.rawAuthority != "github.com" ||
        uri.path != "/$REPOSITORY/releases/download/$tag/$name" || uri.rawQuery != null || uri.rawFragment != null
    ) return null
    val size = (asset["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..MAX_APK_BYTES } ?: return null
    val digest = (asset["digest"] as? JsonPrimitive)?.contentOrNull
    if (digest != null && !digest.matches(Regex("sha256:[0-9a-f]{64}"))) return null
    return ReleaseApk(name, uri, size, digest?.removePrefix("sha256:"))
}

internal enum class ReleaseCheck { AVAILABLE, NO_RELEASE, FAILED, RATE_LIMITED }

internal class AppUpdates(context: Context) {
    private val cache = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)

    fun latest(): AppRelease? = cache.getString("release", null)?.let(::parseAppRelease)

    fun refresh(force: Boolean = false): ReleaseCheck = synchronized(checkLock) {
        val now = System.currentTimeMillis()
        val lastCheck = cache.getLong("last_check", 0)
        if (now < cache.getLong("rate_limit_until", 0)) return@synchronized ReleaseCheck.RATE_LIMITED
        if (!force && now < cache.getLong("retry_at", 0)) return@synchronized ReleaseCheck.FAILED
        if (!force && now - lastCheck in 0 until CHECK_INTERVAL)
            return@synchronized if (latest() == null) ReleaseCheck.NO_RELEASE else ReleaseCheck.AVAILABLE
        try {
            val endpoint = URI("https://api.github.com/repos/$REPOSITORY/releases/latest")
            val connection = endpoint.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                when (connection.responseCode) {
                    200 -> {
                        val body = connection.inputStream.use(::readReleaseBody)
                        val release = body?.let(::parseAppRelease)
                        if (release == null) {
                            defer(now)
                        } else {
                            cache.edit().putLong("last_check", now).remove("retry_at").putString("release", body).apply()
                            ReleaseCheck.AVAILABLE
                        }
                    }
                    404 -> {
                        cache.edit().putLong("last_check", now).remove("retry_at").remove("release").apply()
                        ReleaseCheck.NO_RELEASE
                    }
                    403, 429 -> {
                        val retryAfter = connection.getHeaderField("Retry-After")?.toLongOrNull()
                        val reset = connection.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()
                        val delay = retryAfter ?: reset?.let { it - now / 1000 } ?: 3600L
                        cache.edit().putLong("rate_limit_until", now + delay.coerceIn(60, 86_400) * 1000).apply()
                        ReleaseCheck.RATE_LIMITED
                    }
                    else -> defer(now)
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: java.io.IOException) {
            defer(now)
        }
    }

    private fun defer(now: Long): ReleaseCheck {
        cache.edit().putLong("retry_at", now + CHECK_INTERVAL).apply()
        return ReleaseCheck.FAILED
    }

    private companion object {
        val checkLock = Any()
    }
}


private fun readReleaseBody(stream: InputStream): String? {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = stream.read(buffer)
        if (count < 0) return result.toString("UTF-8")
        if (result.size() + count > 512 * 1024) return null
        result.write(buffer, 0, count)
    }
}
