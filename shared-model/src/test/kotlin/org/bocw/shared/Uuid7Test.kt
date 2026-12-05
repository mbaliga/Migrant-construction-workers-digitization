package org.bocw.shared

import org.bocw.shared.id.Uuid7
import org.bocw.shared.id.Uuid7Generator
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Uuid7Test {
    @Test
    fun formatVersionVariantAndTimestamp() {
        val gen = Uuid7Generator({ 1_700_000_000_123L }, Random(1))
        val id = gen.next()
        assertTrue(Uuid7.isValid(id), id)
        assertEquals('7', id[14])
        assertTrue(id[19] in "89ab")
        assertEquals(1_700_000_000_123L, Uuid7.timestampMillis(id))
    }

    @Test
    fun strictlyIncreasingWithinTheSameMillisecond() {
        val gen = Uuid7Generator({ 5_000L }, Random(7))
        val ids = List(3000) { gen.next() } // more than the 2048 headroom: spills into the next ms
        assertEquals(ids.sorted(), ids)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun staysMonotonicWhenClockGoesBackwards() {
        var now = 10_000L
        val gen = Uuid7Generator({ now }, Random(3))
        val a = gen.next()
        now = 9_000L
        val b = gen.next()
        assertTrue(b > a)
        assertEquals(10_000L, Uuid7.timestampMillis(b))
    }

    @Test
    fun orderedByTimeAcrossMilliseconds() {
        var now = 1_000L
        val gen = Uuid7Generator({ now }, Random(11))
        val ids = (1..50).map { now += 3; gen.next() }
        assertEquals(ids.sorted(), ids)
    }

    @Test
    fun deterministicWithInjectedRandomAndClock() {
        assertEquals(Uuid7Generator({ 42L }, Random(5)).next(), Uuid7Generator({ 42L }, Random(5)).next())
    }

    @Test
    fun rejectsOtherVersions() {
        assertFalse(Uuid7.isValid("550e8400-e29b-41d4-a716-446655440000"))
        assertNull(Uuid7.timestampMillis("not-a-uuid"))
        assertTrue(Uuid7.isValid(Uuid7.generate()))
    }
}
