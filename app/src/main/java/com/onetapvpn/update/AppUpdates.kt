package com.onetapvpn.update

import android.content.Context
import com.onetapvpn.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.json.*

private const val REPOSITORY = "Pro-Restart/onetap-vpn"
private const val CHECK_INTERVAL = 6 * 60 * 60 * 1000L
internal const val SNOOZE_INTERVAL = 24 * 60 * 60 * 1000L

private val versionPattern = Regex("""v?(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?""")

internal data class AppRelease(val tag: String, val url: String, val engineUpdated: Boolean) {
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

    fun visible(installed: String, snoozedTag: String?, snoozeUntil: Long, now: Long): Boolean =
        isNewerThan(installed) && (tag != snoozedTag || now >= snoozeUntil)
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
        val engineUpdated = notes.lineSequence().any {
            it.trim().matches(Regex("""<!-- freeturn-updated: v[0-9]+\.[0-9]+\.[0-9]+ -->"""))
        }
        AppRelease(tag, url, engineUpdated)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.net.URISyntaxException) {
        null
    }
}

internal class AppUpdates(context: Context) {
    private val cache = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)

    fun visible(now: Long = System.currentTimeMillis()): AppRelease? =
        cache.getString("release", null)?.let(::parseAppRelease)?.takeIf {
            it.visible(BuildConfig.VERSION_NAME, cache.getString("snoozed_tag", null),
                cache.getLong("snooze_until", 0), now)
        }

    fun snooze(release: AppRelease) {
        cache.edit().putString("snoozed_tag", release.tag)
            .putLong("snooze_until", System.currentTimeMillis() + SNOOZE_INTERVAL).apply()
    }

    // Called on Dispatchers.IO. The shared lock also covers Activity recreation.
    fun refresh(now: Long = System.currentTimeMillis()) = synchronized(checkLock) {
        val lastCheck = cache.getLong("last_check", 0)
        if (now - lastCheck in 0 until CHECK_INTERVAL || now < cache.getLong("retry_at", 0)) {
            return@synchronized
        }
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
                            val edit = cache.edit().putLong("last_check", now).remove("retry_at")
                            if (release.isNewerThan(BuildConfig.VERSION_NAME)) edit.putString("release", body)
                            else edit.remove("release")
                            edit.apply()
                        }
                    }
                    403, 429 -> {
                        val retryAfter = connection.getHeaderField("Retry-After")?.toLongOrNull()
                        val reset = connection.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()
                        val delay = retryAfter ?: reset?.let { it - now / 1000 } ?: 3600L
                        defer(now, delay.coerceIn(60, 86_400) * 1000)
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

    private fun defer(now: Long, delay: Long = 60 * 60 * 1000L) {
        cache.edit().putLong("retry_at", now + delay).apply()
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
