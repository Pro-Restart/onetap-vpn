package com.onetapvpn.profiles

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import java.util.UUID
import com.onetapvpn.parser.FreeTurnMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal enum class CatalogError {
    INVALID_SNAPSHOT,
    UNSUPPORTED_VERSION,
    TOO_LARGE,
    STORAGE_UNAVAILABLE
}

internal sealed interface CatalogResult<out T> {
    data class Success<T>(val value: T) : CatalogResult<T>
    data class Failure(val error: CatalogError) : CatalogResult<Nothing>
}

internal object ProfileCatalogCodec {
    private const val VERSION = 1

    fun encode(catalog: ProfileCatalog): String = buildJsonObject {
        put("version", VERSION)
        put("selectedProfileId", catalog.selectedId?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
        catalog.subscriptionUrl?.let { put("subscriptionUrl", it) }
        put("profiles", buildJsonArray {
            catalog.entries.forEach { entry ->
                add(buildJsonObject {
                    put("id", entry.id.toString())
                    put("engine", entry.profile.engine.name)
                    put("rawLink", entry.profile.rawLink)
                    put("label", entry.profile.label)
                    entry.freeTurnMode?.let { put("freeTurnMode", it.name) }
                })
            }
        })
    }.toString()

    fun decode(content: String): CatalogResult<ProfileCatalog> {
        return try {
            val root = requireNotNull(Json.parseToJsonElement(content) as? JsonObject)
            val version = requireNotNull(root["version"] as? JsonPrimitive)
            require(!version.isString)
            val number = requireNotNull(version.intOrNull)
            if (number != VERSION) return CatalogResult.Failure(CatalogError.UNSUPPORTED_VERSION)

            val seen = mutableSetOf<UUID>()
            val entries = requireNotNull(root["profiles"] as? JsonArray).map { element ->
                val record = requireNotNull(element as? JsonObject)
                val id = parseId(record.string("id"))
                require(seen.add(id))
                val profile = ServerProfile(
                    Engine.valueOf(record.string("engine")),
                    record.string("rawLink"),
                    record.string("label")
                )
                CatalogProfile(id, profile, record["freeTurnMode"]?.let { FreeTurnMode.valueOf(record.string("freeTurnMode")) })
            }
            val selectedId = when (root["selectedProfileId"]) {
                null, JsonNull -> null
                else -> parseId(root.string("selectedProfileId"))
            }
            val subscriptionUrl = root["subscriptionUrl"]?.let { root.string("subscriptionUrl") }
            CatalogResult.Success(ProfileCatalog(entries.flatMap(CatalogProfile::variants), selectedId, subscriptionUrl))
        } catch (_: IllegalArgumentException) {
            CatalogResult.Failure(CatalogError.INVALID_SNAPSHOT)
        }
    }

    private fun JsonObject.string(name: String): String {
        val value = requireNotNull(get(name) as? JsonPrimitive)
        require(value.isString)
        return value.content
    }

    private fun parseId(value: String): UUID = UUID.fromString(value).also {
        require(it.toString().equals(value, ignoreCase = true))
    }
}
