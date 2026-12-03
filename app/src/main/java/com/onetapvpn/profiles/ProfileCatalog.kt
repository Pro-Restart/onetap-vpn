package com.onetapvpn.profiles

import com.onetapvpn.model.ServerProfile
import java.util.UUID

internal data class CatalogProfile(val id: UUID, val profile: ServerProfile)

internal data class ProfileCatalog(
    val entries: List<CatalogProfile> = emptyList(),
    val selectedId: UUID? = null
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
            val entries = profiles.map { CatalogProfile(UUID.randomUUID(), it) }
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
