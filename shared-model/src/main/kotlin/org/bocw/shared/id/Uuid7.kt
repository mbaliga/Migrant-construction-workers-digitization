package org.bocw.shared.id

import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * UUIDv7 (RFC 9562): 48-bit unix-ms timestamp, version 7, a 12-bit counter in rand_a that keeps ids generated
 * within one millisecond strictly increasing, variant 10, 62 random bits.
 *
 * Time and randomness are injected so tests are deterministic. A generator is not synchronised (common code has no
 * locks): share one per thread or guard it; ids stay unique either way because of the 62 random bits.
 * The default random source is NOT cryptographic; UUIDs are identifiers, never secrets.
 */
class Uuid7Generator(
    private val clockMillis: () -> Long = Uuid7.systemClockMillis,
    private val random: Random = Random.Default,
) {
    private var lastMillis = -1L
    private var counter = 0

    fun nextBytes(): ByteArray {
        var ms = clockMillis()
        if (ms <= lastMillis) {
            ms = lastMillis // clock stalled or went backwards: stay monotonic
            counter++
            if (counter > 0xFFF) {
                ms++
                counter = freshCounter()
            }
        } else {
            counter = freshCounter()
        }
        lastMillis = ms
        require(ms in 0..0xFFFF_FFFF_FFFFL) { "timestamp out of 48-bit range" }

        val b = ByteArray(16)
        for (i in 0 until 6) b[i] = (ms shr (8 * (5 - i))).toByte()
        b[6] = (0x70 or (counter shr 8)).toByte()
        b[7] = counter.toByte()
        val tail = random.nextBytes(8)
        for (i in 0 until 8) b[8 + i] = tail[i]
        b[8] = ((b[8].toInt() and 0x3F) or 0x80).toByte()
        return b
    }

    fun next(): String = Uuid7.format(nextBytes())

    // Keep the top counter bit clear so a burst has 2048 values of headroom before spilling into the next ms.
    private fun freshCounter(): Int = random.nextInt(0x800)
}

object Uuid7 {
    @OptIn(ExperimentalTime::class)
    internal val systemClockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() }

    private val shared = Uuid7Generator()

    fun generate(): String = shared.next()

    fun format(bytes: ByteArray): String {
        require(bytes.size == 16) { "uuid needs 16 bytes" }
        val sb = StringBuilder(36)
        for (i in 0 until 16) {
            if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-')
            val v = bytes[i].toInt() and 0xFF
            sb.append(HEX[v shr 4]).append(HEX[v and 0xF])
        }
        return sb.toString()
    }

    private val PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

    fun isValid(text: String): Boolean = PATTERN.matches(text)

    /** Embedded unix-ms timestamp, or null when [text] is not a UUIDv7. */
    fun timestampMillis(text: String): Long? {
        if (!isValid(text)) return null
        return (text.substring(0, 8) + text.substring(9, 13)).toLong(16)
    }

    private const val HEX = "0123456789abcdef"
}
