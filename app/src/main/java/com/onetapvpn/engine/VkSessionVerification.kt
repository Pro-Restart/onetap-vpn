package com.onetapvpn.engine

import com.onetapvpn.parser.readSubscriptionBody
import java.net.URI
import java.net.URLEncoder
import kotlinx.serialization.json.JsonArray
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
            val userAgent = session.userAgent
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Cookie", session.cookies)
            connection.outputStream.use { it.write("version=1&app_id=6287487".toByteArray()) }
            if (connection.responseCode !in 200..299) return null
            val body = connection.inputStream.use { readSubscriptionBody(it, null, limit = 64 * 1024) }
            val token = accessToken(body.decodeToString()) ?: return null
            val rotated = connection.headerFields.entries
                .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                .flatMap { it.value }
                .map { it.substringBefore(';') }
            val verified = FreeTurnVkSession.merge(rotated + session.cookies, userAgent) ?: return null
            return FreeTurnVkSession.Session(verified.cookies, verified.userAgent, runCatching {
                fetchProfile(token, userAgent)
            }.getOrNull())
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchProfile(token: String, userAgent: String): VkAccountProfile? {
        val connection = URI("https://api.vk.ru/method/users.get?v=5.282&client_id=6287487")
            .toURL().openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setRequestProperty("User-Agent", userAgent)
            val encoded = URLEncoder.encode(token, Charsets.UTF_8.name())
            connection.outputStream.use {
                it.write("access_token=$encoded&fields=screen_name,photo_200,photo_100,has_photo".toByteArray())
            }
            if (connection.responseCode !in 200..299) return null
            val body = connection.inputStream.use { readSubscriptionBody(it, null, limit = 64 * 1024) }
            return parseProfile(body.decodeToString())
        } finally {
            connection.disconnect()
        }
    }

    internal fun accepted(body: String): Boolean = accessToken(body) != null

    private fun accessToken(body: String): String? {
        val root = jsonObject(body) ?: return null
        if ((root["type"] as? JsonPrimitive)?.content != "okay") return null
        val data = root["data"] as? JsonObject ?: return null
        return (data["access_token"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
    }

    internal fun parseProfile(body: String): VkAccountProfile? {
        val root = jsonObject(body) ?: return null
        val user = (root["response"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        fun field(key: String) = (user[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        return VkAccountProfile.create(
            listOf(field("first_name"), field("last_name")).filter(String::isNotBlank).joinToString(" "),
            field("screen_name"),
            field("photo_200").ifBlank { field("photo_100") }
        )
    }

    private fun jsonObject(body: String): JsonObject? =
        runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
}
