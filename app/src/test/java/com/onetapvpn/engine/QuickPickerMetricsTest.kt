package com.onetapvpn.engine

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.ui.*
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.toList
import org.junit.Assert.*
import org.junit.Test

class QuickPickerMetricsTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun samplerWaitsOneSecondAndStopsPublishingWhenAttemptChanges() = runTest {
        val baseline = TrafficSample(0, 0, 0)
        val samples = sampleTraffic(7, baseline, { currentTime < 3_000 }) {
            when (currentTime) {
                0L -> baseline
                1_000L -> TrafficSample(1_000, 42_000, 1_000)
                else -> TrafficSample(currentTime, -1, -1)
            }
        }.toList()
        assertEquals(listOf(SessionTraffic(7, TrafficDisplay(42, 1, 42_000, 1_000)),
            SessionTraffic(7, null)), samples)
        assertEquals(3_000L, currentTime)
    }

    @Test fun onlyAnotherExistingProfileInTheSameAttemptCanSwitch() {
        val active = UUID.randomUUID()
        val other = UUID.randomUUID()
        val state = SessionState(SessionPhase.CONNECTED, 7L, catalogId = active)
        assertTrue(canPick(state, 7, other))
        assertFalse(canPick(state, 6, other))
        assertFalse(canPick(state, 7, active))
        assertFalse(canPick(state, 7, null))
        assertFalse(canPick(SessionState(), 7, other))
    }

    @Test fun speedRequiresCurrentCounters() {
        assertNull(notificationSpeed(null))
        assertEquals("↓ 42 КБ/с · ↑ 0 КБ/с (оценка приложения)",
            notificationSpeed(TrafficDisplay(42, 0, 42000, 0)))
    }

    @Test fun onlyExpectedHttpResponseMeasuresTheTunnel() {
        assertEquals(LatencyResult.Measured(27), httpLatency(204, 27))
        assertEquals(LatencyResult.Unavailable, httpLatency(302, 27))
        assertEquals(LatencyResult.Unavailable, httpLatency(200, 27))
    }

    @Test fun inactiveUdpProfilesWaitForConnection() {
        for (profile in listOf(ServerProfile(Engine.MIHOMO, "type: hysteria2", "Test"),
            ServerProfile(Engine.FREETURN, "", "Test"))) {
            assertEquals(LatencyResult.AfterConnection, measureProfileLatency(null, profile))
        }
        assertEquals(LatencyResult.Unavailable, measureProfileLatency(null,
            ServerProfile(Engine.MIHOMO, "type: vless", "Test")))
    }
}
