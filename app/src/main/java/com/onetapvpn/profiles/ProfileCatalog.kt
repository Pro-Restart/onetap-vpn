package com.onetapvpn.profiles

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.FreeTurnMode
import java.util.UUID

internal data class CatalogProfile(
    val id: UUID,
    val profile: ServerProfile,
    val freeTurnMode: FreeTurnMode? = null
) {
    fun connectionConfig() = FreeTurnLinkParser.parse(profile.rawLink, freeTurnMode)

    fun variants(): List<CatalogProfile> {
        if (profile.engine != Engine.FREETURN) return listOf(this)
        val parsed = FreeTurnLinkParser.parse(profile.rawLink)
        val allowDirect = when (parsed) {
            is FreeTurnImport.Valid -> parsed.allowDirect
            is FreeTurnImport.RelayDraft -> parsed.allowDirect
            is FreeTurnImport.Invalid -> true
        }
        if (!allowDirect) return listOf(copy(freeTurnMode = FreeTurnMode.RELAY))
        if (freeTurnMode != null) return listOf(this)
        val originalMode = (parsed as? FreeTurnImport.Valid)?.profile?.mode ?: FreeTurnMode.RELAY
        return FreeTurnMode.entries.reversed().map { mode ->
            val variantId = if (mode == originalMode) id
                else UUID.nameUUIDFromBytes("$id:${mode.name}".toByteArray(Charsets.UTF_8))
            copy(id = variantId, freeTurnMode = mode)
        }
    }
}

internal data class ProfileCatalog(
    val entries: List<CatalogProfile> = emptyList(),
    val selectedId: UUID? = null,
    val subscriptionUrl: String? = null
) {
    val selected: CatalogProfile?
        get() = entries.firstOrNull { it.id == selectedId } ?: entries.firstOrNull()

    fun select(id: UUID): ProfileCatalog =
        if (entries.any { it.id == id }) copy(selectedId = id) else this

    fun updateSelected(previous: CatalogProfile, completed: ServerProfile): ProfileCatalog {
        if (selected != previous) return this
        return copy(
            entries = entries.map { entry ->
                if (entry.id == previous.id) entry.copy(profile = completed) else entry
            },
            selectedId = previous.id
        )
    }

    companion object {
        fun imported(profiles: List<ServerProfile>): ProfileCatalog {
            val entries = profiles.flatMap { CatalogProfile(UUID.randomUUID(), it).variants() }
            return ProfileCatalog(entries, entries.firstOrNull()?.id)
        }
    }
}

internal fun nextAvailableProfile(
    entries: List<CatalogProfile>,
    current: UUID?,
    available: (CatalogProfile) -> Boolean
): CatalogProfile? {
    val index = entries.indexOfFirst { it.id == current }
    return (entries.drop(index + 1).asSequence() + entries.take(index.coerceAtLeast(0)).asSequence())
        .firstOrNull(available)
}

internal fun shouldSwitchProfile(active: Boolean, current: UUID?, previous: UUID?, selected: UUID): Boolean =
    active && selected != current && (current != null || selected != previous)
