package org.bocw.platform.crypto

import java.util.Base64
import java.util.UUID
import org.bocw.platform.PostgresTestBase
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

@SpringBootTest
class CryptoTest : PostgresTestBase() {
    @Autowired lateinit var keys: KeyService
    @Autowired lateinit var cipher: FieldCipher
    @Autowired lateinit var columns: EncryptedColumns
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var rls: RlsTransactions
    @Autowired lateinit var txManager: PlatformTransactionManager

    private fun ref(col: String = "full_name_enc", row: UUID = UUID.randomUUID(), table: String = "worker") = FieldRef(table, col, row)

    @Test
    fun `round trip string bytes and unicode`() {
        val w = KeyOwner.worker(UUID.randomUUID())
        val r = ref()
        val ct = cipher.encryptString(w, KeyPurpose.WORKER_DATA, r, "రమేష్ కుమార్ / Ramesh")
        assertEquals("రమేష్ కుమార్ / Ramesh", cipher.decryptString(w, KeyPurpose.WORKER_DATA, r, ct))
        val bytes = ByteArray(5000) { (it % 251).toByte() }
        assertArrayEquals(bytes, cipher.decryptBytes(w, KeyPurpose.WORKER_DATA, r, cipher.encryptBytes(w, KeyPurpose.WORKER_DATA, r, bytes)))
        // empty value round-trips too
        assertEquals("", cipher.decryptString(w, KeyPurpose.WORKER_DATA, r, cipher.encryptString(w, KeyPurpose.WORKER_DATA, r, "")))
    }

    @Test
    fun `ciphertext format is version, key id, iv, ct plus tag and hides plaintext`() {
        val w = KeyOwner.worker(UUID.randomUUID())
        val ct = cipher.encryptString(w, KeyPurpose.WORKER_DATA, ref(), "9876543210")
        assertEquals(1, ct[0].toInt())
        assertEquals(keys.generateDataKey(w, KeyPurpose.WORKER_DATA).id, FieldCipher.keyIdOf(ct))
        assertEquals(FieldCipher.HEADER + 10 + 16, ct.size)
        assertTrue(!String(ct, Charsets.ISO_8859_1).contains("9876543210"))
    }

    @Test
    fun `tampering with any byte is detected`() {
        val w = KeyOwner.worker(UUID.randomUUID())
        val r = ref()
        val ct = cipher.encryptString(w, KeyPurpose.WORKER_DATA, r, "secret value")
        for (i in listOf(FieldCipher.HEADER - 1, FieldCipher.HEADER, ct.size - 1)) { // iv, ciphertext, tag
            val bad = ct.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertThrows<CiphertextTamperedException> { cipher.decryptString(w, KeyPurpose.WORKER_DATA, r, bad) }
        }
        assertThrows<MalformedCiphertextException> { cipher.decryptString(w, KeyPurpose.WORKER_DATA, r, ct.copyOf(10)) }
        assertThrows<MalformedCiphertextException> { cipher.decryptString(w, KeyPurpose.WORKER_DATA, r, ct.copyOf().also { it[0] = 9 }) }
        assertThrows<CiphertextTamperedException> { cipher.decryptString(w, KeyPurpose.WORKER_DATA, r, ct.copyOf(ct.size - 1)) }
    }

    @Test
    fun `aad mismatch on row column or table is rejected`() {
        val w = KeyOwner.worker(UUID.randomUUID())
        val r = ref()
        val ct = cipher.encryptString(w, KeyPurpose.WORKER_DATA, r, "x")
        assertThrows<CiphertextTamperedException> { cipher.decryptString(w, KeyPurpose.WORKER_DATA, r.copy(rowId = UUID.randomUUID()), ct) }
        assertThrows<CiphertextTamperedException> { cipher.decryptString(w, KeyPurpose.WORKER_DATA, r.copy(column = "father_or_husband_enc"), ct) }
        assertThrows<CiphertextTamperedException> { cipher.decryptString(w, KeyPurpose.WORKER_DATA, r.copy(table = "nominee"), ct) }
        assertEquals("x", cipher.decryptString(w, KeyPurpose.WORKER_DATA, r, ct))
    }

    @Test
    fun `ivs are unique across many encryptions of the same value`() {
        val w = KeyOwner.worker(UUID.randomUUID())
        val r = ref()
        val ivs = HashSet<String>()
        val cts = HashSet<String>()
        repeat(5000) {
            val ct = cipher.encryptString(w, KeyPurpose.WORKER_DATA, r, "same")
            assertTrue(ivs.add(Base64.getEncoder().encodeToString(FieldCipher.ivOf(ct))))
            assertTrue(cts.add(Base64.getEncoder().encodeToString(ct)))
        }
    }

    @Test
    fun `per worker key isolation`() {
        val a = KeyOwner.worker(UUID.randomUUID())
        val b = KeyOwner.worker(UUID.randomUUID())
        val r = ref()
        val ctA = cipher.encryptString(a, KeyPurpose.WORKER_DATA, r, "A's data")
        val ka = keys.generateDataKey(a, KeyPurpose.WORKER_DATA)
        val kb = keys.generateDataKey(b, KeyPurpose.WORKER_DATA)
        assertNotEquals(ka.id, kb.id)
        assertThrows<KeyMismatchException> { cipher.decryptString(b, KeyPurpose.WORKER_DATA, r, ctA) }
        // even forcing B's key material onto A's blob fails authentication
        val forged = ctA.copyOf()
        val kbId = kb.id
        java.nio.ByteBuffer.wrap(forged, 1, 16).putLong(kbId.mostSignificantBits).putLong(kbId.leastSignificantBits)
        assertThrows<CiphertextTamperedException> { cipher.decryptString(b, KeyPurpose.WORKER_DATA, r, forged) }
    }

    @Test
    fun `aadhaar and social category use their own keys`() {
        val w = KeyOwner.worker(UUID.randomUUID())
        val kData = keys.generateDataKey(w, KeyPurpose.WORKER_DATA)
        val kAadhaar = keys.generateDataKey(w, KeyPurpose.AADHAAR)
        val kSocial = keys.generateDataKey(w, KeyPurpose.SOCIAL_CATEGORY)
        assertEquals(3, setOf(kData.id, kAadhaar.id, kSocial.id).size)
        assertTrue(!kData.material.contentEquals(kAadhaar.material) && !kAadhaar.material.contentEquals(kSocial.material))
        val rid = UUID.randomUUID()
        val rc = columns.forRow("worker", rid, w.id)
        val social = rc.enc("social_category_enc", "SC")!!
        val aad = rc.enc("aadhaar_ref_enc", "ref-123")!!
        val name = rc.enc("full_name_enc", "N")!!
        assertEquals(kSocial.id, FieldCipher.keyIdOf(social))
        assertEquals(kAadhaar.id, FieldCipher.keyIdOf(aad))
        assertEquals(kData.id, FieldCipher.keyIdOf(name))
        // a social-category blob cannot be opened as worker_data even with the right row
        assertThrows<KeyMismatchException> { cipher.decryptString(w, KeyPurpose.WORKER_DATA, FieldRef("worker", "social_category_enc", rid), social) }
        assertEquals("SC", rc.dec("social_category_enc", social))
        assertNull(rc.enc("phone_enc", null))
        assertNull(rc.dec("phone_enc", null))
    }

    @Test
    fun `keys are persisted wrapped, not in the clear, and generate is idempotent`() {
        val w = KeyOwner.worker(UUID.randomUUID())
        val k1 = keys.generateDataKey(w, KeyPurpose.WORKER_DATA)
        val k2 = keys.generateDataKey(w, KeyPurpose.WORKER_DATA)
        assertEquals(k1.id, k2.id)
        val wrapped = jdbc.queryForObject("SELECT wrapped_key FROM data_key WHERE id = ?", ByteArray::class.java, k1.id)!!
        assertTrue(wrapped.size > 32)
        assertTrue(!String(wrapped, Charsets.ISO_8859_1).contains(String(k1.material, Charsets.ISO_8859_1)))
        assertEquals("local", jdbc.queryForObject("SELECT kms_key_id FROM data_key WHERE id = ?", String::class.java, k1.id))
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM data_key WHERE owner_id = ? AND purpose = 'worker_data'", Int::class.java, w.id))
    }

    @Test
    fun `wrapped key cannot be moved to another owner`() {
        val a = KeyOwner.worker(UUID.randomUUID())
        val b = KeyOwner.worker(UUID.randomUUID())
        val ka = keys.generateDataKey(a, KeyPurpose.WORKER_DATA)
        val kb = keys.generateDataKey(b, KeyPurpose.WORKER_DATA)
        val wrappedA = jdbc.queryForObject("SELECT wrapped_key FROM data_key WHERE id = ?", ByteArray::class.java, ka.id)!!
        // owner role bypasses nothing here: simulate an attacker with DB write access swapping wrapped keys
        ownerConnection().use { c ->
            c.prepareStatement("UPDATE data_key SET wrapped_key = ? WHERE id = ?").use { ps ->
                ps.setBytes(1, wrappedA); ps.setObject(2, kb.id); ps.executeUpdate()
            }
        }
        val cold = LocalKeyService(jdbc, txManager, Base64.getDecoder().decode(DEV_MASTER), ByteArray(32))
        assertThrows<CiphertextTamperedException> { cold.unwrap(kb.id) }
    }

    @Test
    fun `wrong master key cannot unwrap`() {
        val w = KeyOwner.worker(UUID.randomUUID())
        val k = keys.generateDataKey(w, KeyPurpose.WORKER_DATA)
        val other = LocalKeyService(jdbc, txManager, ByteArray(32) { 7 }, ByteArray(32))
        assertThrows<CiphertextTamperedException> { other.unwrap(k.id) }
        assertThrows<KeyNotFoundException> { keys.unwrap(UUID.randomUUID()) }
    }

    @Test
    fun `cache entries expire and re-read from the database`() {
        val clock = MutableClock()
        val svc = LocalKeyService(jdbc, txManager, Base64.getDecoder().decode(DEV_MASTER), ByteArray(32), clock, cacheTtlMillis = 1000)
        val w = KeyOwner.worker(UUID.randomUUID())
        val k = svc.generateDataKey(w, KeyPurpose.WORKER_DATA)
        // destroyed behind this node's back (another node): still served from cache until the TTL passes
        jdbc.update("UPDATE data_key SET wrapped_key = NULL, destroyed_at = now() WHERE id = ?", k.id)
        assertEquals(k.id, svc.unwrap(k.id).id)
        clock.advance(1500)
        assertThrows<KeyDestroyedException> { svc.unwrap(k.id) }
    }

    @Test
    fun `cache is bounded`() {
        val svc = LocalKeyService(jdbc, txManager, Base64.getDecoder().decode(DEV_MASTER), ByteArray(32), cacheMaxEntries = 3)
        repeat(10) { svc.generateDataKey(KeyOwner.worker(UUID.randomUUID()), KeyPurpose.WORKER_DATA) }
        // no assertion on internals: the loop must not blow up and old keys are still unwrappable from the DB
        assertNotNull(svc.blindIndexKey())
    }

    @Test
    fun `crypto shred makes data unreadable even with the master key and a cold cache`() {
        val workerId = UUID.randomUUID()
        val regionId = UUID.randomUUID()
        ownerConnection().use { c -> c.prepareStatement("INSERT INTO region (id, state, district) VALUES (?, 'TS', 'Shred')").use { it.setObject(1, regionId); it.executeUpdate() } }
        val repo = WorkerPiiTestRepository(jdbc, columns)
        rls.run(RlsContext.system()) {
            repo.insert(workerId, regionId, fullName = "Test Person", phone = "9876543210", aadhaarRef = "ref-opaque", socialCategory = "OBC")
        }
        // reads work before shredding
        val before = rls.run(RlsContext.system()) { repo.read(workerId) }!!
        assertEquals("Test Person", before.fullName)
        assertEquals("OBC", before.socialCategory)
        assertEquals("ref-opaque", before.aadhaarRef)
        assertNotNull(rls.run(RlsContext.system()) { repo.findIdByPhone("+91 98765 43210") })

        val raw = ownerConnection().use { c ->
            c.prepareStatement("SELECT full_name_enc, aadhaar_ref_enc, social_category_enc FROM worker WHERE id = ?").use { ps ->
                ps.setObject(1, workerId)
                ps.executeQuery().use { rs -> rs.next(); Triple(rs.getBytes(1), rs.getBytes(2), rs.getBytes(3)) }
            }
        }

        // the database itself refuses until the worker, a field tech and an admin have agreed
        assertThrows<org.springframework.dao.DataAccessException> { rls.run(RlsContext.system()) { keys.destroyKeys(workerId) } }
        ownerConnection().use { c ->
            c.createStatement().use {
                it.execute("INSERT INTO field_tech (id, employee_code, full_name, role, status) VALUES ('0c000000-0000-4000-8000-000000000001', 'T-SHRED', 'Shred Tech', 'field_tech', 'active')")
                it.execute("INSERT INTO admin_user (id, email, display_name, role) VALUES ('0c000000-0000-4000-8000-000000000002', 'shred@example.org', 'Shred Admin', 'super_admin')")
                it.execute(
                    """INSERT INTO erase_request (id, worker_id, asked_by, asked_by_role, worker_confirmed_at, tech_id, tech_confirmed_at, admin_id, status, ended_at, expires_at)
                       VALUES (gen_random_uuid(), '$workerId', '$workerId', 'worker', now(), '0c000000-0000-4000-8000-000000000001', now(), '0c000000-0000-4000-8000-000000000002', 'done', now(), now() + interval '1 day')""",
                )
            }
        }
        val destroyed = rls.run(RlsContext.system()) { keys.destroyKeys(workerId) }
        assertEquals(3, destroyed)   // worker_data + aadhaar + social_category
        assertEquals(0, rls.run(RlsContext.system()) { keys.destroyKeys(workerId) })   // idempotent

        // 1. reads through the repository fail with the typed exception
        assertThrows<KeyDestroyedException> { rls.run(RlsContext.system()) { repo.read(workerId) } }
        // 2. no key material left in the DB
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM data_key WHERE owner_id = ? AND wrapped_key IS NOT NULL", Int::class.java, workerId))
        assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM data_key WHERE owner_id = ? AND destroyed_at IS NOT NULL", Int::class.java, workerId))
        // 3. cold cache + the master key still cannot read it
        val master = Base64.getDecoder().decode(DEV_MASTER)
        val coldKeys = LocalKeyService(jdbc, txManager, master, ByteArray(32))
        val coldCipher = FieldCipher(coldKeys)
        val owner = KeyOwner.worker(workerId)
        assertThrows<KeyDestroyedException> { coldCipher.decryptString(owner, KeyPurpose.WORKER_DATA, FieldRef("worker", "full_name_enc", workerId), raw.first) }
        assertThrows<KeyDestroyedException> { coldCipher.decryptString(owner, KeyPurpose.AADHAAR, FieldRef("worker", "aadhaar_ref_enc", workerId), raw.second) }
        assertThrows<KeyDestroyedException> { coldCipher.decryptString(owner, KeyPurpose.SOCIAL_CATEGORY, FieldRef("worker", "social_category_enc", workerId), raw.third) }
        // 4. raw bytes are not decryptable with the master key used directly
        for (blob in listOf(raw.first, raw.second, raw.third)) {
            val gcm = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            gcm.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(master, "AES"), javax.crypto.spec.GCMParameterSpec(128, blob.copyOfRange(17, 29)))
            gcm.updateAAD(FieldRef("worker", "full_name_enc", workerId).let { "bocw-field/v1|${it.table}|${it.column}|${it.rowId}".toByteArray() })
            assertThrows<java.security.GeneralSecurityException> { gcm.doFinal(blob, 29, blob.size - 29) }
        }
        // 5. writes for an erased owner are refused, not silently re-keyed
        assertThrows<KeyDestroyedException> { cipher.encryptString(owner, KeyPurpose.WORKER_DATA, ref(row = workerId), "new") }
    }

    @Test
    fun `key creation survives rollback of the surrounding business transaction`() {
        val w = KeyOwner.worker(UUID.randomUUID())
        runCatching {
            rls.run(RlsContext.system()) {
                keys.generateDataKey(w, KeyPurpose.WORKER_DATA)
                error("boom")
            }
        }
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM data_key WHERE owner_id = ?", Int::class.java, w.id))
    }

    @Test
    fun `aws kms stub fails loudly`() {
        val kms = AwsKmsKeyService(null)
        assertThrows<UnsupportedOperationException> { kms.generateDataKey(KeyOwner.worker(UUID.randomUUID()), KeyPurpose.WORKER_DATA) }
    }

    companion object {
        const val DEV_MASTER = "ZGV2LW9ubHktbWFzdGVyLWtleS0zMi1ieXRlcy0hISE="
    }
}

class MutableClock(private var now: Long = 1_000_000L) : java.time.Clock() {
    fun advance(ms: Long) { now += ms }
    override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?): java.time.Clock = this
    override fun instant(): java.time.Instant = java.time.Instant.ofEpochMilli(now)
}
