package com.onetapvpn.profiles

// Keep the source in the same encrypted snapshot as its profiles and selection.
internal object SubscriptionRepository {
    fun replace(previous: ProfileCatalog, imported: ProfileCatalog, sourceUrl: String?): ProfileCatalog {
        if (sourceUrl == null || sourceUrl != previous.subscriptionUrl) {
            return imported.copy(subscriptionUrl = sourceUrl)
        }

        val existing = previous.entries.groupBy { it.identity(it.profile.rawLink) }
            .mapValues { (_, entries) -> ArrayDeque(entries.map(CatalogProfile::id)) }
        val entries = imported.entries.map { entry ->
            val id = existing[entry.identity(entry.profile.rawLink)]?.removeFirstOrNull()
            if (id == null) entry else entry.copy(id = id)
        }.toMutableList()
        val selected = previous.selected
        if (selected != null && entries.none { it.id == selected.id }) {
            // Some providers rotate credentials. Reuse the selection only if the name is unambiguous.
            val name = selected.identity(selected.profile.label)
            if (selected.profile.label.isNotBlank() &&
                previous.entries.count { it.identity(it.profile.label) == name } == 1
            ) {
                val index = entries.indices.singleOrNull { entries[it].identity(entries[it].profile.label) == name }
                if (index != null) entries[index] = entries[index].copy(id = selected.id)
            }
        }
        val selectedId = entries.firstOrNull { it.id == selected?.id }?.id ?: entries.firstOrNull()?.id
        return ProfileCatalog(entries, selectedId, sourceUrl)
    }

    private fun CatalogProfile.identity(value: String) = Triple(profile.engine, freeTurnMode, value)
}
