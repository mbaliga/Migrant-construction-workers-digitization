package org.bocw.platform.eligibility

/** Inclusive integer range; a missing bound is open. */
data class IntBounds(val min: Int?, val max: Int?) {
    fun contains(v: Int) = (min == null || v >= min) && (max == null || v <= max)
}

/**
 * The small, documented schema of `scheme_rule.conditions` (see docs/eligibility.md). All keys are optional:
 *
 * | key                      | type                          | meaning                                                                    |
 * |--------------------------|-------------------------------|----------------------------------------------------------------------------|
 * | `requires`               | list of `approved`,`not_lapsed` | registration prerequisites; absent = both                                   |
 * | `gender`                 | `male` / `female` / `other`   | the evaluated person (worker, dependant) must have this gender               |
 * | `relation`               | list of strings               | dependant / nominee relation must be one of these (e.g. `["spouse"]`)         |
 * | `is_student`             | boolean                       | dependant student flag must equal this                                       |
 * | `school_class`           | `{"min": n, "max": n}`        | numeric school class of the dependant within the range (inclusive)           |
 * | `disability`             | boolean                       | dependant disability flag must equal this                                    |
 * | `max_claims_per_worker`  | int 1..100                    | once this many claims are `paid` for the scheme the state becomes `claimed`   |
 * | `unmarried`              | boolean `true`                | worker rules: nobody is written down as their husband or wife                  |
 * | `min_membership_years`   | int 1..60                     | whole years of continuous membership needed (counted from the first enrolment) |
 */
data class RuleConditions(
    val requires: Set<String> = DEFAULT_REQUIRES,
    val gender: String? = null,
    val relations: Set<String> = emptySet(),
    val isStudent: Boolean? = null,
    val schoolClass: IntBounds? = null,
    val disability: Boolean? = null,
    val maxClaimsPerWorker: Int? = null,
    val minMembershipYears: Int? = null,
    val unmarried: Boolean? = null,
) {
    companion object {
        const val APPROVED = "approved"
        const val NOT_LAPSED = "not_lapsed"
        val DEFAULT_REQUIRES = setOf(APPROVED, NOT_LAPSED)
        val KEYS = setOf("requires", "gender", "relation", "is_student", "school_class", "disability", "max_claims_per_worker", "min_membership_years", "unmarried")
        private val GENDERS = setOf("male", "female", "other")
    }
}

/** Parsed conditions plus machine-readable problems (`<key>.<problem>`), never containing values. */
data class ParsedConditions(val conditions: RuleConditions, val errors: List<String>)

object RuleConditionsParser {
    /** [raw] is the JSON object as maps/lists/numbers/strings/booleans (null or empty = no conditions). */
    fun parse(raw: Map<String, Any?>?): ParsedConditions {
        if (raw == null) return ParsedConditions(RuleConditions(), emptyList())
        val errors = mutableListOf<String>()
        raw.keys.filter { it !in RuleConditions.KEYS }.sorted().forEach { errors += "$it.unknown_condition" }

        var requires = RuleConditions.DEFAULT_REQUIRES
        if ("requires" in raw) {
            val list = (raw["requires"] as? List<*>)?.map { it as? String }
            if (list == null || list.any { it == null || it !in RuleConditions.DEFAULT_REQUIRES }) errors += "requires.invalid" else requires = list.filterNotNull().toSet()
        }
        val gender = (raw["gender"] as? String)?.lowercase()
        if ("gender" in raw && gender !in setOf("male", "female", "other")) errors += "gender.invalid"
        var relations = emptySet<String>()
        if ("relation" in raw) {
            val list = (raw["relation"] as? List<*>)?.map { (it as? String)?.trim()?.lowercase() }
            if (list == null || list.isEmpty() || list.any { it.isNullOrEmpty() || it.length > 30 }) errors += "relation.invalid" else relations = list.filterNotNull().toSet()
        }
        val isStudent = bool(raw, "is_student", errors)
        val disability = bool(raw, "disability", errors)
        var schoolClass: IntBounds? = null
        if ("school_class" in raw) {
            val m = raw["school_class"] as? Map<*, *>
            val min = m?.get("min")?.let { int(it) }
            val max = m?.get("max")?.let { int(it) }
            val badKeys = m?.keys?.any { it != "min" && it != "max" } ?: true
            if (m == null || badKeys || (m["min"] != null && min == null) || (m["max"] != null && max == null) || (min == null && max == null) ||
                (min != null && min !in 0..20) || (max != null && max !in 0..20) || (min != null && max != null && min > max)
            ) errors += "school_class.invalid" else schoolClass = IntBounds(min, max)
        }
        val maxClaims = intIn(raw, "max_claims_per_worker", 1..100, errors)
        val minYears = intIn(raw, "min_membership_years", 1..60, errors)
        val unmarried = bool(raw, "unmarried", errors)
        if (unmarried == false) errors += "unmarried.invalid"
        return ParsedConditions(RuleConditions(requires, gender, relations, isStudent, schoolClass, disability, maxClaims, minYears, unmarried), errors)
    }

    private fun bool(raw: Map<String, Any?>, key: String, errors: MutableList<String>): Boolean? {
        if (key !in raw) return null
        val v = raw[key] as? Boolean
        if (v == null) errors += "$key.invalid"
        return v
    }

    private fun intIn(raw: Map<String, Any?>, key: String, range: IntRange, errors: MutableList<String>): Int? {
        if (key !in raw) return null
        val v = int(raw[key])
        if (v == null || v !in range) { errors += "$key.invalid"; return null }
        return v
    }

    private fun int(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> v.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        is Number -> v.toDouble().takeIf { it == Math.floor(it) && it in -1e9..1e9 }?.toInt()
        else -> null
    }
}
