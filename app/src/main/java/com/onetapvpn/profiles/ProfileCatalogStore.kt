package com.onetapvpn.profiles

internal interface ProfileCatalogStore {
    suspend fun load(): CatalogResult<ProfileCatalog?>
    suspend fun save(catalog: ProfileCatalog): CatalogResult<Unit>
    suspend fun clear(): CatalogResult<Unit>
}
