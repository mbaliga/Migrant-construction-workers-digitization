package org.bocw.platform.seed

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.SplittableRandom
import java.util.UUID
import kotlin.random.Random
import org.bocw.shared.id.Uuid7Generator

/** India Standard Time, fixed offset (no DST), used to turn seeded calendar dates into instants. */
val IST: ZoneOffset = ZoneOffset.ofHoursMinutes(5, 30)

fun LocalDate.atIst(hour: Int, minute: Int = 0): Instant = atTime(hour, minute).toInstant(IST)

/** SplitMix64 finaliser: turns (seed, a, b) into a well-mixed 64-bit value, so every entity has its own reproducible random stream. */
fun mix(seed: Long, a: Long, b: Long = 0): Long {
    var z = seed + a * -0x61c8864680b583ebL + b * -0x4498517a7b3558c5L
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    return z xor (z ushr 31)
}

fun rngFor(seed: Long, a: Long, b: Long = 0) = SplittableRandom(mix(seed, a, b))

/** Deterministic UUIDv7 for an entity: timestamp from [atMillis], random bits from the (seed, a, b) stream. */
fun uuid7(seed: Long, atMillis: Long, a: Long, b: Long = 0): UUID = UUID.fromString(
    Uuid7Generator(clockMillis = { atMillis }, random = Random(mix(seed, a, b))).next(),
)

class Site(val id: UUID, val district: SeedReference.District, val lat: Double, val lng: Double)

class Tech(
    val index: Int, val id: UUID, val code: String, val district: SeedReference.District, val deviceId: UUID, val key: DeviceKeyPair,
    val phone: String, val name: String,
)

/** Everything the per-chunk generator needs that is created once up front. */
class World(
    val seed: Long,
    val asOf: LocalDate,
    val techs: List<Tech>,
    val techsByDistrict: Map<String, List<Tech>>,
    val sitesByDistrict: Map<String, List<Site>>,
) {
    fun shiftWorks(techIndex: Int, day: LocalDate): Boolean =
        day.dayOfWeek != java.time.DayOfWeek.SUNDAY && rngFor(seed, 7_000_000L + techIndex, day.toEpochDay()).nextDouble() < 0.92

    /** Id of the tech's shift on [day] (only meaningful when [shiftWorks]). */
    fun shiftId(techIndex: Int, day: LocalDate): UUID = uuid7(seed, day.atIst(8, 30).toEpochMilli(), 8_000_000L + techIndex, day.toEpochDay())
}
