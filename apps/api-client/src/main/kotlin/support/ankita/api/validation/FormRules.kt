package support.ankita.api.validation

import org.bocw.shared.enums.Relation
import org.bocw.shared.validation.Ifsc
import org.bocw.shared.validation.NomineeRules
import org.bocw.shared.validation.Percent2
import org.bocw.shared.validation.Phone
import org.bocw.shared.validation.Severity
import org.bocw.shared.validation.ValidationIssue
import support.ankita.api.model.NomineeRequest

/** A nominee row as typed on the phone (share is text so "33.33" stays exact). */
data class NomineeDraft(
    val fullName: String,
    val relation: String?,
    val shareText: String,
    val age: Int? = null,
    val guardianName: String? = null,
    val dependantId: String? = null,
)

/**
 * Client-side checks with the repo's shared-model rules, so the phone says exactly what the server would say
 * before anything is sent. The server re-validates everything.
 */
object FormRules {
    data class Result(val errors: List<ValidationIssue>, val warnings: List<ValidationIssue>) {
        val ok: Boolean get() = errors.isEmpty()
    }

    fun nominees(drafts: List<NomineeDraft>, dependantRelations: List<String?> = emptyList()): Result {
        val issues = ArrayList<ValidationIssue>()
        val shares = drafts.mapIndexed { i, d ->
            Percent2.parse(d.shareText) ?: run {
                issues += ValidationIssue.error("nominees[$i].share_percent", "nominee.share_format", "Share must be a number with at most 2 decimals.")
                Percent2(0)
            }
        }
        issues += NomineeRules.validateShares(shares)
        drafts.forEachIndexed { i, d ->
            if (d.fullName.isBlank()) issues += ValidationIssue.error("nominees[$i].full_name", "nominee.name_required", "Name is required.")
            if (relationOf(d.relation) == null) issues += ValidationIssue.error("nominees[$i].relation", "nominee.relation_required", "Relation is required.")
            issues += NomineeRules.validateGuardian(d.age, NomineeRules.isMinor(d.age), d.guardianName, "nominees[$i]")
        }
        val deps = dependantRelations.map { relationOf(it) }
        drafts.firstOrNull()?.let { issues += NomineeRules.spouseRule(deps, relationOf(it.relation)) }
        // The share-sum rule reports once even if several shares are also malformed.
        val distinct = issues.distinctBy { it.field to it.code }
        return Result(distinct.filter { it.severity == Severity.ERROR }, distinct.filter { it.severity == Severity.WARNING })
    }

    /** Wire form for `PUT /v1/workers/{id}/nominees`. Call only when [nominees] returned no errors. */
    fun toRequests(drafts: List<NomineeDraft>): List<NomineeRequest> = drafts.map { d ->
        val share = Percent2.parse(d.shareText) ?: error("validate first")
        NomineeRequest(
            dependantId = d.dependantId,
            fullName = d.fullName.trim(),
            relation = relationOf(d.relation)?.code,
            age = d.age,
            sharePercent = share.toString().toDouble(),
            isMinor = NomineeRules.isMinor(d.age),
            guardianName = d.guardianName?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    fun phone(raw: String): ValidationIssue? = Phone.validate(raw).issues.firstOrNull { it.severity == Severity.ERROR }

    /** A new account number, typed twice, or nothing at all. */
    fun accountTyped(number: String, again: String): Boolean = number.isEmpty() || (number == again && number.length in 6..20 && number.all(Char::isDigit))

    /** What can be read of a number that the server has shortened. */
    fun lastDigits(shortened: String?): String? = shortened?.takeLastWhile(Char::isDigit)?.takeLast(4)?.ifEmpty { null }

    fun phoneE164(raw: String): String? = Phone.normaliseE164(raw)

    /** Nothing more is to come. Ten digits that begin with 91 may be the start of twelve. */
    fun isWholePhone(raw: String): Boolean = phoneE164(raw)?.let { !it.startsWith("+9191") || raw.count(Char::isDigit) != 10 } ?: false

    fun ifsc(raw: String): ValidationIssue? = Ifsc.validate(raw).issues.firstOrNull { it.severity == Severity.ERROR }

    /** What people choose most. The same list as on the server (WorkerAuthService) and in the iPhone app; docs/contracts/app/weak_pins.json holds all three together. */
    val WEAK_PINS: Set<String> = (0..9).map { "$it$it$it$it" }.toSet() + setOf(
        "1234", "4321", "0123", "3210", "1212", "1122", "1313", "2000", "2580", "0852", "6969", "1010", "2345", "5678", "6789", "9876", "1004", "1947",
    )

    /** 4 digits, and not one of [WEAK_PINS]. */
    fun pin(pin: String): String? = when {
        pin.length != 4 || !pin.all { it in '0'..'9' } -> "pin.format"
        pin in WEAK_PINS -> "pin.too_simple"
        else -> null
    }

    /** Code ("spouse") or a spoken/typed synonym ("wife", "భార్య") via shared-model. */
    fun relationOf(text: String?): Relation? = Relation.fromCode(text) ?: Relation.normalise(text)

    /** Override and emulation reasons are stored with the audit record: at least 10 characters. */
    fun reason(text: String): String? = if (text.trim().length < 10) "reason.too_short" else null
}
