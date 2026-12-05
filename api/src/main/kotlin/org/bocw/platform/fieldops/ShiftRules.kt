package org.bocw.platform.fieldops

import java.time.Duration
import java.time.Instant

/** Tunable thresholds and pure rule functions for shift events (documented in docs/signing.md and docs/DECISIONS.md). */
object ShiftRules {
    const val FLAG_CLOCK_SKEW = "clock_skew"
    const val FLAG_IMPOSSIBLE_TRAVEL = "impossible_travel"
    const val FLAG_MOCK_LOCATION = "mock_location"
    const val FLAG_OUT_OF_GEOFENCE = "out_of_geofence"

    /** |device_timestamp - server now| strictly greater than this raises `clock_skew`. */
    val CLOCK_SKEW_LIMIT: Duration = Duration.ofMinutes(5)

    /** Implied speed strictly above this between two consecutive events raises `impossible_travel`. */
    const val MAX_SPEED_KMH = 120.0

    /** Time deltas below this are treated as this long, so GPS jitter between near-simultaneous events cannot divide by ~0. */
    val MIN_TRAVEL_INTERVAL: Duration = Duration.ofSeconds(60)

    /** The reported accuracy radius widens the geofence by at most this many metres. */
    const val GEOFENCE_MAX_ACCURACY_BUFFER_M = 100.0

    /** Reported GPS accuracy above this is rejected as nonsense. */
    const val MAX_ACCURACY_M = 100_000.0

    fun clockSkewed(deviceAt: Instant, serverNow: Instant): Boolean =
        Duration.between(deviceAt, serverNow).abs() > CLOCK_SKEW_LIMIT

    /** Metres the geofence is widened by: the reported accuracy, capped. */
    fun geofenceBufferMetres(accuracyM: Double): Double = accuracyM.coerceIn(0.0, GEOFENCE_MAX_ACCURACY_BUFFER_M)

    /**
     * Speed in km/h needed to cover the distance between two fixes. Both fixes' accuracy radii are subtracted from the
     * measured distance first (the true points may be that much closer); the elapsed time is floored at [MIN_TRAVEL_INTERVAL].
     */
    fun impliedSpeedKmh(distanceM: Double, accuracyPrevM: Double, accuracyNowM: Double, elapsed: Duration): Double {
        val effectiveM = (distanceM - accuracyPrevM - accuracyNowM).coerceAtLeast(0.0)
        val seconds = maxOf(elapsed.toMillis().coerceAtLeast(0L), MIN_TRAVEL_INTERVAL.toMillis()) / 1000.0
        return effectiveM * 3.6 / seconds
    }

    fun impossibleTravel(distanceM: Double, accuracyPrevM: Double, accuracyNowM: Double, elapsed: Duration): Boolean =
        impliedSpeedKmh(distanceM, accuracyPrevM, accuracyNowM, elapsed) > MAX_SPEED_KMH
}
