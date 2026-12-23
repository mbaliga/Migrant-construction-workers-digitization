package org.bocw.platform.voice

import com.fasterxml.jackson.databind.JsonNode
import java.security.MessageDigest
import java.util.UUID
import org.bocw.platform.capture.CaptureTestBase
import org.bocw.platform.capture.hex
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.identity.RolePermissions
import org.bocw.platform.todayInIndia
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/**
 * Voice end to end against Postgres (Testcontainers) and the fake S3: phrase manifest + pre-render, public and worker clips through the
 * ml-worker contract (claim -> presigned PUT -> result), listen playlists, spoken questions, rate limits, consent, RLS and erasure.
 */
class VoiceTest : CaptureTestBase() {
    @Autowired lateinit var prerender: TtsPrerender
    @Autowired lateinit var deletions: org.bocw.platform.capture.storage.ObjectDeletions
    @Autowired lateinit var sweep: VoiceStagingSweep

    private val scholarship = UUID.fromString("018f4000-0000-7000-8000-000000000004")

    @BeforeEach
    fun retireVoiceJobs() {
        owner.update("UPDATE job SET status = 'dead', locked_by = NULL, locked_until = NULL WHERE kind IN ('tts', 'asr_query') AND status IN ('queued', 'running')")
    }

    // ---------------------------------------------------------------- helpers

    private fun workerTok(id: UUID) = jwt.issue(AuthenticatedPrincipal(id, Role.WORKER, emptyList(), RolePermissions.effective(Role.WORKER))).token

    private fun voiceConsent(worker: UUID) = owner.update(
        "INSERT INTO consent (id, worker_id, purpose, notice_version, language, given_at, method) VALUES (?, ?, 'voice_assist', 'v1', 'te', now(), 'app_tap')", UUID.randomUUID(), worker,
    )

    private fun call(path: String, token: String, body: Any? = null, lang: String? = null, ifNoneMatch: String? = null): MvcResult {
        val b = if (body == null) get(path) else post(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body))
        b.header("Authorization", "Bearer $token")
        lang?.let { b.header("Accept-Language", it) }
        ifNoneMatch?.let { b.header("If-None-Match", it) }
        return mvc.perform(b).andReturn()
    }

    private fun MvcResult.expect(status: Int): MvcResult { check(response.status == status) { "expected $status but was ${response.status}: ${response.contentAsString.take(500)}" }; return this }
    private fun MvcResult.body(): JsonNode = mapper.readTree(response.contentAsString)

    private fun claimVoice(kind: String, idField: String, id: String): JsonNode? {
        val r = claim(listOf(kind)).also { check(it.response.status == 200) { "claim ${it.response.status} ${it.response.contentAsString}" } }
        return json(r).firstOrNull { it["payload"][idField]?.asText() == id }
    }

    private fun objectKeyOf(url: String) = url.substringAfter(".test/").substringBefore('?')

    private fun ttsBody(bytes: ByteArray, sha: String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))): String {
        val golden = mapper.readTree(fixture("tts_result.sample.json")) as com.fasterxml.jackson.databind.node.ObjectNode
        (golden["tts"] as com.fasterxml.jackson.databind.node.ObjectNode).put("bytes", bytes.size).put("sha256", sha)
        return mapper.writeValueAsString(golden)
    }

    /** Plays the ml-worker for one clip: claim, PUT the audio, post the result. Returns the claimed payload. */
    private fun render(clipId: String, audio: ByteArray = "RIFF-fake-wav-$clipId".toByteArray()): JsonNode {
        val job = claimVoice("tts", "tts_clip_id", clipId) ?: error("tts job for clip not claimed")
        val p = job["payload"]
        s3.put(objectKeyOf(p["put_url"].asText()), audio, "audio/wav")
        result(job["job_id"].asText(), ttsBody(audio)).also { check(it.response.status == 204) { "result ${it.response.status} ${it.response.contentAsString}" } }
        return p
    }

    // ---------------------------------------------------------------- catalog + manifest

    @Test
    fun `manifest lists seeded phrases, te and hi are marked for review, since pages forward`() {
        val w = newWorker()
        val en = call("/v1/voice/phrases?lang=en", workerTok(w)).expect(200).body()
        val ids = en["phrases"].map { it["phrase_id"].asText() }.toSet()
        assertTrue(ids.containsAll(listOf("scheme.EDU_SCHOLARSHIP", "state.unlocks_on", "reason.unlock_wait", "listen.unlocks_on", "intent.call_ngo")), ids.toString())
        assertFalse(en["phrases"].first { it["phrase_id"].asText() == "state.active" }["needs_review"].asBoolean())
        val te = call("/v1/voice/phrases", workerTok(w), lang = "te-IN,en;q=0.5").expect(200).body()
        assertEquals("te", te["lang"].asText())
        assertTrue(te["phrases"].first { it["phrase_id"].asText() == "state.active" }["needs_review"].asBoolean())
        assertEquals(mapOf("date" to "date"), mapper.convertValue(te["phrases"].first { it["phrase_id"].asText() == "listen.unlocks_on" }["params_schema"], Map::class.java))
        val later = call("/v1/voice/phrases?lang=en&since=${en["cursor"].asText()}", workerTok(w)).expect(200).body()
        assertEquals(0, later["phrases"].size())
        call("/v1/voice/phrases?lang=fr", workerTok(w)).expect(422)
    }

    @Test
    fun `prerender queues a public clip per fixed phrase once, and the manifest serves it when ready`() {
        prerender.renderMissing()
        assertEquals(0, prerender.renderMissing(), "second run finds nothing missing")
        val missing = owner.queryForObject(
            """SELECT count(*) FROM tts_phrase p WHERE p.params_schema = '{}'::jsonb AND p.lang IN ('en','te','hi') AND p.deleted_at IS NULL
                 AND NOT EXISTS (SELECT 1 FROM tts_clip c WHERE c.scope = 'public' AND c.phrase_id = p.phrase_id AND c.lang = p.lang AND c.phrase_version = p.version)""",
            Int::class.java,
        )
        assertEquals(0, missing)
        val clipId = owner.queryForObject("SELECT id FROM tts_clip WHERE scope = 'public' AND phrase_id = 'ui.listen' AND lang = 'en' AND params = '{}'::jsonb ORDER BY created_at DESC LIMIT 1", UUID::class.java)!!
        owner.update("UPDATE job SET status = 'queued', run_after = now() - interval '1 hour' WHERE kind = 'tts' AND payload->>'tts_clip_id' = ?", clipId.toString())
        if (owner.queryForObject("SELECT status FROM tts_clip WHERE id = ?", String::class.java, clipId) != "ready") render(clipId.toString())
        val entry = call("/v1/voice/phrases?lang=en", workerTok(newWorker())).expect(200).body()["phrases"].first { it["phrase_id"].asText() == "ui.listen" }
        assertEquals("ready", entry["clip"]["status"].asText())
        assertTrue(entry["clip"]["url"].asText().contains("tts/public/"))
        assertEquals(64, entry["clip"]["cache_key_hex"].asText().length)
        owner.update("UPDATE job SET status = 'dead' WHERE kind = 'tts' AND status = 'queued'")
    }

    @Test
    fun `a phrase or scheme-name change re-queues the prerender job and syncs the spoken name`() {
        owner.update("UPDATE job SET status = 'dead' WHERE kind = 'tts_prerender' AND status IN ('queued', 'running')")
        withRls("super_admin") { c -> c.prepareStatement("UPDATE scheme SET names_i18n = names_i18n || '{\"te\": \"పిల్లల విద్యా ఉపకారవేతనం (మార్పు)\"}'::jsonb WHERE id = '$scholarship'").use { it.executeUpdate() }
            c.prepareStatement("SELECT text, version FROM tts_phrase WHERE phrase_id = 'scheme.EDU_SCHOLARSHIP' AND lang = 'te'").use { ps -> ps.executeQuery().use { rs -> rs.next(); assertTrue(rs.getString(1).contains("మార్పు")); assertTrue(rs.getInt(2) > 1) } }
            c.prepareStatement("SELECT count(*) FROM job WHERE kind = 'tts_prerender' AND status = 'queued'").use { ps -> ps.executeQuery().use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) } }
        }
        // the catalog refuses a parameter type that could carry personal data
        val bad = runCatching { owner.update("INSERT INTO tts_phrase (phrase_id, lang, text, params_schema) VALUES ('listen.hello', 'en', 'Hello {name}', '{\"name\":\"text\"}')") }
        assertTrue(bad.isFailure)
        // the app (non-privileged roles) cannot write the catalog
        val asWorker = runCatching { withRls("worker", userId = newWorker()) { c -> c.prepareStatement("INSERT INTO tts_phrase (phrase_id, lang, text) VALUES ('ui.x', 'en', 'x')").use { it.executeUpdate() } } }
        assertTrue(asWorker.isFailure)
    }

    // ---------------------------------------------------------------- public clips

    @Test
    fun `public clip - miss is queued, the ml-worker renders it through a presigned PUT, then hits share it`() {
        val w = newWorker()
        val date = todayInIndia().plusDays(400).toString()
        val req = mapOf("phrase_id" to "listen.unlocks_on", "params" to mapOf("date" to date), "lang" to "en")
        val first = call("/v1/voice/tts", workerTok(w), req).expect(202).body()
        assertEquals("queued", first["status"].asText())
        assertNull(first["url"].takeUnless { it.isNull })
        val clipId = first["clip_id"].asText()
        // object name and job row carry no clear text: an HMAC and ids only
        val row = owner.queryForMap("SELECT object_key, text, encode(cache_key, 'hex') AS k FROM tts_clip WHERE id = ?::uuid", clipId)
        assertEquals("tts/public/${row["k"]}.wav", row["object_key"])
        assertEquals("{\"tts_clip_id\": \"$clipId\"}", owner.queryForObject("SELECT payload::text FROM job WHERE kind = 'tts' AND payload->>'tts_clip_id' = ?", String::class.java, clipId))
        assertTrue((row["text"] as String).startsWith("It opens on "))

        val p = render(clipId)
        assertEquals(setOf("tts_clip_id", "text", "lang", "voice", "content_type", "put_url", "put_headers"), p.fieldNames().asSequence().toSet())
        assertEquals("audio/wav", p["put_headers"]["content-type"].asText())
        assertEquals(row["text"], p["text"].asText())

        val ready = call("/v1/voice/tts/$clipId", workerTok(w)).expect(200).body()
        assertEquals("ready", ready["status"].asText())
        assertTrue(ready["url"].asText().contains(row["object_key"] as String))
        // another worker asking for the same phrase + params gets the same clip, immediately
        val other = call("/v1/voice/tts", workerTok(newWorker()), req).expect(200).body()
        assertEquals(clipId, other["clip_id"].asText())
        // staff may use public phrases too
        assertEquals(200, call("/v1/voice/tts/$clipId", superToken()).response.status)
    }

    @Test
    fun `params are validated against the phrase schema`() {
        val t = workerTok(newWorker())
        fun codes(body: Map<String, Any?>) = call("/v1/voice/tts", t, body).expect(422).body()["errors"].map { it["field"].asText() + ":" + it["code"].asText() }
        assertEquals(listOf("params.date:params.required"), codes(mapOf("phrase_id" to "listen.unlocks_on", "lang" to "en")))
        assertEquals(listOf("params.date:params.invalid_date"), codes(mapOf("phrase_id" to "listen.unlocks_on", "params" to mapOf("date" to "Ramaiah"), "lang" to "en")))
        assertEquals(listOf("params.name:params.unknown"), codes(mapOf("phrase_id" to "state.active", "params" to mapOf("name" to "Sita"), "lang" to "en")))
        assertEquals(listOf("phrase_id:phrase_id_or_text_required"), codes(mapOf("lang" to "en")))
        call("/v1/voice/tts", t, mapOf("phrase_id" to "state.nope", "lang" to "en")).expect(404)
    }

    @Test
    fun `a result whose object is missing or different re-queues the job, a dead job marks the clip failed`() {
        val w = newWorker()
        val clipId = call("/v1/voice/tts", workerTok(w), mapOf("phrase_id" to "listen.amount", "params" to mapOf("amount" to 123457), "lang" to "hi")).expect(202).body()["clip_id"].asText()
        val job = claimVoice("tts", "tts_clip_id", clipId)!!
        assertEquals("hi", job["payload"]["lang"].asText())
        val audio = "real-bytes".toByteArray()
        s3.put(objectKeyOf(job["payload"]["put_url"].asText()), audio, "audio/wav")
        result(job["job_id"].asText(), ttsBody(audio, sha = "0".repeat(64))).also { assertEquals(204, it.response.status) }
        assertEquals("queued", owner.queryForObject("SELECT status FROM job WHERE id = ?::uuid", String::class.java, job["job_id"].asText()))
        assertEquals("queued", owner.queryForObject("SELECT status FROM tts_clip WHERE id = ?::uuid", String::class.java, clipId))
        // last attempt fails -> dead -> clip failed; asking again re-queues it
        owner.update("UPDATE job SET status = 'running', max_attempts = attempts WHERE id = ?::uuid", job["job_id"].asText())
        result(job["job_id"].asText(), """{"status":"failed","error":"engine down","ocr":null,"asr":null}""").also { assertEquals(204, it.response.status) }
        assertEquals("failed", owner.queryForObject("SELECT status FROM tts_clip WHERE id = ?::uuid", String::class.java, clipId))
        assertEquals("failed", call("/v1/voice/tts/$clipId", workerTok(w)).expect(200).body()["status"].asText())
        assertEquals(202, call("/v1/voice/tts", workerTok(w), mapOf("phrase_id" to "listen.amount", "params" to mapOf("amount" to "123457"), "lang" to "hi")).response.status)
        // a tts result without the tts section is a bad body
        val again = claimVoice("tts", "tts_clip_id", clipId)!!
        assertEquals(422, result(again["job_id"].asText(), """{"status":"done","error":null,"ocr":null,"asr":null}""").response.status)
    }

    // ---------------------------------------------------------------- worker clips

    @Test
    fun `worker clip - needs voice_assist, text only encrypted, private to the worker`() {
        val w = newWorker()
        val text = "Nominee Fakename Testperson, share 100 percent"
        val req = mapOf("text" to text, "lang" to "en")
        assertEquals("voice_assist_consent_required", call("/v1/voice/tts", workerTok(w), req).expect(403).body()["code"].asText())
        voiceConsent(w)
        val clipId = call("/v1/voice/tts", workerTok(w), req).expect(202).body()["clip_id"].asText()
        val row = owner.queryForMap("SELECT scope, object_key, text, text_enc, params FROM tts_clip WHERE id = ?::uuid", clipId)
        assertEquals("worker", row["scope"])
        assertNull(row["text"]); assertNull(row["params"])
        assertFalse(String(row["text_enc"] as ByteArray, Charsets.ISO_8859_1).contains("Fakename"))
        assertTrue((row["object_key"] as String).startsWith("tts/w/$w/") && !(row["object_key"] as String).contains("Fakename"))
        assertFalse(owner.queryForObject("SELECT payload::text FROM job WHERE kind = 'tts' AND payload->>'tts_clip_id' = ?", String::class.java, clipId)!!.contains("Fakename"))
        // the text reaches the ml-worker only in the claim response; it uploads plaintext to the staging key only
        val audio = "RIFF-fake-wav-worker-clip".toByteArray()
        val p = render(clipId, audio)
        assertEquals(text, p["text"].asText())
        assertTrue(objectKeyOf(p["put_url"].asText()).startsWith("incoming/tts/w/$w/"))
        // stored sealed under the worker's key; the staging copy is gone
        val sealedRow = owner.queryForMap("SELECT object_key, content_dek_enc FROM tts_clip WHERE id = ?::uuid", clipId)
        val stored = s3.get(sealedRow["object_key"] as String)!!
        assertTrue(org.bocw.platform.crypto.ObjectCipher.isSealed(stored))
        assertFalse(String(stored, Charsets.ISO_8859_1).contains("RIFF-fake-wav"))
        assertNull(s3.get(objectKeyOf(p["put_url"].asText())))
        assertEquals("worker" to "worker_data", keyInfoOf(sealedRow["content_dek_enc"] as ByteArray))
        val mine = call("/v1/voice/tts/$clipId", workerTok(w)).expect(200)
        assertTrue(mine.response.getHeader("Cache-Control")!!.contains("no-store"))
        assertNull(mine.body()["text"].takeUnless { it.isNull })
        assertEquals("/v1/voice/tts/$clipId/audio", mine.body()["url"].asText())
        val played = call("/v1/voice/tts/$clipId/audio", workerTok(w)).expect(200)
        assertTrue(played.response.contentAsByteArray.contentEquals(audio))
        assertTrue(played.response.getHeader("Cache-Control")!!.contains("no-store"))
        call("/v1/voice/tts/$clipId", workerTok(newWorker())).expect(404)
        call("/v1/voice/tts/$clipId/audio", workerTok(newWorker())).expect(404)
        call("/v1/voice/tts/$clipId", superToken()).expect(404)
        call("/v1/voice/tts/$clipId/audio", superToken()).expect(403)
        // staff cannot synthesise free text
        call("/v1/voice/tts", superToken(), req).expect(403)
    }

    @Test
    fun `tts misses are limited per day`() {
        val w = newWorker()
        owner.update(
            "INSERT INTO tts_clip (id, scope, cache_key, phrase_id, text, lang, engine_label, object_key, created_by) SELECT gen_random_uuid(), 'public', gen_random_bytes(32), 'ui.x', 'x', 'en', 'filler', 'tts/filler/' || gen_random_uuid(), ? FROM generate_series(1, 200)",
            w,
        )
        val r = call("/v1/voice/tts", workerTok(w), mapOf("phrase_id" to "listen.amount", "params" to mapOf("amount" to 98765), "lang" to "en")).expect(429)
        assertEquals("voice_rate_limited", r.body()["code"].asText())
    }

    // ---------------------------------------------------------------- listen

    @Test
    fun `listen builds a playlist from the eligibility rows, with an ETag`() {
        val w = newWorker()
        val unlocks = todayInIndia().plusDays(200)
        owner.update(
            """INSERT INTO eligibility (worker_id, scheme_id, state, unlocks_on, reason, reason_code) VALUES (?, ?, 'unlocks_on', ?, 'Unlocks later', 'unlock_wait')
               ON CONFLICT (worker_id, scheme_id) DO UPDATE SET state = EXCLUDED.state, unlocks_on = EXCLUDED.unlocks_on, reason_code = EXCLUDED.reason_code""",
            w, scholarship, java.sql.Date.valueOf(unlocks),
        )
        val r = call("/v1/me/schemes/EDU_SCHOLARSHIP/listen", workerTok(w), lang = "te").expect(200)
        val body = r.body()
        assertEquals("te", body["lang"].asText())
        assertEquals(
            listOf("scheme.EDU_SCHOLARSHIP", "state.unlocks_on", "listen.unlocks_on", "reason.unlock_wait", "listen.amount", "listen.amount_unverified"),
            body["segments"].map { it["phrase_id"].asText() },
        )
        val dateSeg = body["segments"][2]
        assertEquals(unlocks.toString(), dateSeg["params"]["date"].asText())
        assertTrue(dateSeg["text"].asText().contains(unlocks.format(java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy"))))
        assertTrue(dateSeg["needs_review"].asBoolean())
        assertTrue(body["segments"].all { it["clip"]["scope"].asText() == "public" })
        val etag = r.response.getHeader("ETag")!!
        assertEquals(304, call("/v1/me/schemes/EDU_SCHOLARSHIP/listen", workerTok(w), lang = "te", ifNoneMatch = etag).response.status)
        // the same date + language is one shared clip for every worker with that unlock date
        val w2 = newWorker()
        owner.update("INSERT INTO eligibility (worker_id, scheme_id, state, unlocks_on, reason, reason_code) VALUES (?, ?, 'unlocks_on', ?, 'x', 'unlock_wait')", w2, scholarship, java.sql.Date.valueOf(unlocks))
        val other = call("/v1/me/schemes/EDU_SCHOLARSHIP/listen?lang=te", workerTok(w2)).expect(200).body()
        assertEquals(dateSeg["clip"]["clip_id"], other["segments"][2]["clip"]["clip_id"])
        call("/v1/me/schemes/NOPE/listen", workerTok(w)).expect(404)
        call("/v1/me/schemes/EDU_SCHOLARSHIP/listen", superToken()).expect(403)
    }

    // ---------------------------------------------------------------- spoken questions

    private fun newQuery(w: UUID, audio: ByteArray, hint: String? = "hi"): JsonNode = call(
        "/v1/voice/queries", workerTok(w),
        mapOf("content_type" to "audio/mp4", "size" to audio.size, "sha256" to hex(MessageDigest.getInstance("SHA-256").digest(audio)), "language_hint" to hint),
    ).expect(201).body()

    @Test
    fun `spoken question - upload, transcription by the ml-worker, intent, answer, audio deleted`() {
        val w = newWorker()
        val audio = "mock-query:claim_status".toByteArray()
        assertEquals("voice_assist_consent_required", call("/v1/voice/queries", workerTok(w), mapOf("size" to 5, "sha256" to "a".repeat(64))).expect(403).body()["code"].asText())
        voiceConsent(w)
        val created = newQuery(w, audio)
        val id = created["id"].asText()
        assertEquals("awaiting_upload", created["status"].asText())
        val key = "incoming/vq/$w/$id"
        assertEquals(key, objectKeyOf(created["upload"]["url"].asText()), "the phone uploads to the staging key only")
        assertEquals("409", call("/v1/voice/queries/$id/complete", workerTok(w), emptyMap<String, Any>()).response.status.toString())
        s3.put(key, "other".toByteArray(), "audio/mp4")
        assertEquals("size_mismatch", call("/v1/voice/queries/$id/complete", workerTok(w), emptyMap<String, Any>()).expect(422).body()["state"].asText())
        s3.put(key, audio, "audio/mp4")
        assertEquals("transcribing", call("/v1/voice/queries/$id/complete", workerTok(w), emptyMap<String, Any>()).expect(202).body()["status"].asText())
        call("/v1/voice/queries/$id/complete", workerTok(w), emptyMap<String, Any>()).expect(202) // idempotent

        val sealedKey = owner.queryForObject("SELECT audio_object_key FROM voice_query WHERE id = ?::uuid", String::class.java, id)!!
        assertTrue(sealedKey.startsWith("vq/$w/$id~")); assertNull(s3.get(key), "staging copy removed once sealed")
        assertFalse(String(s3.get(sealedKey)!!, Charsets.ISO_8859_1).contains("mock-query"))

        val job = claimVoice("asr_query", "voice_query_id", id)!!
        assertEquals(setOf("voice_query_id", "content_path", "language_hint"), job["payload"].fieldNames().asSequence().toSet())
        assertEquals("/internal/v1/jobs/${job["job_id"].asText()}/content", job["payload"]["content_path"].asText())
        assertEquals("hi", job["payload"]["language_hint"].asText())
        val got = content(job["job_id"].asText())
        assertEquals(200, got.response.status)
        assertTrue(got.response.contentAsByteArray.contentEquals(audio), "the lease holder gets the decrypted audio")
        assertEquals(204, result(job["job_id"].asText(), fixture("asr_query_result.sample.json")).response.status)

        assertNull(s3.get(sealedKey), "audio deleted after transcription")
        val row = owner.queryForMap("SELECT transcript_enc, audio_deleted_at, intent, content_dek_enc FROM voice_query WHERE id = ?::uuid", id)
        assertNotNull(row["audio_deleted_at"]); assertNull(row["content_dek_enc"], "the object key is dropped with the transcription")
        assertFalse(String(row["transcript_enc"] as ByteArray, Charsets.UTF_8).contains("दावे"))
        val view = call("/v1/voice/queries/$id", workerTok(w)).expect(200).body()
        assertEquals("done", view["status"].asText())
        assertEquals("claim_status", view["intent"].asText())
        assertEquals("open_claims", view["action"].asText())
        assertEquals("मेरे दावे की स्थिति क्या है?", view["transcript"].asText())
        assertEquals("intent.claim_status", view["answer"]["phrase_id"].asText())
        assertEquals("hi", view["answer"]["lang"].asText())
        // audit: ids and language only
        val details = owner.queryForList("SELECT detail::text FROM audit_log WHERE entity_id = ?::uuid AND action LIKE 'voice.query%'", String::class.java, id)
        assertTrue(details.size >= 3, details.toString())
        assertTrue(details.none { it.contains("दावे") || it.contains("claim") })
        // another worker cannot see it; staff have no route to it
        call("/v1/voice/queries/$id", workerTok(newWorker())).expect(404)
        call("/v1/voice/queries/$id", superToken()).expect(403)
    }

    @Test
    fun `spoken questions are limited per day and validated`() {
        val w = newWorker()
        voiceConsent(w)
        val t = workerTok(w)
        val codes = call("/v1/voice/queries", t, mapOf("content_type" to "video/mp4", "size" to 99_000_000, "sha256" to "xyz")).expect(422).body()["errors"].map { it["field"].asText() }
        assertEquals(listOf("content_type", "size", "sha256"), codes)
        owner.update(
            "INSERT INTO voice_query (id, worker_id, audio_object_key, content_type, size_bytes, sha256, expires_at) SELECT gen_random_uuid(), ?, 'vq/filler/' || gen_random_uuid(), 'audio/mp4', 1, repeat('a', 64), now() FROM generate_series(1, 20)",
            w,
        )
        assertEquals("voice_rate_limited", call("/v1/voice/queries", t, mapOf("size" to 5, "sha256" to "a".repeat(64))).expect(429).body()["code"].asText())
    }

    // ---------------------------------------------------------------- erasure

    @Test
    fun `erasure deletes worker clips and question audio and clears transcripts`() {
        val w = newWorker()
        voiceConsent(w)
        val clipId = call("/v1/voice/tts", workerTok(w), mapOf("text" to "Fakeperson nominee", "lang" to "te")).expect(202).body()["clip_id"].asText()
        render(clipId)
        val clipKey = owner.queryForObject("SELECT object_key FROM tts_clip WHERE id = ?::uuid", String::class.java, clipId)!!
        assertNotNull(s3.get(clipKey))
        val audio = "mock-query:renewal".toByteArray()
        val qid = newQuery(w, audio)["id"].asText()
        s3.put("incoming/vq/$w/$qid", audio, "audio/mp4")   // uploaded, never completed
        twoChecks(w)
        val res = mvc.perform(postJson("/v1/admin/workers/$w/erase", mapOf("reason" to "DPDP erasure request 7"), superToken())).andReturn()
        assertEquals(200, res.response.status, res.response.contentAsString)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM tts_clip WHERE worker_id = ?", Int::class.java, w))
        // objects go through the queued (retried) deletion job committed with the erasure
        val job = owner.queryForList("SELECT id, payload::text AS payload FROM job WHERE kind = 'object_delete'")
            .single { (it["payload"] as String).contains(clipKey) }
        assertTrue((job["payload"] as String).contains("incoming/vq/$w/$qid"))
        deletions.handle(org.bocw.platform.jobs.ClaimedJob(job["id"] as UUID, org.bocw.platform.jobs.JobKind.OBJECT_DELETE, null, mapper.readTree(job["payload"] as String), 1, 12, java.time.Instant.now().plusSeconds(60)))
        assertNull(s3.get(clipKey))
        assertNull(s3.get("incoming/vq/$w/$qid"))
        val q = owner.queryForMap("SELECT transcript_enc, deleted_at, status FROM voice_query WHERE id = ?::uuid", qid)
        assertNull(q["transcript_enc"]); assertNotNull(q["deleted_at"]); assertEquals("failed", q["status"])
    }

    // ---------------------------------------------------------------- consent withdrawal + staging clean-up

    private fun withdrawVoiceSql(w: UUID) = owner.update("UPDATE consent SET withdrawn_at = now() WHERE worker_id = ? AND purpose = 'voice_assist'", w)

    @Test
    fun `withdrawing voice_assist deletes clips and questions, and an in-flight question is not transcribed`() {
        val w = newWorker()
        voiceConsent(w)
        val clipId = call("/v1/voice/tts", workerTok(w), mapOf("text" to "Fakeperson nominee two", "lang" to "te")).expect(202).body()["clip_id"].asText()
        render(clipId)
        val clipKey = owner.queryForObject("SELECT object_key FROM tts_clip WHERE id = ?::uuid", String::class.java, clipId)!!
        val audio = "mock-query:renewal".toByteArray()
        val done = newQuery(w, audio)["id"].asText()
        s3.put("incoming/vq/$w/$done", audio, "audio/mp4")
        call("/v1/voice/queries/$done/complete", workerTok(w), emptyMap<String, Any>()).expect(202)
        val consentId = owner.queryForObject("SELECT id FROM consent WHERE worker_id = ? AND purpose = 'voice_assist'", UUID::class.java, w)
        call("/v1/workers/$w/consents/$consentId/withdraw", workerTok(w), emptyMap<String, Any>()).expect(200)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM tts_clip WHERE worker_id = ?", Int::class.java, w))
        val q = owner.queryForMap("SELECT status, deleted_reason, content_dek_enc FROM voice_query WHERE id = ?::uuid", done)
        assertEquals("failed", q["status"]); assertEquals("consent_withdrawn", q["deleted_reason"]); assertNull(q["content_dek_enc"])
        assertTrue(owner.queryForList("SELECT payload::text FROM job WHERE kind = 'object_delete'", String::class.java).any { it.contains(clipKey) && it.contains("consent_withdrawn") })
        // the transcription job is no longer offered (its row failed) and its content is gone
        assertNull(claimVoice("asr_query", "voice_query_id", done))
        call("/v1/voice/queries/$done", workerTok(w)).expect(404)
        call("/v1/voice/tts/$clipId/audio", workerTok(w)).expect(404)
    }

    @Test
    fun `without voice_assist a sent question is neither sealed nor transcribed, and its audio is deleted`() {
        val w = newWorker()
        voiceConsent(w)
        val audio = "mock-query:my_schemes".toByteArray()
        // withdrawn between create and complete: 403, the upload is deleted, nothing is queued
        val a = newQuery(w, audio)["id"].asText()
        s3.put("incoming/vq/$w/$a", audio, "audio/mp4")
        withdrawVoiceSql(w)
        assertEquals("voice_assist_consent_required", call("/v1/voice/queries/$a/complete", workerTok(w), emptyMap<String, Any>()).expect(403).body()["code"].asText())
        assertNull(s3.get("incoming/vq/$w/$a"))
        assertEquals("failed", owner.queryForObject("SELECT status FROM voice_query WHERE id = ?::uuid", String::class.java, a))
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'asr_query' AND payload->>'voice_query_id' = ?", Int::class.java, a))
        // withdrawn between complete and the ml-worker's claim: the job is not handed out and the sealed audio goes
        voiceConsent(w)
        val b = newQuery(w, audio)["id"].asText()
        s3.put("incoming/vq/$w/$b", audio, "audio/mp4")
        call("/v1/voice/queries/$b/complete", workerTok(w), emptyMap<String, Any>()).expect(202)
        val sealedKey = owner.queryForObject("SELECT audio_object_key FROM voice_query WHERE id = ?::uuid", String::class.java, b)!!
        withdrawVoiceSql(w)
        assertNull(claimVoice("asr_query", "voice_query_id", b))
        val row = owner.queryForMap("SELECT status, content_dek_enc, audio_deleted_at FROM voice_query WHERE id = ?::uuid", b)
        assertEquals("failed", row["status"]); assertNull(row["content_dek_enc"]); assertNotNull(row["audio_deleted_at"])
        assertNull(s3.get(sealedKey))
    }

    @Test
    fun `plaintext clip audio is deleted when the clip was erased in flight or its job died`() {
        val w = newWorker()
        voiceConsent(w)
        // erased while the ml-worker was synthesising: its late PUT is removed when the result arrives
        val c1 = call("/v1/voice/tts", workerTok(w), mapOf("text" to "Fakeperson one", "lang" to "te")).expect(202).body()["clip_id"].asText()
        val job = claimVoice("tts", "tts_clip_id", c1)!!
        val staging = objectKeyOf(job["payload"]["put_url"].asText())
        assertTrue(owner.queryForObject("SELECT payload->>'staging_key' FROM job WHERE id = ?::uuid", String::class.java, job["job_id"].asText()) == staging)
        owner.update("DELETE FROM tts_clip WHERE id = ?::uuid", c1)
        val audio = "RIFF-late-put".toByteArray()
        s3.put(staging, audio, "audio/wav")
        assertEquals(204, result(job["job_id"].asText(), ttsBody(audio)).response.status)
        assertNull(s3.get(staging), "staging plaintext removed although the clip row is gone")
        // a job that dies after its PUT: the staging copy goes with it
        val c2 = call("/v1/voice/tts", workerTok(w), mapOf("text" to "Fakeperson two", "lang" to "te")).expect(202).body()["clip_id"].asText()
        val job2 = claimVoice("tts", "tts_clip_id", c2)!!
        val staging2 = objectKeyOf(job2["payload"]["put_url"].asText())
        s3.put(staging2, "RIFF-x".toByteArray(), "audio/wav")
        owner.update("UPDATE job SET max_attempts = attempts WHERE id = ?::uuid", job2["job_id"].asText())
        result(job2["job_id"].asText(), ttsBody("RIFF-other-bytes".toByteArray()))
        assertEquals("failed", owner.queryForObject("SELECT status FROM tts_clip WHERE id = ?::uuid", String::class.java, c2))
        assertNull(s3.get(staging2))
    }

    @Test
    fun `the sweep deletes staging copies of expired questions and failed worker clips once`() {
        val w = newWorker()
        voiceConsent(w)
        val audio = "mock-query:renewal".toByteArray()
        val q = newQuery(w, audio)["id"].asText()
        s3.put("incoming/vq/$w/$q", audio, "audio/mp4")      // uploaded, never completed
        val c = call("/v1/voice/tts", workerTok(w), mapOf("text" to "Fakeperson three", "lang" to "te")).expect(202).body()["clip_id"].asText()
        val clipKey = owner.queryForObject("SELECT object_key FROM tts_clip WHERE id = ?::uuid", String::class.java, c)!!
        s3.put("incoming/$clipKey", "RIFF-left".toByteArray(), "audio/wav")
        sweep.sweep()
        assertNotNull(s3.get("incoming/vq/$w/$q"), "the upload window is still open")
        owner.update("UPDATE voice_query SET expires_at = now() - interval '2 days' WHERE id = ?::uuid", q)   // well before the (possibly fixed) test clock
        owner.update("UPDATE tts_clip SET status = 'failed', updated_at = now() - interval '2 days' WHERE id = ?::uuid", c)
        val r = sweep.sweep()
        assertTrue(r.queries >= 1 && r.clips >= 1, r.toString())
        assertNull(s3.get("incoming/vq/$w/$q")); assertNull(s3.get("incoming/$clipKey"))
        assertNotNull(owner.queryForObject("SELECT staging_cleared_at FROM voice_query WHERE id = ?::uuid", java.sql.Timestamp::class.java, q))
        assertNotNull(owner.queryForObject("SELECT staging_cleared_at FROM tts_clip WHERE id = ?::uuid", java.sql.Timestamp::class.java, c))
    }
}
