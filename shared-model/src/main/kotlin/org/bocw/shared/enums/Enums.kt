package org.bocw.shared.enums

import org.bocw.shared.text.TextNormalizer

/** Enums carry the exact string stored in the database and sent in JSON. */
interface Coded {
    val code: String
}

internal fun <E> Iterable<E>.byCode(code: String?): E? where E : Coded =
    if (code == null) null else firstOrNull { it.code == code }

enum class Role(override val code: String) : Coded {
    SUPER_ADMIN("super_admin"), STATE_ADMIN("state_admin"), DISTRICT_COORDINATOR("district_coordinator"),
    FIELD_TECH("field_tech"), WORKER("worker");

    val isAdmin: Boolean get() = this == SUPER_ADMIN || this == STATE_ADMIN || this == DISTRICT_COORDINATOR

    companion object { fun fromCode(code: String?): Role? = entries.byCode(code) }
}

enum class SocialCategory(override val code: String) : Coded {
    SC("SC"), ST("ST"), BC("BC"), MINORITIES("MINORITIES"), OTHERS("OTHERS");

    companion object {
        fun fromCode(code: String?): SocialCategory? = entries.byCode(code)

        private val SYNONYMS = mapOf(
            "sc" to SC, "scheduled caste" to SC, "scheduled castes" to SC, "dalit" to SC,
            "st" to ST, "scheduled tribe" to ST, "scheduled tribes" to ST, "tribal" to ST, "adivasi" to ST,
            "bc" to BC, "backward class" to BC, "backward classes" to BC, "obc" to BC, "other backward class" to BC,
            "minorities" to MINORITIES, "minority" to MINORITIES,
            "others" to OTHERS, "other" to OTHERS, "oc" to OTHERS, "open category" to OTHERS, "general" to OTHERS,
        )

        /** Tolerant parser for the form's tick-box labels and tech-app input; null when unrecognised. */
        fun normalise(text: String?): SocialCategory? {
            if (text == null) return null
            val key = TextNormalizer.lookupKey(text)
            return SYNONYMS[key] ?: SYNONYMS[key.replace(" ", "")]
        }
    }
}

enum class MembershipTerm(override val code: String, val years: Int, val membershipFeeInr: Int) : Coded {
    ONE_YEAR("1y", 1, 12), FIVE_YEARS("5y", 5, 60);

    companion object {
        fun fromCode(code: String?): MembershipTerm? = entries.byCode(code)

        fun normalise(text: String?): MembershipTerm? {
            val key = TextNormalizer.lookupKey(text ?: return null).replace(" ", "")
            return when (key) {
                "1y", "1year", "oneyear", "1yr", "12" -> ONE_YEAR
                "5y", "5years", "5year", "fiveyears", "5yrs", "60" -> FIVE_YEARS
                else -> null
            }
        }
    }
}

enum class Relation(override val code: String) : Coded {
    SPOUSE("spouse"), SON("son"), DAUGHTER("daughter"), MOTHER("mother"), FATHER("father"),
    BROTHER("brother"), SISTER("sister"), GRANDCHILD("grandchild"), OTHER("other");

    companion object {
        fun fromCode(code: String?): Relation? = entries.byCode(code)

        private val SYNONYMS: Map<String, Relation> = buildMap {
            fun add(r: Relation, vararg names: String) = names.forEach { put(it, r) }
            add(SPOUSE, "spouse", "wife", "husband", "bharya", "bhartha", "bharta", "pati", "patni", "w o", "h o")
            add(SON, "son", "koduku", "kodukku", "beta", "putra", "boy")
            add(DAUGHTER, "daughter", "kuthuru", "kooturu", "kuturu", "beti", "putri", "girl")
            add(MOTHER, "mother", "amma", "mom", "maa", "mata", "talli")
            add(FATHER, "father", "nanna", "dad", "baap", "pita", "tandri")
            add(BROTHER, "brother", "anna", "tammudu", "bhai")
            add(SISTER, "sister", "akka", "chelli", "chelelu", "behen", "bahen")
            add(GRANDCHILD, "grandson", "granddaughter", "grandchild", "manavadu", "manavaralu")
            add(OTHER, "other", "relative")
            // Telugu script
            add(SPOUSE, "భార్య", "భర్త")
            add(SON, "కొడుకు")
            add(DAUGHTER, "కూతురు")
            add(MOTHER, "అమ్మ", "తల్లి")
            add(FATHER, "నాన్న", "తండ్రి")
        }

        /** Maps free text / transliterations to a [Relation]; null when not recognised. */
        fun normalise(text: String?): Relation? =
            if (text == null) null else SYNONYMS[TextNormalizer.lookupKey(text)]
    }
}

enum class WorkerStatus(override val code: String) : Coded {
    DRAFT("draft"), ACTIVE("active"), LAPSED("lapsed"), DECEASED("deceased");

    companion object { fun fromCode(code: String?): WorkerStatus? = entries.byCode(code) }
}

enum class EnrollmentStatus(override val code: String) : Coded {
    CAPTURED("captured"), SUBMITTED("submitted"), APPROVED("approved"), REJECTED("rejected"), LAPSED("lapsed");

    companion object { fun fromCode(code: String?): EnrollmentStatus? = entries.byCode(code) }
}

enum class DurationUnit(override val code: String, val approxDays: Int) : Coded {
    DAYS("days", 1), MONTHS("months", 30), YEARS("years", 365);

    companion object {
        fun fromCode(code: String?): DurationUnit? = entries.byCode(code)

        fun normalise(text: String?): DurationUnit? = when (TextNormalizer.lookupKey(text ?: return null)) {
            "day", "days", "din", "roju", "rojulu", "రోజులు" -> DAYS
            "month", "months", "mahina", "nela", "nelalu", "నెలలు" -> MONTHS
            "year", "years", "yr", "yrs", "saal", "sal", "samvatsaram", "samvatsaralu", "సంవత్సరాలు" -> YEARS
            else -> null
        }
    }
}

enum class Gender(override val code: String) : Coded {
    MALE("male"), FEMALE("female"), OTHER("other");

    companion object {
        fun fromCode(code: String?): Gender? = entries.byCode(code)

        fun normalise(text: String?): Gender? = when (TextNormalizer.lookupKey(text ?: return null)) {
            "m", "male", "man", "purushudu", "mard" -> MALE
            "f", "female", "woman", "stree", "mahila", "aurat" -> FEMALE
            "o", "other", "transgender", "third gender" -> OTHER
            else -> null
        }
    }
}

enum class SignatureType(override val code: String) : Coded {
    SIGNATURE("signature"), THUMB_IMPRESSION("thumb_impression");

    companion object {
        fun fromCode(code: String?): SignatureType? = entries.byCode(code)

        fun normalise(text: String?): SignatureType? = when (TextNormalizer.lookupKey(text ?: return null)) {
            "signature", "sign", "signed" -> SIGNATURE
            "thumb", "thumb impression", "thumbimpression", "thumbprint", "thumb print", "lti", "ltm" -> THUMB_IMPRESSION
            else -> null
        }
    }
}

/** Enclosures ticked on the form (`enrollment.documents_attached`). */
enum class DocumentAttached(override val code: String) : Coded {
    PHOTOS("photos"), RATION("ration"), VOTER_ID("voter_id"), AADHAAR("aadhaar"), OTHER_ID("other_id");

    companion object { fun fromCode(code: String?): DocumentAttached? = entries.byCode(code) }
}

enum class SchemeApplicability(override val code: String) : Coded {
    WORKER("worker"), DEPENDANT("dependant"), NOMINEE("nominee");

    companion object { fun fromCode(code: String?): SchemeApplicability? = entries.byCode(code) }
}

enum class EligibilityState(override val code: String) : Coded {
    ACTIVE("active"), UNLOCKS_ON("unlocks_on"), NOT_ELIGIBLE("not_eligible"), CLAIMED("claimed");

    companion object { fun fromCode(code: String?): EligibilityState? = entries.byCode(code) }
}

enum class ClaimStatus(override val code: String) : Coded {
    DRAFT("draft"), FILED("filed"), UNDER_REVIEW("under_review"), PAID("paid"), REJECTED("rejected");

    companion object { fun fromCode(code: String?): ClaimStatus? = entries.byCode(code) }
}

enum class ClaimantType(override val code: String) : Coded {
    WORKER("worker"), NOMINEE("nominee"), DEPENDANT("dependant");

    companion object { fun fromCode(code: String?): ClaimantType? = entries.byCode(code) }
}

enum class ConsentMethod(override val code: String) : Coded {
    THUMBPRINT_ON_FORM("thumbprint_on_form"), VOICE_RECORDED("voice_recorded"), APP_TAP("app_tap");

    companion object { fun fromCode(code: String?): ConsentMethod? = entries.byCode(code) }
}
