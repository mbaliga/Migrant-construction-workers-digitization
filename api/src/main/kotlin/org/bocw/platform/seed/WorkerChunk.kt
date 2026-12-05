package org.bocw.platform.seed

import java.security.SecureRandom
import java.sql.Connection
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.SplittableRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder
import org.bocw.platform.crypto.BlindIndex
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.crypto.FieldCipher
import org.bocw.platform.eligibility.AgeInfo
import org.bocw.platform.eligibility.DependantFacts
import org.bocw.platform.eligibility.EligibilityEngine
import org.bocw.platform.eligibility.EngineInput
import org.bocw.platform.eligibility.EnrollmentFacts
import org.bocw.platform.eligibility.NomineeFacts
import org.bocw.platform.eligibility.RuleFacts
import org.bocw.platform.eligibility.SchemeFacts
import org.bocw.platform.eligibility.SchemeOutcome
import org.bocw.platform.eligibility.WorkerFacts
import org.bocw.platform.seed.SeedReference.weighted
import org.bocw.shared.validation.Verhoeff

class Counters {
    private val m = ConcurrentHashMap<String, LongAdder>()
    fun add(k: String, n: Long = 1) = m.computeIfAbsent(k) { LongAdder() }.add(n)
    fun get(k: String): Long = m[k]?.sum() ?: 0
    fun snapshot(): Map<String, Long> = m.mapValues { it.value.sum() }.toSortedMap()
}

/** Month bucket for the social-category rollup: (region, first of the month in IST, category). */
data class SocialKey(val region: UUID, val month: LocalDate, val category: String)

class SchemeCatalog(val schemes: List<SchemeFacts>, val rules: List<RuleFacts>, val amounts: Map<UUID, Int>)

/**
 * Generates one range of workers with all their related rows and COPYs them in a single transaction. Pure function of
 * (seed, worker index): the same seed yields the same people, ids, dates and relationships. (Key material and GCM IVs are random by design.)
 */
class WorkerChunk(
    private val world: World,
    private val catalog: SchemeCatalog,
    private val masterKey: ByteArray,
    private val blindKey: ByteArray,
    private val counters: Counters,
    private val social: ConcurrentHashMap<SocialKey, LongAdder>,
) {
    private val engine = EligibilityEngine()
    private val seed get() = world.seed
    private val asOf get() = world.asOf

    private enum class Cohort { ACTIVE, RENEWED, LAPSED, DRAFT, REJECTED, DECEASED }

    private class Enr(
        val id: UUID, val term: String, val status: String, val enrolledOn: LocalDate?, val declaredOn: LocalDate, val appNo: String,
        var bundleId: UUID? = null,
    ) {
        val validUntil: LocalDate? = enrolledOn?.plusYears(if (term == "5y") 5 else 1)
        val renewalDueOn: LocalDate? = validUntil?.minusDays(30)
    }

    private class Dep(
        val id: UUID, val name: String, val relation: String, val gender: String, val age: Int, val isStudent: Boolean?, val schoolClass: String?, val disability: Boolean,
    )

    private class Nom(val id: UUID, val dep: Dep?, val name: String, val relation: String, val age: Int, val share: Int, val minor: Boolean)

    fun run(conn: Connection, from: Int, to: Int) {
        val keys = SeedKeyService(masterKey, blindKey)
        val cols = EncryptedColumns(FieldCipher(keys, SecureRandom()), BlindIndex(keys))
        val t = Tables()
        for (i in from until to) generate(i, t, keys, cols)
        keys.drainInto(t.dataKey)
        // FK order: keys, worker, family, consents, bundles (+files), enrollments (-> bundle), eligibility, claims
        for (c in t.inOrder()) c.flush(conn)
    }

    private class Tables {
        val dataKey = CopyRows("data_key", SeedKeyService.COLUMNS)
        val worker = CopyRows(
            "worker", listOf(
                "id", "region_id", "full_name_enc", "name_bidx", "phone_enc", "phone_bidx", "photo_object_key", "aadhaar_last4", "aadhaar_ref_enc",
                "ration_card_no_enc", "ration_card_bidx", "voter_id_enc", "eshram_uan_enc", "social_category_enc", "dob_enc", "age_declared", "birth_year", "gender",
                "father_or_husband_enc", "permanent_address_enc", "present_address_enc", "present_district", "current_site_id", "employer_name", "employer_address",
                "trade", "work_duration_value", "work_duration_unit", "bank_account_enc", "bank_name", "bank_branch", "bank_village_town", "ifsc",
                "has_janashree_bima", "has_aam_aadmi_bima", "has_aarogyasri", "is_migrant", "origin_village_town", "origin_district", "origin_state",
                "migration_notes_en", "preferred_language", "status", "deceased_on", "created_at", "updated_at", "created_by",
            ),
        )
        val dependant = CopyRows(
            "dependant", listOf("id", "worker_id", "full_name_enc", "relation", "age_at_capture", "captured_on", "gender", "is_student", "school_class", "disability", "created_at", "updated_at", "created_by"),
        )
        val nominee = CopyRows(
            "nominee", listOf(
                "id", "worker_id", "dependant_id", "full_name_enc", "father_or_husband_enc", "age", "relation", "phone_enc", "share_percent", "is_minor",
                "guardian_name_enc", "bank_account_enc", "ifsc", "created_at", "updated_at", "created_by",
            ),
        )
        val consent = CopyRows(
            "consent", listOf("id", "worker_id", "purpose", "notice_version", "language", "given_at", "method", "given_by", "created_at", "updated_at", "created_by"),
        )
        val bundle = CopyRows(
            "capture_bundle", listOf(
                "id", "tech_id", "device_id", "shift_id", "worker_id", "region_id", "captured_at", "received_at", "lat", "lng", "gps_accuracy_m", "payload_hash",
                "signature", "sig_verified", "review_status", "processing_status", "manifest", "created_at", "updated_at", "created_by",
            ),
        )
        val scan = CopyRows(
            "document_scan", listOf(
                "id", "bundle_id", "doc_type", "page", "template", "object_key", "content_sha256", "ocr_engine", "ocr_status", "upload_status", "content_type",
                "size_bytes", "created_at", "updated_at", "created_by",
            ),
        )
        val voice = CopyRows(
            "voice_note", listOf(
                "id", "bundle_id", "audio_object_key", "content_sha256", "duration_s", "detected_language", "asr_engine", "asr_status", "transcript_orig_enc",
                "transcript_en_enc", "asr_confidence", "upload_status", "content_type", "size_bytes", "language_hint", "created_at", "updated_at", "created_by",
            ),
        )
        val fieldValue = CopyRows(
            "field_value", listOf("id", "bundle_id", "field_key", "value_enc", "script", "source", "confidence", "confirmed_by", "confirmed_at", "created_at", "updated_at", "created_by"),
        )
        val enrollment = CopyRows(
            "enrollment", listOf(
                "id", "worker_id", "board", "form_code", "application_no", "registration_no", "acknowledgement_no", "membership_term", "registration_fee_inr",
                "membership_fee_inr", "fee_paid_on", "declared_on", "declared_place", "signature_type", "documents_attached", "enrolled_on", "valid_until",
                "renewal_due_on", "capture_bundle_id", "status", "created_at", "updated_at", "created_by",
            ),
        )
        val eligibility = CopyRows(
            "eligibility", listOf(
                "worker_id", "scheme_id", "state", "unlocks_on", "reason", "reason_code", "renewal_due_on", "valid_until", "recheck_on", "rule_id", "computed_at",
                "created_at", "updated_at",
            ),
        )
        val claim = CopyRows(
            "claim", listOf(
                "id", "worker_id", "scheme_id", "claimant_type", "claimant_id", "filed_on", "status", "amount_inr", "board_ref_no", "last_followup_at",
                "status_changed_at", "status_reason", "created_at", "updated_at", "created_by",
            ),
        )

        fun inOrder() = listOf(dataKey, worker, dependant, nominee, consent, bundle, scan, voice, fieldValue, enrollment, eligibility, claim)
    }

    private fun generate(i: Int, t: Tables, keys: SeedKeyService, cols: EncryptedColumns) {
        val rng = rngFor(seed, i.toLong())
        val demo = i < DEMO_WORKERS
        val district = if (demo) SeedReference.DISTRICTS[0] else weighted(rng, SeedReference.DISTRICTS.map { it to it.weight })
        val techList = world.techsByDistrict[district.name].orEmpty().ifEmpty { world.techs }
        val tech = if (demo) techList[0] else techList[rng.nextInt(techList.size)]
        val sites = world.sitesByDistrict.getValue(district.name)
        val site = sites[rng.nextInt(sites.size)]
        val female = if (demo) i % 2 == 1 else rng.nextDouble() < 0.24
        val telugu = rng.nextDouble() < 0.72
        val migrant = !demo && rng.nextDouble() < 0.35 || (demo && i % 3 == 2)

        // ---- cohort and enrollment history
        val r = if (demo) 0.0 else rng.nextDouble()
        val cohort = when {
            r < 0.78 -> Cohort.ACTIVE; r < 0.81 -> Cohort.RENEWED; r < 0.89 -> Cohort.LAPSED
            r < 0.96 -> Cohort.DRAFT; r < 0.99 -> Cohort.REJECTED; else -> Cohort.DECEASED
        }
        val workerId = uuid7(seed, asOf.minusDays(rng.nextInt(1800).toLong()).atIst(10).toEpochMilli(), 1L, i.toLong())
        val enrollments = ArrayList<Enr>(2)
        var deceasedOn: LocalDate? = null
        fun enr(k: Int, term: String, status: String, enrolledOn: LocalDate?, declaredOn: LocalDate) =
            Enr(uuid7(seed, declaredOn.atIst(11).toEpochMilli(), 2L + k, i.toLong()), term, status, enrolledOn, declaredOn, "TS27-%08d-%d".format(i, k))
        when (cohort) {
            Cohort.ACTIVE -> {
                val term = if (demo || rng.nextDouble() < 0.6) "1y" else "5y"
                val age = if (demo) 200 else if (term == "1y") rng.nextInt(0, 365) else rng.nextInt(0, 1820)
                val d = asOf.minusDays(age.toLong())
                enrollments += enr(0, term, "approved", d, d)
            }
            Cohort.RENEWED -> {
                val s = rng.nextInt(10, 301)
                val g = rng.nextInt(0, 21)
                val second = asOf.minusDays(s.toLong())
                val firstUntil = second.minusDays(g.toLong())
                val first = firstUntil.minusYears(1)
                enrollments += enr(0, "1y", "lapsed", first, first)
                enrollments += enr(1, "1y", "approved", second, second)
            }
            Cohort.LAPSED -> {
                val d = asOf.minusDays((366 + rng.nextInt(5, 541)).toLong())
                enrollments += enr(0, "1y", "lapsed", d, d)
            }
            Cohort.DRAFT -> {
                val d = asOf.minusDays(rng.nextInt(0, 46).toLong())
                enrollments += enr(0, if (rng.nextBoolean()) "1y" else "5y", if (rng.nextBoolean()) "captured" else "submitted", null, d)
            }
            Cohort.REJECTED -> {
                val d = asOf.minusDays(rng.nextInt(10, 121).toLong())
                enrollments += enr(0, "1y", "rejected", null, d)
            }
            Cohort.DECEASED -> {
                val age = rng.nextInt(60, 900)
                val d = asOf.minusDays(age.toLong())
                enrollments += enr(0, "5y", "approved", d, d)
                deceasedOn = d.plusDays(rng.nextInt(30, age).toLong())
            }
        }
        val first = enrollments.first()
        val ref: LocalDate = first.enrolledOn ?: first.declaredOn
        val workerStatus = when (cohort) {
            Cohort.ACTIVE, Cohort.RENEWED -> "active"; Cohort.LAPSED -> "lapsed"; Cohort.DECEASED -> "deceased"; else -> "draft"
        }
        val createdAt = ref.atIst(10, rng.nextInt(0, 60))

        // ---- the worker
        val ageAtRef = 19 + rng.nextInt(30) + rng.nextInt(10)
        val hasDob = demo || rng.nextDouble() < 0.30
        val dob = if (hasDob) ref.minusYears(ageAtRef.toLong()).minusDays(rng.nextInt(0, 365).toLong()) else null
        val birthYear = dob?.year ?: (ref.year - ageAtRef)
        val name = SeedReference.personName(rng, female, telugu)
        val fatherName = SeedReference.personName(rng, female = false, telugu = telugu)
        val rc = cols.forRow("worker", workerId, workerId)
        val phone = "60%08d".format(i)
        val aadhaarPayload = "9999" + "%07d".format(rng.nextInt(10_000_000))
        val aadhaar = aadhaarPayload + Verhoeff.checkDigit(aadhaarPayload)
        val socialCat = if (district.tribalShare > 0 && rng.nextDouble() < district.tribalShare) "ST" else weighted(rng, SeedReference.SOCIAL_CATEGORIES)
        val village = SeedReference.VILLAGES[rng.nextInt(SeedReference.VILLAGES.size)]
        val presentAddr = "H.No ${rng.nextInt(1, 40)}-${rng.nextInt(1, 99)}-${rng.nextInt(1, 300)}, $village, ${district.name}, Telangana"
        val origin = if (migrant) SeedReference.ORIGIN_STATES[rng.nextInt(SeedReference.ORIGIN_STATES.size)] else null
        val originDistrict = origin?.second?.get(rng.nextInt(3))
        val originVillage = if (migrant) listOf("Rampur", "Shivpur", "Kishanpur", "Bhagwanpur", "Mohanpur")[rng.nextInt(5)] else null
        val permanentAddr = if (migrant) "$originVillage, $originDistrict, ${origin!!.first}" else presentAddr
        val hasBank = rng.nextDouble() < 0.85
        val bank = SeedReference.BANKS[rng.nextInt(SeedReference.BANKS.size)]
        val trade = weighted(rng, SeedReference.TRADES)
        val employer = SeedReference.EMPLOYERS[rng.nextInt(SeedReference.EMPLOYERS.size)]
        val ration = if (rng.nextDouble() < 0.6) "TS" + "%012d".format(rng.nextLong(1_000_000_000_000L)) else null
        val lang = if (migrant && rng.nextDouble() < 0.7) "hi" else if (telugu) "te" else "hi"
        val deceasedOnV = deceasedOn
        t.worker.row(
            workerId, district.regionId, rc.enc("full_name_enc", name), cols.blind.name(name), rc.enc("phone_enc", "+91$phone"), cols.blind.phone(phone),
            if (rng.nextDouble() < 0.7) "photos/workers/$workerId.jpg" else null, aadhaar.takeLast(4), rc.enc("aadhaar_ref_enc", aadhaar),
            ration?.let { rc.enc("ration_card_no_enc", it) }, ration?.let { cols.blind.rationCard(it) },
            if (rng.nextDouble() < 0.3) rc.enc("voter_id_enc", "SYN" + "%07d".format(rng.nextInt(10_000_000))) else null,
            if (rng.nextDouble() < 0.25) rc.enc("eshram_uan_enc", "%012d".format(rng.nextLong(1_000_000_000_000L))) else null,
            rc.enc("social_category_enc", socialCat), dob?.let { rc.enc("dob_enc", it.toString()) }, if (dob == null) ageAtRef else null, birthYear,
            if (female) "female" else "male", rc.enc("father_or_husband_enc", fatherName), rc.enc("permanent_address_enc", permanentAddr),
            rc.enc("present_address_enc", presentAddr), district.name, site.id, employer, "$village, ${district.name}", trade,
            rng.nextInt(1, 16), if (rng.nextDouble() < 0.8) "years" else "months",
            if (hasBank) rc.enc("bank_account_enc", "%d".format(rng.nextLong(10_000_000_000L, 99_999_999_999_999L))) else null,
            if (hasBank) bank.first else null, if (hasBank) bank.third else null, if (hasBank) village else null,
            if (hasBank) bank.second + "0" + "%06d".format(rng.nextInt(1_000_000)) else null,
            rng.nextDouble() < 0.10, rng.nextDouble() < 0.15, rng.nextDouble() < 0.40, migrant, originVillage, originDistrict, origin?.first,
            if (migrant && rng.nextDouble() < 0.3) "Seasonal migrant, returns home for harvest (synthetic note)" else null, lang, workerStatus, deceasedOnV,
            createdAt, createdAt, tech.id,
        )
        counters.add("worker.$workerStatus")
        counters.add("social.$socialCat")
        if (migrant) counters.add("worker.migrant")
        social.computeIfAbsent(SocialKey(district.regionId, createdAt.atOffset(IST).toLocalDate().withDayOfMonth(1), socialCat)) { LongAdder() }.increment()

        // ---- dependants
        val nDeps = if (demo) 3 else weighted(rng, listOf(0 to 0.12, 1 to 0.20, 2 to 0.30, 3 to 0.23, 4 to 0.15))
        val deps = ArrayList<Dep>()
        val hasSpouse = nDeps >= 1 && (demo || rng.nextDouble() < 0.70)
        fun depId(k: Int) = uuid7(seed, ref.atIst(10).toEpochMilli(), 20L + k, i.toLong())
        if (hasSpouse) {
            val sName = SeedReference.personName(rng, female = !female, telugu = telugu)
            deps += Dep(depId(0), sName, "spouse", if (female) "male" else "female", (ageAtRef + rng.nextInt(-6, 5)).coerceIn(18, 70), null, null, false)
        }
        while (deps.size < nDeps) {
            val k = deps.size
            if (ageAtRef >= 25 && rng.nextDouble() < 0.9 || ageAtRef >= 18 && demo) {
                val girl = rng.nextBoolean()
                val age = rng.nextInt(0, (ageAtRef - 16).coerceIn(1, 23))
                val student = age in 5..21 && (demo || rng.nextDouble() < 0.85)
                deps += Dep(depId(k), SeedReference.personName(rng, girl, telugu).substringBefore(' ') + " " + name.substringAfterLast(' '),
                    if (girl) "daughter" else "son", if (girl) "female" else "male", age, student,
                    if (student) (age - 4).coerceIn(1, 12).toString() else null, rng.nextDouble() < 0.02)
            } else {
                val mother = rng.nextBoolean()
                deps += Dep(depId(k), SeedReference.personName(rng, mother, telugu), if (mother) "mother" else "father", if (mother) "female" else "male",
                    ageAtRef + rng.nextInt(22, 33), null, null, false)
            }
        }
        val depCrypto = deps.map { cols.forRow("dependant", it.id, workerId) }
        deps.forEachIndexed { k, d ->
            t.dependant.row(d.id, workerId, depCrypto[k].enc("full_name_enc", d.name), d.relation, d.age, ref, d.gender, d.isStudent, d.schoolClass, d.disability, createdAt, createdAt, tech.id)
        }
        counters.add("dependant", deps.size.toLong())

        // ---- nominees (spouse first, a few deliberate violations)
        val spouse = deps.firstOrNull { it.relation == "spouse" }
        val violating = spouse != null && !demo && rng.nextDouble() < 0.03
        val noms = ArrayList<Nom>()
        fun nomId(k: Int) = uuid7(seed, ref.atIst(10).toEpochMilli(), 40L + k, i.toLong())
        fun fromDep(k: Int, d: Dep, share: Int) = Nom(nomId(k), d, d.name, d.relation, d.age, share, d.age < 18)
        val others = deps.filter { it !== spouse }
        when {
            spouse != null && !violating -> {
                if (others.isNotEmpty() && rng.nextDouble() < 0.35) {
                    noms += fromDep(0, spouse, 60); noms += fromDep(1, others.first(), 40)
                } else noms += fromDep(0, spouse, 100)
            }
            violating -> {
                val alt = others.firstOrNull()
                if (alt != null) noms += fromDep(0, alt, 100)
                else noms += Nom(nomId(0), null, SeedReference.personName(rng, false, telugu), "brother", ageAtRef + rng.nextInt(-5, 6), 100, false)
                counters.add("nominee.violation_expected")
            }
            others.isNotEmpty() -> noms += fromDep(0, others.first(), 100)
            else -> noms += Nom(nomId(0), null, SeedReference.personName(rng, rng.nextBoolean(), telugu), if (rng.nextBoolean()) "brother" else "sister",
                ageAtRef + rng.nextInt(-8, 8), 100, false)
        }
        noms.forEachIndexed { k, n ->
            val nc = cols.forRow("nominee", n.id, workerId)
            val adultBank = !n.minor && rng.nextDouble() < 0.4
            t.nominee.row(
                n.id, workerId, n.dep?.id, nc.enc("full_name_enc", n.name), nc.enc("father_or_husband_enc", if (n.relation == "spouse") name else fatherName), n.age.coerceIn(0, 100),
                n.relation, if (!n.minor && rng.nextDouble() < 0.3) nc.enc("phone_enc", "+9160" + "%08d".format(50_000_000 + (i % 40_000_000))) else null,
                n.share, n.minor, if (n.minor) nc.enc("guardian_name_enc", name) else null,
                if (adultBank) nc.enc("bank_account_enc", "%d".format(rng.nextLong(10_000_000_000L, 99_999_999_999_999L))) else null,
                if (adultBank) "SBIN0" + "%06d".format(rng.nextInt(1_000_000)) else null, createdAt, createdAt, tech.id,
            )
            if (k == 0 && spouse != null && n.dep?.relation != "spouse") counters.add("nominee.not_spouse_first")
        }
        counters.add("nominee", noms.size.toLong())

        // ---- consents
        if (workerStatus != "draft" || rng.nextDouble() < 0.5) {
            val cl = if (lang == "te") "te" else if (rng.nextDouble() < 0.9) "hi" else "en"
            val method = weighted(rng, listOf("thumbprint_on_form" to 0.6, "voice_recorded" to 0.25, "app_tap" to 0.15))
            val purposes = mutableListOf("enrollment", "benefit_tracking")
            if (rng.nextDouble() < 0.25) purposes += "research"
            purposes.forEachIndexed { k, p ->
                t.consent.row(uuid7(seed, ref.atIst(10).toEpochMilli(), 60L + k, i.toLong()), workerId, p, "2026-01", cl, createdAt, method, "self", createdAt, createdAt, tech.id)
            }
            counters.add("consent", purposes.size.toLong())
        }

        // ---- capture bundle for the first enrollment (about a third of registered workers)
        val withBundle = cohort != Cohort.REJECTED && (demo || rng.nextDouble() < 0.35)
        if (withBundle) {
            val bundleId = uuid7(seed, createdAt.toEpochMilli(), 80L, i.toLong())
            first.bundleId = bundleId
            val capturedAt = ref.atIst(11, rng.nextInt(0, 60))
            val inWindow = ChronoUnit.DAYS.between(ref, asOf) in 1..30 && world.shiftWorks(tech.index, ref)
            val shiftId = if (inWindow) world.shiftId(tech.index, ref) else null
            val scanIds = listOf(uuid7(seed, createdAt.toEpochMilli(), 81L, i.toLong()), uuid7(seed, createdAt.toEpochMilli(), 82L, i.toLong()))
            val scanSha = scanIds.map { id -> "%064x".format(java.math.BigInteger(1, java.security.MessageDigest.getInstance("SHA-256").digest(id.toString().toByteArray()))) }
            val tradeVal = trade
            val signed = Signed.bundle(
                tech.key, bundleId, shiftId, workerId, capturedAt, site.lat, site.lng, 8.0, scanIds, scanSha,
                listOf(Triple("worker.trade", tradeVal, "typed")),
            )
            val review = weighted(rng, listOf("auto_ok" to 0.70, "accepted" to 0.20, "needs_review" to 0.07, "pending" to 0.03))
            val processing = if (review == "pending") "pending" else "done"
            val manifest = """{"scans":[{"id":"${scanIds[0]}","doc_type":"bocw_form_page1","size":40000},{"id":"${scanIds[1]}","doc_type":"bocw_form_page2","size":40001}],"voice_notes":[]}"""
            t.bundle.row(
                bundleId, tech.id, tech.deviceId, shiftId, workerId, district.regionId, capturedAt, capturedAt.plusSeconds(3600), site.lat, site.lng, 8.0,
                signed.payloadHashHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), signed.signature, true, review, processing, manifest, capturedAt, capturedAt, tech.id,
            )
            scanIds.forEachIndexed { k, sid ->
                t.scan.row(
                    sid, bundleId, "bocw_form_page${k + 1}", k + 1, "ts_form_xxvii", "bundles/$bundleId/scan/$sid",
                    scanSha[k].chunked(2).map { it.toInt(16).toByte() }.toByteArray(), "mock", if (processing == "done") "done" else "pending", "uploaded", "image/jpeg",
                    40_000 + k, capturedAt, capturedAt, tech.id,
                )
            }
            counters.add("bundle"); counters.add("document_scan", 2)
            if (rng.nextDouble() < 0.4) {
                val vid = uuid7(seed, createdAt.toEpochMilli(), 83L, i.toLong())
                val vc = rc
                t.voice.row(
                    vid, bundleId, "bundles/$bundleId/voice/$vid", ByteArray(32).also { rng.nextBytes(it) }, 12.5, lang, "mock", "done",
                    vc.enc("transcript_orig_enc", "synthetic transcript ($lang)"), vc.enc("transcript_en_enc", "synthetic transcript (English)"), 0.9, "uploaded", "audio/mp4",
                    90_000, lang, capturedAt, capturedAt, tech.id,
                )
                counters.add("voice_note")
            }
            if (processing == "done") {
                listOf("worker.trade" to trade, "worker.employer_name" to employer).forEach { (k, v) ->
                    val fid = uuid7(seed, createdAt.toEpochMilli(), 84L + (if (k == "worker.trade") 0 else 1), i.toLong())
                    t.fieldValue.row(fid, bundleId, k, cols.cipher.encryptString(
                        org.bocw.platform.crypto.KeyOwner.worker(workerId), org.bocw.platform.crypto.KeyPurpose.WORKER_DATA,
                        org.bocw.platform.crypto.FieldRef("field_value", "value_enc", fid), v), "en", "ocr", 0.80 + rng.nextDouble() * 0.19,
                        if (review == "accepted") tech.id else null, if (review == "accepted") capturedAt else null, capturedAt, capturedAt, tech.id)
                    counters.add("field_value")
                }
            }
        }

        // ---- enrollment rows
        enrollments.forEachIndexed { k, e ->
            val regNo = if (e.status == "approved" || e.status == "lapsed") "REG-%08d".format(i) else null
            val ack = if (e.status == "captured" || e.status == "submitted") "ACK-%08d".format(i) else null
            val feeMember = if (e.term == "5y") 60 else 12
            t.enrollment.row(
                e.id, workerId, "TS-BOCWWB", "XXVII", e.appNo, regNo, ack, e.term, 50, feeMember, e.enrolledOn ?: e.declaredOn, e.declaredOn, district.name,
                if (rng.nextDouble() < 0.55) "thumb_impression" else "signature",
                if (rng.nextDouble() < 0.7) listOf("photos", "aadhaar", "ration") else listOf("photos", "aadhaar"),
                e.enrolledOn, e.validUntil, e.renewalDueOn, if (k == 0) e.bundleId else null, e.status, e.declaredOn.atIst(11), e.declaredOn.atIst(11), tech.id,
            )
            counters.add("enrollment.${e.status}.${e.term}")
        }

        // ---- eligibility via the real rule engine, then claims
        val wFacts = WorkerFacts(workerId, if (female) "female" else "male", workerStatus, if (dob != null) AgeInfo.ofBirth(dob) else AgeInfo.ofAgeAt(ageAtRef, ref), deceasedOn)
        val dFacts = deps.map { DependantFacts(it.id, it.relation, it.gender, it.isStudent, it.schoolClass, it.disability, AgeInfo.ofAgeAt(it.age, ref)) }
        val nFacts = noms.map { NomineeFacts(it.id, it.relation, AgeInfo.ofAgeAt(it.age, ref)) }
        val eFacts = enrollments.map { EnrollmentFacts(it.id, it.status, it.enrolledOn, it.validUntil, it.renewalDueOn) }
        fun evaluate(paid: Map<UUID, Int>): List<SchemeOutcome> = engine.evaluate(EngineInput(wFacts, dFacts, nFacts, eFacts, catalog.schemes, catalog.rules, paid, asOf))
        var outcomes = evaluate(emptyMap())

        val claimable = outcomes.filter { it.state.wire == "active" && !it.schemeCode.startsWith("DEATH") && it.schemeCode != "FUNERAL_EXPENSES" && it.schemeCode != "PENSION" }
        val claimSchemes = ArrayList<Pair<SchemeOutcome, String>>()   // (outcome, claimant type)
        if (cohort == Cohort.DECEASED) {
            outcomes.firstOrNull { it.schemeCode == "DEATH_NATURAL" && it.state.wire == "active" }?.let { if (rng.nextDouble() < 0.6) claimSchemes += it to "nominee" }
        } else if ((cohort == Cohort.ACTIVE || cohort == Cohort.RENEWED) && claimable.isNotEmpty() && (demo && i == 1 || !demo && rng.nextDouble() < 0.05)) {
            claimSchemes += claimable[rng.nextInt(claimable.size)] to "worker"
        }
        val paid = HashMap<UUID, Int>()
        claimSchemes.forEachIndexed { k, (o, claimant) ->
            val status = if (cohort == Cohort.DECEASED) weighted(rng, listOf("filed" to 0.4, "under_review" to 0.3, "paid" to 0.3))
            else weighted(rng, listOf("draft" to 0.15, "filed" to 0.35, "under_review" to 0.25, "paid" to 0.15, "rejected" to 0.10))
            val filedOn = if (status == "draft") null else asOf.minusDays(rng.nextInt(1, 90).toLong())
            val at = (filedOn ?: asOf.minusDays(2)).atIst(12)
            val cid = uuid7(seed, at.toEpochMilli(), 90L + k, i.toLong())
            if (status == "paid") paid.merge(o.schemeId, 1, Int::plus)
            t.claim.row(
                cid, workerId, o.schemeId, claimant, if (claimant == "nominee") noms.first().id else workerId, filedOn, status,
                if (status == "paid") catalog.amounts[o.schemeId] else null, if (status != "draft") "BRD-%08d".format(i) else null,
                if (status == "under_review" || status == "paid") at.plusSeconds(86_400) else null, at, if (status == "rejected") "Documents incomplete (synthetic)" else null, at, at, tech.id,
            )
            counters.add("claim.$status")
        }
        if (paid.isNotEmpty()) outcomes = evaluate(paid)
        val computed = asOf.atIst(2)
        for (o in outcomes) {
            t.eligibility.row(workerId, o.schemeId, o.state.wire, o.unlocksOn, o.reason, o.reasonCode, o.renewalDueOn, o.validUntil, o.recheckOn, o.ruleId, computed, computed, computed)
            counters.add("eligibility.${o.state.wire}")
        }
        counters.add("eligibility", outcomes.size.toLong())
        counters.add("worker")
    }

    companion object {
        /** The first workers are the documented demo logins (phone 6000000000 + index, PIN set by the seeder). */
        const val DEMO_WORKERS = 20
    }
}
