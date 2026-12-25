package support.ankita.api.model

import kotlinx.serialization.Serializable

/** `GET /v1/workers/{id}/case`: who the worker is, the family, the nominee, a death, and which benefits can be asked for. For staff. */
@Serializable
data class WorkerCase(
    val workerId: String, val masked: Boolean = true, val name: String, val status: String, val gender: String? = null, val age: Int? = null, val birthDateKnown: Boolean = false,
    val diedOn: String? = null, val stopped: Boolean = false, val tracked: Boolean = false, val family: List<CaseRelative> = emptyList(), val nominees: List<CaseNominee> = emptyList(),
    val benefits: List<CaseBenefit> = emptyList(), val claims: List<ClaimView> = emptyList(),
) {
    val dead: Boolean get() = status == "deceased"

    /** Something that decides which benefits fit is not written down. */
    val gaps: Boolean get() = gender == null || age == null || nominees.isEmpty()
}

@Serializable data class CaseRelative(val id: String, val name: String, val relation: String, val age: Int? = null, val gender: String? = null, val isStudent: Boolean? = null, val schoolClass: String? = null)
@Serializable data class CaseNominee(val id: String, val name: String, val relation: String, val age: Int? = null, val guardianName: String? = null, val sharePercent: Double = 100.0)

/** [claimFor]: `worker` or `nominee` when a claim can be started right now. [claimNominees]: the nominees who have not asked for their part yet. */
@Serializable data class CaseBenefit(val schemeCode: String, val name: String, val stateChip: String, val reason: String, val reasonCode: String? = null, val claimFor: String? = null, val claimNominees: List<String>? = null)

@Serializable data class CasePersonBody(val gender: String? = null, val age: Int? = null, /** Written wrongly: the whole name, as it should be. */ val name: String? = null)
/** [phone] null: they have no mobile any more. [shared]: somebody else uses the same one, and staff have said so. */
@Serializable data class CasePhoneBody(val phone: String? = null, val shared: Boolean? = null)
@Serializable data class CaseRelativeBody(val name: String, val relation: String, val age: Int? = null, val gender: String? = null, val isStudent: Boolean? = null, val schoolClass: String? = null)
@Serializable data class CaseNomineeBody(val name: String, val relation: String, val age: Int? = null, val guardianName: String? = null)
@Serializable data class CaseDeathBody(val diedOn: String, val certificateSeen: Boolean)
