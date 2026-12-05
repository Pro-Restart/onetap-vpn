package com.onetapvpn.engine

import com.onetapvpn.ui.TrafficDisplay
import com.onetapvpn.ui.TrafficSample
import com.onetapvpn.ui.trafficDelta
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow

internal data class SessionTraffic(val attemptId: Long, val display: TrafficDisplay?)

internal fun sampleTraffic(
    attemptId: Long,
    baseline: TrafficSample,
    isCurrent: () -> Boolean,
    sample: () -> TrafficSample
) = flow {
    var first = baseline
    var previous = sample()
    while (true) {
        delay(1_000)
        if (!isCurrent()) break
        val now = sample()
        val display = trafficDelta(first, previous, now)
        if (display == null) first = now
        previous = now
        emit(SessionTraffic(attemptId, display))
    }
}
