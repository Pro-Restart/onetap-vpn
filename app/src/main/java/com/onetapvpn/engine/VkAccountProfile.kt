package com.onetapvpn.engine

import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class VkAccountProfile(val name: String, val username: String, val avatarUrl: String?) {
    fun encode(): String = buildJsonObject {
        put("name", name)
        put("username", username)
        avatarUrl?.let { put("avatar", it) }
    }.toString()

    companion object {
        fun create(name: String, username: String, avatar: String): VkAccountProfile? {
            val cleanName = name.trim().filterNot(Char::isISOControl).take(160)
            val cleanUsername = username.trim().removePrefix("@").takeIf {
                it.matches(Regex("[A-Za-z0-9_.-]{1,64}"))
            }.orEmpty()
            if (cleanName.isEmpty() && cleanUsername.isEmpty()) return null
            val avatarUrl = runCatching {
                URI(avatar).takeIf { it.scheme == "https" && it.host != null && it.userInfo == null }
                    ?.toASCIIString()?.takeIf { it.length <= 2048 }
            }.getOrNull()
            return VkAccountProfile(cleanName, cleanUsername, avatarUrl)
        }

        fun decode(encoded: String): VkAccountProfile? {
            val json = runCatching { Json.parseToJsonElement(encoded) }.getOrNull() as? JsonObject ?: return null
            fun field(key: String) = (json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            return create(field("name"), field("username"), field("avatar"))
        }
    }
}
