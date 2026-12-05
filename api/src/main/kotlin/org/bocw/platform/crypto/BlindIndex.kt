package org.bocw.platform.crypto

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.bocw.shared.text.TextNormalizer
import org.bocw.shared.validation.Aadhaar
import org.bocw.shared.validation.Phone

/**
 * HMAC-SHA256 blind indexes for exact-match lookup of `_bidx` columns. Input is normalised with the shared-model
 * normalisers, so formatting variants of the same value collide on purpose. The key is the dedicated blind-index key
 * (not a worker data key) so a lookup works before the worker row, and its key, exist. Each index type has its own label
 * (domain separation): the same string in the phone and name indexes produces different hashes.
 */
class BlindIndex(keys: KeyService) {
    private val key = SecretKeySpec(keys.blindIndexKey(), "HmacSHA256")

    /** Returns null when [raw] cannot be normalised to a usable value. */
    fun phone(raw: String?): ByteArray? = raw?.let(Phone::forBlindIndex)?.let { hash("phone", it) }
    fun name(raw: String?): ByteArray? = raw?.let(TextNormalizer::nameForBlindIndex)?.takeIf { it.isNotEmpty() }?.let { hash("name", it) }
    fun rationCard(raw: String?): ByteArray? = raw?.let(TextNormalizer::rationCardForBlindIndex)?.takeIf { it.isNotEmpty() }?.let { hash("ration_card", it) }
    fun aadhaar(raw: String?): ByteArray? = raw?.let(Aadhaar::normalise)?.let { hash("aadhaar", it) }

    /** Generic entry point for other identifiers (token-style values such as eShram UAN, voter id). */
    fun token(label: String, raw: String?): ByteArray? =
        raw?.let(TextNormalizer::tokenForBlindIndex)?.takeIf { it.isNotEmpty() }?.let { hash(label, it) }

    /** Hash of an already-normalised value under [label]. */
    fun hash(label: String, normalised: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        mac.update("bocw-bidx/v1|$label|".toByteArray(Charsets.UTF_8))
        return mac.doFinal(normalised.toByteArray(Charsets.UTF_8))
    }

    companion object {
        fun equal(a: ByteArray?, b: ByteArray?): Boolean = a != null && b != null && MessageDigest.isEqual(a, b)
    }
}
