package com.onetapvpn.ui

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.profiles.CatalogProfile
import com.onetapvpn.profiles.nextAvailableProfile
import com.onetapvpn.profiles.shouldSwitchProfile
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class ConnectionControlsTest {
    private val entries = (1L..3L).map { number ->
        CatalogProfile(UUID(0, number), ServerProfile(Engine.MIHOMO, "synthetic", "Server $number"))
    }

    @Test fun activeSelectionSwitchesOnlyToAnotherProfile() {
        val (first, second) = entries
        assertTrue(shouldSwitchProfile(true, first.id, first.id, second.id))
        assertFalse(shouldSwitchProfile(false, first.id, first.id, second.id))
        assertFalse(shouldSwitchProfile(true, first.id, second.id, first.id))
    }

    @Test fun notificationCyclesSkipsUnavailableAndNeverSelectsCurrent() {
        val (first, second, third) = entries
        assertEquals(third, nextAvailableProfile(entries, first.id) { it != second })
        assertEquals(first, nextAvailableProfile(entries, third.id) { true })
        assertNull(nextAvailableProfile(entries, first.id) { it == first })
        assertNull(nextAvailableProfile(emptyList(), null) { true })
    }

    @Test fun trafficUsesElapsedTimeAndTracksTotalsFromAttemptStart() {
        val baseline = TrafficSample(1000, 1000, 2000)
        val previous = TrafficSample(2000, 6000, 4000)
        val now = TrafficSample(2500, 11000, 5000)
        assertEquals(TrafficDisplay(10, 2, 10000, 3000), trafficDelta(baseline, previous, now))
        assertNull(trafficDelta(baseline, now, now))
        assertNull(trafficDelta(baseline, previous, now.copy(rx = 0)))
        assertNull(trafficDelta(baseline, previous, now.copy(tx = -1)))
        assertEquals(TrafficDisplay(10, 2, 5000, 1000), trafficDelta(previous, previous, now))
    }
}
