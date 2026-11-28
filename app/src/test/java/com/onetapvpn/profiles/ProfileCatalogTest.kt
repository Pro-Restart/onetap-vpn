package com.onetapvpn.profiles

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileCatalogTest {
    private val first = ServerProfile(Engine.TRUSTTUNNEL, "tt://synthetic", "Первый")
    private val second = ServerProfile(
        Engine.AMNEZIA_WG,
        "[Interface]\nDNS = 192.0.2.1\n[Peer]\nEndpoint = example.com:1234",
        "Multiline \"profile\""
    )

    @Test fun duplicateImportsHaveDifferentIdsAndUpdatePreservesIdentity() {
        val catalog = ProfileCatalog.imported(listOf(first, first))
        val (firstEntry, duplicate) = catalog.entries
        assertNotEquals(firstEntry.id, duplicate.id)
        val selected = catalog.select(duplicate.id)
        val updated = selected.updateSelected(duplicate, second)
        assertEquals(duplicate.id, updated.selected?.id)
        assertEquals(second, updated.selected?.profile)
        assertEquals(firstEntry, updated.entries.first())
        assertEquals(selected, selected.updateSelected(firstEntry, second))
    }

    @Test fun codecPreservesOrderAndExactSelectionEvenWithDuplicates() {
        val original = ProfileCatalog.imported(listOf(first, second, first))
        val selected = original.select(original.entries.last().id)
        assertEquals(CatalogResult.Success(selected), decode(encode(selected)))
        assertEquals(original.entries.last(), roundTrip(selected).selected)
    }

    @Test fun missingOrStaleSelectionFallsBackToFirstAndEmptyHasNoSelection() {
        val catalog = ProfileCatalog.imported(listOf(first, second))
        val missingField = encode(catalog).replace(
            "\"selectedProfileId\":\"${catalog.selectedId}\",", ""
        )
        val restored = (decode(missingField) as CatalogResult.Success).value
        assertEquals(catalog.entries.first(), restored.selected)
        assertEquals(catalog.entries.first(), roundTrip(catalog.copy(selectedId = UUID.randomUUID())).selected)
        assertEquals(ProfileCatalog(), roundTrip(ProfileCatalog()))
        assertNull(roundTrip(ProfileCatalog()).selected)
    }

    @Test fun malformedRecordsDuplicateIdsAndUnsupportedVersionsAreRejected() {
        val catalog = ProfileCatalog.imported(listOf(first, second))
        val duplicateId = encode(catalog).replace(
            catalog.entries.last().id.toString(), catalog.entries.first().id.toString()
        )
        val invalid = CatalogResult.Failure(CatalogError.INVALID_SNAPSHOT)
        assertEquals(invalid, decode("{"))
        assertEquals(invalid, decode("[]"))
        assertEquals(invalid, decode("""{"version":1,"profiles":{}}"""))
        assertEquals(invalid, decode(encode(catalog).replace("TRUSTTUNNEL", "UNKNOWN")))
        assertEquals(invalid, decode(duplicateId))
        assertEquals(
            CatalogResult.Failure(CatalogError.UNSUPPORTED_VERSION),
            decode("""{"version":2,"profiles":[]}""")
        )
    }

    private fun encode(catalog: ProfileCatalog) = ProfileCatalogCodec.encode(catalog)
    private fun decode(content: String) = ProfileCatalogCodec.decode(content)
    private fun roundTrip(catalog: ProfileCatalog) = (decode(encode(catalog)) as CatalogResult.Success).value
}
