package org.bocw.platform.crypto

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BlindIndexTest {
    private class FixedKeys(val key: ByteArray) : KeyService {
        override fun generateDataKey(owner: KeyOwner, purpose: KeyPurpose): DataKey = error("unused")
        override fun unwrap(keyId: UUID): DataKey = error("unused")
        override fun destroyKeys(ownerId: UUID): Int = error("unused")
        override fun blindIndexKey(): ByteArray = key
    }

    private val bi = BlindIndex(FixedKeys(ByteArray(32) { it.toByte() }))

    @Test
    fun `deterministic and 32 bytes`() {
        val a = bi.phone("9876543210")!!
        assertEquals32(a)
        assertArrayEquals(a, bi.phone("9876543210"))
    }

    private fun assertEquals32(b: ByteArray) = assertTrue(b.size == 32)

    @Test
    fun `phone formats that normalise equal collide`() {
        val base = bi.phone("9876543210")
        for (v in listOf("+91 98765 43210", "+919876543210", "09876543210", "91-9876543210", "0091 9876543210")) {
            assertArrayEquals(base, bi.phone(v), v)
        }
        assertFalse(BlindIndex.equal(base, bi.phone("9876543211")))
    }

    @Test
    fun `name normalisation ignores case spacing and honorifics but not different names`() {
        val base = bi.name("Ramesh Kumar")
        assertArrayEquals(base, bi.name("  RAMESH   kumar "))
        assertArrayEquals(base, bi.name("Sri Ramesh Kumar garu"))
        assertFalse(BlindIndex.equal(base, bi.name("Ramesh Kumari")))
    }

    @Test
    fun `aadhaar spacing variants collide, invalid input yields null`() {
        val base = bi.aadhaar("2345 6789 0124") ?: bi.aadhaar("234567890124")
        assertNotNull(base)
        assertArrayEquals(base, bi.aadhaar("234567890124"))
        assertArrayEquals(base, bi.aadhaar("2345-6789-0124"))
        assertNull(bi.aadhaar("1234"))
        assertNull(bi.phone("not a phone"))
        assertNull(bi.name(null))
    }

    @Test
    fun `labels separate index domains and keys separate deployments`() {
        assertFalse(BlindIndex.equal(bi.hash("phone", "x"), bi.hash("name", "x")))
        val other = BlindIndex(FixedKeys(ByteArray(32) { (it + 1).toByte() }))
        assertFalse(BlindIndex.equal(bi.phone("9876543210"), other.phone("9876543210")))
    }

    @Test
    fun `ration card normalisation`() {
        assertArrayEquals(bi.rationCard("wap 1234-567"), bi.rationCard("WAP1234567"))
    }
}
