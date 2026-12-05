package org.bocw.platform.enrollment

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID
import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.DurationUnit
import org.bocw.shared.enums.Gender
import org.bocw.shared.enums.SocialCategory
import org.bocw.shared.enums.Trade
import org.bocw.shared.text.TextNormalizer
import org.bocw.shared.validation.Aadhaar
import org.bocw.shared.validation.AgeRules
import org.bocw.shared.validation.Ifsc
import org.bocw.shared.validation.Phone
import org.bocw.shared.validation.RationCard
import org.bocw.shared.validation.ValidationIssue
import org.bocw.shared.validation.ValidationIssue.Companion.error
import org.bocw.shared.validation.ValidationIssue.Companion.warning

/** Result of parsing a worker body: normalised values (key present = provided, null value = clear) plus findings. */
class ParsedWorker(val values: Map<String, Any?>, val issues: List<ValidationIssue>)

/**
 * The single table of worker fields accepted by `POST /v1/workers` and `PATCH /v1/workers/{id}`. Every value is validated and
 * normalised with the shared-model rules (phone -> E.164, Aadhaar Verhoeff, IFSC, trade list, gender, social category, dates).
 * Findings never echo the offending value. Values in the result map are: String, Int, Boolean or shared [LocalDate].
 */
object WorkerFields {
    private val TEXT_MAX = mapOf(
        "full_name" to 200, "father_or_husband" to 200, "permanent_address" to 500, "present_address" to 500, "present_district" to 100,
        "employer_name" to 200, "employer_address" to 500, "bank_name" to 120, "bank_branch" to 120, "bank_village_town" to 120,
        "origin_village_town" to 120, "origin_district" to 100, "origin_state" to 100, "migration_notes_en" to 500,
        "photo_object_key" to 300, "voter_id" to 40, "eshram_uan" to 40,
    )
    private val BOOLEANS = setOf("has_janashree_bima", "has_aam_aadmi_bima", "has_aarogyasri", "is_migrant")
    private val SPECIAL = setOf("phone", "aadhaar_no", "ration_card_no", "social_category", "dob", "age_declared", "gender", "trade",
        "work_duration_value", "work_duration_unit", "ifsc", "bank_account", "preferred_language", "current_site_id")

    val ALL: Set<String> = TEXT_MAX.keys + BOOLEANS + SPECIAL

    /** What the worker may change on their own record: no phone (login identity), no ids, no restricted fields, no status. */
    val WORKER_SELF_EDITABLE = setOf(
        "preferred_language", "present_address", "present_district", "permanent_address",
        "bank_account", "bank_name", "bank_branch", "bank_village_town", "ifsc",
    )

    fun parse(body: JsonNode, creating: Boolean, today: LocalDate, ignore: Set<String> = emptySet()): ParsedWorker {
        val issues = mutableListOf<ValidationIssue>()
        val values = LinkedHashMap<String, Any?>()
        /** Null node or blank text clears the field; non-text is an error; otherwise [f] returns the normalised value (null = invalid, reported by [f]). */
        fun nullable(node: JsonNode, out: MutableMap<String, Any?>, name: String, f: (String) -> Any?) {
            when {
                node.isNull -> out[name] = null
                !node.isTextual -> issues += error("worker.$name", "invalid_type", "Must be text.")
                node.asText().isBlank() -> out[name] = null
                else -> f(node.asText())?.let { out[name] = it }
            }
        }
        body.fields().forEach { (name, node) ->
            if (name in ignore) return@forEach
            val f = "worker.$name"
            if (name !in ALL) {
                issues += error("worker.${name.take(40)}", "unknown_field", "Unknown field.")
                return@forEach
            }
            when (name) {
                in TEXT_MAX -> text(node, f, TEXT_MAX.getValue(name), issues, ignoreBlank = name != "full_name")?.let { v ->
                    values[name] = if (name == "voter_id" || name == "eshram_uan") TextNormalizer.tokenForBlindIndex(v).ifEmpty { null } else v
                } ?: run { if (node.isNull || node.isTextual && node.asText().isBlank()) values[name] = null }
                in BOOLEANS -> when {
                    node.isBoolean -> values[name] = node.asBoolean()
                    node.isNull && name != "is_migrant" -> values[name] = null
                    else -> issues += error(f, "invalid_type", "Must be true or false.")
                }
                "phone" -> nullable(node, values, name) { raw ->
                    val r = Phone.validate(raw, f)
                    issues += r.issues
                    r.value?.e164
                }
                "aadhaar_no" -> nullable(node, values, name) { raw ->
                    val r = Aadhaar.validate(raw, f)
                    issues += r.issues
                    r.value?.digits
                }
                "ration_card_no" -> nullable(node, values, name) { raw ->
                    val r = RationCard.validate(raw, f)
                    issues += r.issues
                    TextNormalizer.rationCardForBlindIndex(raw).ifEmpty { null }
                }
                "social_category" -> nullable(node, values, name) { raw ->
                    SocialCategory.normalise(raw)?.code ?: run { issues += error(f, "social_category.invalid", "Not a recognised category."); null }
                }
                "gender" -> nullable(node, values, name) { raw ->
                    Gender.normalise(raw)?.code ?: run { issues += error(f, "gender.invalid", "Not a recognised gender value."); null }
                }
                "trade" -> nullable(node, values, name) { raw ->
                    val m = Trade.match(raw)
                    if (m == null) null else {
                        if (!m.recognised) issues += warning(f, "trade.unrecognised", "Nature of work was not recognised and is stored as 'other'.")
                        m.trade.code
                    }
                }
                "ifsc" -> nullable(node, values, name) { raw ->
                    val r = Ifsc.validate(raw, f)
                    issues += r.issues
                    r.value
                }
                "bank_account" -> nullable(node, values, name) { raw ->
                    val acc = raw.filterNot { it == ' ' || it == '-' }
                    if (acc.isEmpty()) null else {
                        if (!ACCOUNT_NO.matches(acc)) issues += warning(f, "bank_account.format", "Bank account number looks unusual; please check.")
                        acc
                    }
                }
                "preferred_language" -> nullable(node, values, name) { raw ->
                    val l = raw.trim().lowercase()
                    if (!LANG.matches(l)) { issues += error(f, "language.invalid", "Use an ISO 639 code such as te, hi, en."); null } else l
                }
                "current_site_id" -> nullable(node, values, name) { raw ->
                    runCatching { UUID.fromString(raw.trim()) }.getOrNull()?.toString() ?: run { issues += error(f, "invalid_format", "Not a valid id."); null }
                }
                "dob" -> nullable(node, values, name) { raw ->
                    LocalDate.parseIsoOrNull(raw.trim()) ?: run { issues += error(f, "dob.invalid", "Use a valid date (YYYY-MM-DD)."); null }
                }
                "age_declared" -> int(node, f, 0, AgeRules.MAX_PLAUSIBLE_AGE, "age.implausible", issues, values, name)
                "work_duration_value" -> int(node, f, 1, 20000, "work_duration.invalid", issues, values, name)
                "work_duration_unit" -> nullable(node, values, name) { raw ->
                    DurationUnit.normalise(raw)?.code ?: run { issues += error(f, "work_duration.invalid", "Unit must be days, months or years."); null }
                }
            }
        }
        if (creating) {
            if (values["full_name"] == null) issues += error("worker.full_name", "name.required", "Name is required.")
            if (values["phone"] == null && "phone" !in body.fieldNames().asSequence().toSet()) issues += warning("worker.phone", "phone.missing", "Phone number is missing; OTP login and receipt SMS will not work.")
            if (values["dob"] != null && values["dob"] as LocalDate > today) issues += error("worker.dob", "dob.future", "Date of birth is in the future.")
        } else {
            if ("full_name" in values && values["full_name"] == null) issues += error("worker.full_name", "name.required", "Name is required.")
            if (values["dob"] != null && values["dob"] as LocalDate > today) issues += error("worker.dob", "dob.future", "Date of birth is in the future.")
        }
        val du = values["work_duration_value"]; val dunit = values["work_duration_unit"]
        if (("work_duration_value" in values || "work_duration_unit" in values) && (du == null) != (dunit == null)) {
            issues += error("worker.work_duration_value", "work_duration.incomplete", "Work duration needs both a value and a unit.")
        }
        return ParsedWorker(values, issues.distinct())
    }

    private val ACCOUNT_NO = Regex("^[0-9]{6,20}$")
    private val LANG = Regex("^[a-z]{2,3}$")

    private fun text(node: JsonNode, field: String, max: Int, issues: MutableList<ValidationIssue>, ignoreBlank: Boolean): String? {
        if (node.isNull) return null
        if (!node.isTextual) { issues += error(field, "invalid_type", "Must be text."); return null }
        val v = TextNormalizer.collapseWhitespace(node.asText())
        if (v.isEmpty()) return null
        if (v.length > max) { issues += error(field, "too_long", "Value is too long."); return null }
        return v
    }

    private fun int(node: JsonNode, field: String, min: Int, max: Int, code: String, issues: MutableList<ValidationIssue>, out: MutableMap<String, Any?>, name: String) {
        when {
            node.isNull -> out[name] = null
            node.isInt || node.isLong -> if (node.asInt() in min..max) out[name] = node.asInt() else issues += error(field, code, "Value is out of range.")
            else -> issues += error(field, "invalid_type", "Must be a whole number.")
        }
    }

    /** Birth year resolved the same way as the Form XXVII mapper: DOB year, else reference year minus declared age. */
    fun birthYear(dob: LocalDate?, age: Int?, ref: LocalDate): Int? = dob?.year ?: age?.let { ref.year - it }
}
