package org.bocw.shared

import org.bocw.shared.enums.Coded
import org.bocw.shared.enums.ClaimStatus
import org.bocw.shared.enums.DocumentAttached
import org.bocw.shared.enums.DurationUnit
import org.bocw.shared.enums.EligibilityState
import org.bocw.shared.enums.EnrollmentStatus
import org.bocw.shared.enums.Gender
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.enums.Relation
import org.bocw.shared.enums.Role
import org.bocw.shared.enums.SchemeApplicability
import org.bocw.shared.enums.SignatureType
import org.bocw.shared.enums.SocialCategory
import org.bocw.shared.enums.Trade
import org.bocw.shared.enums.WorkerStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnumsTest {
    @Test
    fun codesMatchTheDatabase() {
        assertEquals(listOf("super_admin", "state_admin", "district_coordinator", "field_tech", "worker"), Role.entries.map { it.code })
        assertEquals(listOf("SC", "ST", "BC", "MINORITIES", "OTHERS"), SocialCategory.entries.map { it.code })
        assertEquals(
            listOf("mason", "carpenter", "centring_worker", "painter", "electrician", "plumber", "construction_labourer", "other"),
            Trade.entries.map { it.code },
        )
        assertEquals(listOf("1y", "5y"), MembershipTerm.entries.map { it.code })
        assertEquals(listOf("draft", "active", "lapsed", "deceased"), WorkerStatus.entries.map { it.code })
        assertEquals(listOf("captured", "submitted", "approved", "rejected", "lapsed"), EnrollmentStatus.entries.map { it.code })
        assertEquals(listOf("days", "months", "years"), DurationUnit.entries.map { it.code })
        assertEquals(listOf("signature", "thumb_impression"), SignatureType.entries.map { it.code })
        assertEquals(listOf("photos", "ration", "voter_id", "aadhaar", "other_id"), DocumentAttached.entries.map { it.code })
        assertEquals(listOf("worker", "dependant", "nominee"), SchemeApplicability.entries.map { it.code })
        assertEquals(listOf("active", "unlocks_on", "not_eligible", "claimed"), EligibilityState.entries.map { it.code })
        assertEquals(listOf("draft", "filed", "under_review", "paid", "rejected"), ClaimStatus.entries.map { it.code })
    }

    @Test
    fun fromCodeRoundTrips() {
        fun <E> check(all: List<E>, parse: (String?) -> E?) where E : Coded {
            for (e in all) assertEquals(e, parse(e.code))
            assertNull(parse("nope")); assertNull(parse(null))
        }
        check(Role.entries, Role::fromCode); check(SocialCategory.entries, SocialCategory::fromCode)
        check(Trade.entries, Trade::fromCode); check(MembershipTerm.entries, MembershipTerm::fromCode)
        check(Relation.entries, Relation::fromCode); check(WorkerStatus.entries, WorkerStatus::fromCode)
        check(EnrollmentStatus.entries, EnrollmentStatus::fromCode); check(DurationUnit.entries, DurationUnit::fromCode)
        check(Gender.entries, Gender::fromCode); check(SignatureType.entries, SignatureType::fromCode)
        check(DocumentAttached.entries, DocumentAttached::fromCode); check(ClaimStatus.entries, ClaimStatus::fromCode)
    }

    @Test
    fun roleAdminFlag() {
        assertTrue(Role.STATE_ADMIN.isAdmin); assertFalse(Role.FIELD_TECH.isAdmin); assertFalse(Role.WORKER.isAdmin)
    }

    @Test
    fun tradeNormaliserTable() {
        val table = mapOf(
            Trade.MASON to listOf("mason", "Mason", "MASON ", "mistri", "Raj Mistri", "rajmistri", "mestri", "bricklayer", "Tapi Mestri", "masonry work", "తాపీ మేస్త్రి", "plastering"),
            Trade.CARPENTER to listOf("carpenter", "Carpenter.", "badhai", "barhai", "vaddrangi", "wood worker", "carpentry", "వడ్రంగి"),
            Trade.CENTRING_WORKER to listOf("centring", "centering", "Centring Worker", "centring_worker", "shuttering", "shuttering carpenter", "sentering", "formwork"),
            Trade.PAINTER to listOf("painter", "painting", "paint work", "whitewash", "polish"),
            Trade.ELECTRICIAN to listOf("electrician", "electrical work", "wireman", "lineman"),
            Trade.PLUMBER to listOf("plumber", "plumbing", "pipe fitter"),
            Trade.CONSTRUCTION_LABOURER to listOf(
                "labourer", "laborer", "labour", "coolie", "cooli", "kuli", "helper", "mazdoor", "beldar", "daily wage",
                "construction labourer", "construction_labourer", "mason helper", "carpenter helper", "కూలీ", "construction worker", "unskilled",
            ),
            Trade.OTHER to listOf("welder", "Welding", "driver", "crane operator", "security guard", "other", "xyz unknown"),
        )
        for ((expected, inputs) in table) for (i in inputs) assertEquals(expected, Trade.normalise(i), "input: $i")
    }

    @Test
    fun tradeMatchFlagsUnrecognisedAndBlank() {
        assertNull(Trade.match(null)); assertNull(Trade.match("   ")); assertNull(Trade.match("--"))
        assertEquals(true, Trade.match("welder")!!.recognised)
        assertEquals(false, Trade.match("xyz unknown")!!.recognised)
        assertEquals(true, Trade.match("mistri")!!.recognised)
    }

    @Test
    fun socialCategoryNormaliser() {
        val cases = mapOf(
            "SC" to SocialCategory.SC, "sc" to SocialCategory.SC, "Scheduled Caste" to SocialCategory.SC,
            "S.T." to SocialCategory.ST, "tribal" to SocialCategory.ST, "BC" to SocialCategory.BC, "B.C." to SocialCategory.BC,
            "OBC" to SocialCategory.BC, "Minorities" to SocialCategory.MINORITIES, "minority" to SocialCategory.MINORITIES,
            "Others" to SocialCategory.OTHERS, "OC" to SocialCategory.OTHERS, "general" to SocialCategory.OTHERS,
        )
        for ((i, e) in cases) assertEquals(e, SocialCategory.normalise(i), i)
        assertNull(SocialCategory.normalise("xyz")); assertNull(SocialCategory.normalise(null))
    }

    @Test
    fun relationDurationGenderSignatureTermNormalisers() {
        assertEquals(Relation.SPOUSE, Relation.normalise("Wife")); assertEquals(Relation.SPOUSE, Relation.normalise("Bharya"))
        assertEquals(Relation.SPOUSE, Relation.normalise("భార్య")); assertEquals(Relation.SON, Relation.normalise("koduku"))
        assertEquals(Relation.DAUGHTER, Relation.normalise("Kuthuru")); assertEquals(Relation.MOTHER, Relation.normalise("amma"))
        assertEquals(Relation.FATHER, Relation.normalise("NANNA ")); assertNull(Relation.normalise("zzz")); assertNull(Relation.normalise(null))
        assertEquals(DurationUnit.MONTHS, DurationUnit.normalise("Months")); assertEquals(DurationUnit.YEARS, DurationUnit.normalise("yrs"))
        assertEquals(DurationUnit.DAYS, DurationUnit.normalise("rojulu")); assertNull(DurationUnit.normalise("weeks"))
        assertEquals(Gender.FEMALE, Gender.normalise("F")); assertEquals(Gender.MALE, Gender.normalise("Male")); assertNull(Gender.normalise("?"))
        assertEquals(SignatureType.THUMB_IMPRESSION, SignatureType.normalise("thumb")); assertEquals(SignatureType.SIGNATURE, SignatureType.normalise("Signature"))
        assertEquals(MembershipTerm.FIVE_YEARS, MembershipTerm.normalise("5 years")); assertEquals(MembershipTerm.ONE_YEAR, MembershipTerm.normalise("1y"))
        assertNull(MembershipTerm.normalise("3y"))
        assertEquals(60, MembershipTerm.FIVE_YEARS.membershipFeeInr); assertEquals(12, MembershipTerm.ONE_YEAR.membershipFeeInr)
    }
}
