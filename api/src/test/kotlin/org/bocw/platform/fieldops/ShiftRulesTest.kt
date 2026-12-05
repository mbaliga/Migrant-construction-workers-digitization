package org.bocw.platform.fieldops

import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ShiftRulesTest {
    private val now = Instant.parse("2026-01-05T04:30:00Z")

    @Test
    fun `clock skew is strictly greater than five minutes in either direction`() {
        assertFalse(ShiftRules.clockSkewed(now.minusSeconds(300), now))
        assertTrue(ShiftRules.clockSkewed(now.minusSeconds(301), now))
        assertFalse(ShiftRules.clockSkewed(now.plusSeconds(300), now))
        assertTrue(ShiftRules.clockSkewed(now.plusMillis(300_001), now))
    }

    @Test
    fun `speed handles tiny and zero time deltas and accuracy`() {
        // 80 km in 20 min = 240 km/h
        assertEquals(240.0, ShiftRules.impliedSpeedKmh(80_000.0, 0.0, 0.0, Duration.ofMinutes(20)), 0.001)
        assertTrue(ShiftRules.impossibleTravel(80_000.0, 10.0, 10.0, Duration.ofMinutes(20)))
        // exactly at the limit is fine: 120 km/h for 1 h
        assertFalse(ShiftRules.impossibleTravel(120_000.0, 0.0, 0.0, Duration.ofHours(1)))
        assertTrue(ShiftRules.impossibleTravel(120_100.0, 0.0, 0.0, Duration.ofHours(1)))
        // zero / negative / sub-minute deltas are floored at 60 s: 50 m jitter in 0 s is not travel
        assertFalse(ShiftRules.impossibleTravel(50.0, 0.0, 0.0, Duration.ZERO))
        assertFalse(ShiftRules.impossibleTravel(50.0, 0.0, 0.0, Duration.ofSeconds(-5)))
        assertTrue(ShiftRules.impossibleTravel(5_000.0, 0.0, 0.0, Duration.ofMillis(1)))
        // accuracy radii are subtracted from the distance
        assertFalse(ShiftRules.impossibleTravel(2_100.0, 1_000.0, 1_000.0, Duration.ofSeconds(1)))
    }

    @Test
    fun `geofence buffer is capped`() {
        assertEquals(0.0, ShiftRules.geofenceBufferMetres(-3.0))
        assertEquals(30.0, ShiftRules.geofenceBufferMetres(30.0))
        assertEquals(100.0, ShiftRules.geofenceBufferMetres(5000.0))
    }
}
