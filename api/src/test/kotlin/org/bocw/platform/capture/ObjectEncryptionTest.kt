package org.bocw.platform.capture

import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.bocw.platform.capture.storage.ObjectDeletions
import org.bocw.platform.crypto.KeyService
import org.bocw.platform.crypto.ObjectCipher
import org.bocw.platform.jobs.ClaimedJob
import org.bocw.platform.jobs.JobFailure
import org.bocw.platform.jobs.JobKind
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/**
 * Stored objects are encrypted by the api (review rep5 §7 #1-#2): staging upload -> sealed object under a per-object key wrapped by the
 * worker (or bundle) key -> decrypted only for the ml-worker holding the job's lease; attach re-wraps; erasure shreds keys first and
 * queues a retried deletion. Assertions compare bytes and ids only (no personal data in output).
 */
class ObjectEncryptionTest : CaptureTestBase() {
    @Autowired lateinit var keyService: KeyService
    @Autowired lateinit var deletions: ObjectDeletions

    private fun scanRow(bundleId: UUID) = owner.queryForMap("SELECT id, object_key, content_dek_enc FROM document_scan WHERE bundle_id = ? ORDER BY id LIMIT 1", bundleId)
    private fun ocrJobOf(bundleId: UUID) = claimFor(bundleId, listOf("ocr")).single()

    private fun contains(haystack: ByteArray, needle: ByteArray) = String(haystack, Charsets.ISO_8859_1).contains(String(needle, Charsets.ISO_8859_1))

    @Suppress("UNUSED_PARAMETER")
    private fun deletionJobs(after: java.sql.Timestamp) = owner.queryForList("SELECT id, payload::text AS payload FROM job WHERE kind = 'object_delete' ORDER BY created_at")

    private fun runDeletion(row: Map<String, Any?>) = deletions.handle(
        ClaimedJob(row["id"] as UUID, JobKind.OBJECT_DELETE, null, mapper.readTree(row["payload"] as String), 1, 12, java.time.Instant.now().plusSeconds(60)),
    )

    @Test
    fun `uploads are sealed under a per-object key, the staging copy is removed and only the lease holder gets the plaintext`() {
        val fx = fixture()
        val s = scan("bocw_form_page1")
        val v = voice("bho")
        val spec = BundleSpec(scans = listOf(s), voices = listOf(v))
        createBundle(fx, spec); uploadAll(spec)
        assertEquals(200, completeUploads(fx, spec.id).response.status)

        val row = scanRow(spec.id)
        val key = row["object_key"] as String
        assertTrue(key.startsWith("bundles/${spec.id}/scan/${s.id}~"), "a fresh sealed key per seal")
        val stored = s3.get(key)!!
        assertTrue(ObjectCipher.isSealed(stored)); assertFalse(contains(stored, s.bytes), "no plaintext at rest")
        assertNull(s3.get(staged(spec.id, "scan", s.id)), "the plaintext staging copy is gone")
        assertNull(s3.get("bundles/${spec.id}/scan/${s.id}"), "nothing at the base key")
        assertEquals("bundle" to "bundle", keyInfoOf(row["content_dek_enc"] as ByteArray), "no worker yet: the bundle key wraps the object key")

        val job = ocrJobOf(spec.id)
        val id = job["job_id"].asText()
        val ok = content(id)
        assertEquals(200, ok.response.status)
        assertArrayEquals(s.bytes, ok.response.contentAsByteArray)
        assertEquals("image/png", ok.response.contentType)
        assertTrue(ok.response.getHeader("Cache-Control")!!.contains("no-store"))
        assertEquals(1, bundleAuditOfJob("job.content_read", id))

        assertEquals(403, content(id, worker = null).response.status, "the claiming worker id is required")
        assertEquals(403, content(id, worker = "someone-else").response.status, "another worker's lease")
        assertEquals(401, content(id, token = null).response.status)
        assertEquals(401, content(id, token = "wrong").response.status)
        assertEquals(404, content(UUID.randomUUID().toString()).response.status)
        assertEquals(204, result(id, ocrResultBody(listOf(Triple("worker.phone", "9000000000", 0.99)))).response.status)
        assertEquals(409, content(id).response.status, "a finished job serves nothing")

        val asr = claimFor(spec.id, listOf("asr")).single()
        assertArrayEquals(v.bytes, content(asr["job_id"].asText()).response.contentAsByteArray)
        // a tampered object is never served
        val vKey = owner.queryForObject("SELECT audio_object_key FROM voice_note WHERE id = ?", String::class.java, v.id)!!
        val blob = s3.get(vKey)!!.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        s3.put(vKey, blob, "application/octet-stream")
        assertEquals(410, content(asr["job_id"].asText()).response.status)
    }

    private fun bundleAuditOfJob(action: String, jobId: String): Int =
        owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_id = ?::uuid", Int::class.java, action, jobId)!!

    @Test
    fun `attach re-wraps only the object keys and a crypto-shred makes the content unavailable at once`() {
        val fx = fixture()
        val s = scan("bocw_form_page1")
        val spec = BundleSpec(scans = listOf(s))
        createBundle(fx, spec); uploadAll(spec); completeUploads(fx, spec.id)
        val before = scanRow(spec.id)
        val objectBefore = s3.get(before["object_key"] as String)!!

        val worker = newWorker(region = fx.region)
        assertEquals(200, attach(spec.id, techTok(fx), worker).response.status)
        val after = scanRow(spec.id)
        assertEquals(before["object_key"], after["object_key"], "the object is not rewritten")
        assertArrayEquals(objectBefore, s3.get(after["object_key"] as String))
        assertEquals("worker" to "worker_data", keyInfoOf(after["content_dek_enc"] as ByteArray))

        val id = ocrJobOf(spec.id)["job_id"].asText()
        assertArrayEquals(s.bytes, content(id).response.contentAsByteArray)
        allChecks(worker); keyService.destroyKeys(worker)
        assertEquals(410, content(id).response.status, "shredded: the object is unreadable although it still exists")
        assertNotNull(s3.get(after["object_key"] as String))
    }

    @Test
    fun `concurrent completions commit one sealed object per file and leave no orphan`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan("bocw_form_page1")), voices = listOf(voice()))
        createBundle(fx, spec); uploadAll(spec)
        val pool = Executors.newFixedThreadPool(4)
        val barrier = CyclicBarrier(4)
        (1..4).map { pool.submit<Int> { barrier.await(); completeUploads(fx, spec.id).response.status } }.forEach { assertEquals(200, it.get(60, TimeUnit.SECONDS)) }
        pool.shutdown()
        val committed = owner.queryForList(
            "SELECT object_key FROM document_scan WHERE bundle_id = ? UNION ALL SELECT audio_object_key FROM voice_note WHERE bundle_id = ?", String::class.java, spec.id, spec.id,
        ).toSet()
        assertEquals(committed, s3.keys().filter { it.startsWith("bundles/${spec.id}/") }.toSet(), "losers' sealed objects were removed")
        assertTrue(s3.keys().none { it.startsWith("incoming/bundles/${spec.id}/") })
    }

    @Test
    fun `worker erasure destroys keys first, then queues a retried deletion of every object`() {
        val fx = fixture()
        val worker = newWorker(region = fx.region)
        val s = scan("bocw_form_page1")
        val spec = BundleSpec(workerId = worker, scans = listOf(s), voices = listOf(voice()))
        createBundle(fx, spec); uploadAll(spec); completeUploads(fx, spec.id)
        val keys = owner.queryForList(
            "SELECT object_key FROM document_scan WHERE bundle_id = ? UNION ALL SELECT audio_object_key FROM voice_note WHERE bundle_id = ?", String::class.java, spec.id, spec.id,
        )
        assertEquals(2, keys.size); assertTrue(keys.all { s3.get(it) != null })
        val since = owner.queryForObject("SELECT now()", java.sql.Timestamp::class.java)!!

        twoChecks(worker)
        val res = mvc.perform(post("/v1/admin/workers/$worker/erase").contentType(MediaType.APPLICATION_JSON).content("""{"reason":"DPDP erasure request"}""")
            .header("Authorization", "Bearer ${superToken()}")).andReturn()
        assertEquals(200, res.response.status, res.response.contentAsString)
        val body = json(res)
        assertTrue(body["keys_destroyed"].asInt() >= 1)
        assertTrue(body["objects_queued"].asInt() >= keys.size)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM data_key WHERE owner_id = ? AND destroyed_at IS NULL", Int::class.java, worker))
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM document_scan WHERE bundle_id = ? AND content_dek_enc IS NOT NULL", Int::class.java, spec.id))

        val jobs = deletionJobs(since).filter { r -> keys.any { (r["payload"] as String).contains(it) } }
        assertEquals(1, jobs.size, "one queued deletion, committed with the erasure")
        val payload = mapper.readTree(jobs[0]["payload"] as String)
        val queued = payload["keys"].map { it.asText() }.toSet()
        assertTrue(queued.containsAll(keys)); assertTrue(queued.contains(staged(spec.id, "scan", s.id)) && queued.contains("bundles/${spec.id}/scan/${s.id}"))
        assertEquals("worker_erasure", payload["reason"].asText())

        // the store is down for one key: the attempt fails (retried by the queue with backoff), the next one finishes
        s3.failDeletes[keys[0]] = 1000
        assertThrows<JobFailure> { runDeletion(jobs[0]) }
        s3.failDeletes.remove(keys[0])
        runDeletion(jobs[0])
        assertTrue(keys.all { s3.get(it) == null }, "every object is gone")
        assertTrue(owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'worker.erase.objects_queued' AND entity_id = ?", Int::class.java, worker)!! >= 1)
    }

    @Test
    fun `a bundle never linked to a worker is erased by shredding its key and queueing its objects`() {
        val fx = fixture()
        val s = scan("bocw_form_page1")
        val spec = BundleSpec(scans = listOf(s), fields = listOf(Triple("worker.full_name", "Unlinked Person", "typed")))
        createBundle(fx, spec); uploadAll(spec); completeUploads(fx, spec.id)
        val key = scanRow(spec.id)["object_key"] as String
        val jobId = ocrJobOf(spec.id)["job_id"].asText()
        val since = owner.queryForObject("SELECT now()", java.sql.Timestamp::class.java)!!

        fun erase(id: UUID, token: String, reason: String = "retention expired") = mvc.perform(post("/v1/admin/bundles/$id/erase").contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(mapOf("reason" to reason))).header("Authorization", "Bearer $token")).andReturn()

        assertEquals(403, erase(spec.id, techTok(fx)).response.status)
        assertEquals(422, erase(spec.id, superToken(), reason = "").response.status)
        val r = erase(spec.id, superToken())
        assertEquals(200, r.response.status, r.response.contentAsString)
        assertTrue(json(r)["keys_destroyed"].asInt() >= 1)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM data_key WHERE owner_type = 'bundle' AND owner_id = ? AND destroyed_at IS NULL", Int::class.java, spec.id))
        assertNotNull(owner.queryForObject("SELECT deleted_at FROM capture_bundle WHERE id = ?", java.sql.Timestamp::class.java, spec.id))
        assertEquals("dead", owner.queryForObject("SELECT status FROM job WHERE id = ?::uuid", String::class.java, jobId))
        val job = deletionJobs(since).single { (it["payload"] as String).contains(key) }
        runDeletion(job)
        assertNull(s3.get(key))
        assertEquals(0, json(erase(spec.id, superToken()))["keys_destroyed"].asInt(), "idempotent")
        assertEquals(404, erase(UUID.randomUUID(), superToken()).response.status)

        val worker = newWorker(region = fx.region)
        val linked = BundleSpec(workerId = worker, scans = listOf(scan()))
        createBundle(fx, linked)
        assertEquals(409, erase(linked.id, superToken()).response.status, "linked bundles are erased with their worker")
    }
}
