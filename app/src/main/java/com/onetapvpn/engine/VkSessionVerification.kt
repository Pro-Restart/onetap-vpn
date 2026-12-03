package com.onetapvpn.engine

import com.onetapvpn.parser.readSubscriptionBody
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal object VkSessionVerification {
    fun verify(session: FreeTurnVkSession.Session): FreeTurnVkSession.Session? {
        val connection = URI("https://login.vk.ru/?act=web_token").toURL()
            .openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 12_000
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("Origin", "https://vk.ru")
            connection.setRequestProperty("Referer", "https://vk.ru/")
            val userAgent = session.userAgent.ifBlank {
                "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Mobile Safari/537.36"
            }
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Cookie", session.cookies)
            connection.outputStream.use { it.write("version=1&app_id=6287487".toByteArray()) }
            if (connection.responseCode !in 200..299) return null
            val body = connection.inputStream.use { readSubscriptionBody(it, null, limit = 64 * 1024) }
            if (!accepted(body.decodeToString())) return null
            val rotated = connection.headerFields.entries
                .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                .flatMap { it.value }
                .map { it.substringBefore(';') }
            return FreeTurnVkSession.merge(rotated + session.cookies, userAgent)
        } finally {
            connection.disconnect()
        }
    }

    internal fun accepted(body: String): Boolean {
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return false
        if ((root["type"] as? JsonPrimitive)?.content != "okay") return false
        val data = root["data"] as? JsonObject ?: return false
        return (data["access_token"] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } == true
    }
}
