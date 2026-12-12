package com.onetapvpn.update

import java.io.IOException
import java.net.URI
import java.time.Instant
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.json.*

internal class UpdateForks(
    private val request: () -> String = ::fetchForks,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private var cached = emptyList<String>()
    private var expiresAt = 0L

    @Synchronized
    fun repositories(selected: String, force: Boolean = false): List<String> {
        if (force || clock() >= expiresAt) {
            runCatching { parseForks(request()) }.getOrNull()?.let { cached = it }
            expiresAt = clock() + 15 * 60 * 1000
        }
        return (listOf(UpdateSource.PRIMARY) + cached + selected).distinctBy { it.lowercase(Locale.ROOT) }
    }
}

internal fun parseForks(body: String): List<String> =
    (Json.parseToJsonElement(body) as JsonArray).mapNotNull { item ->
        val fork = item as? JsonObject ?: return@mapNotNull null
        if ((fork["private"] as? JsonPrimitive)?.booleanOrNull != false ||
            (fork["visibility"] as? JsonPrimitive)?.contentOrNull?.let { it != "public" } == true
        ) return@mapNotNull null
        val name = (fork["full_name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val repo = UpdateSource.parse(name, false) ?: return@mapNotNull null
        val date = (fork["pushed_at"] as? JsonPrimitive)?.contentOrNull
        repo.repository to runCatching { Instant.parse(date) }.getOrDefault(Instant.MIN)
    }.sortedByDescending { it.second }.map { it.first }

private fun fetchForks(): String {
    val url = URI("https://api.github.com/repos/${UpdateSource.PRIMARY}/forks?sort=newest&per_page=100").toURL()
    val connection = url.openConnection() as HttpsURLConnection
    try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        if (connection.responseCode != 200) throw IOException("Fork list unavailable")
        return connection.inputStream.use(::readReleaseBody) ?: throw IOException("Fork list too large")
    } finally {
        connection.disconnect()
    }
}
