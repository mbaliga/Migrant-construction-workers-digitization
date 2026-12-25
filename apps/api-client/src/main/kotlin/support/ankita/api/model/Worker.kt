package support.ankita.api.model

import kotlinx.serialization.Serializable

@Serializable
data class WorkerDetail(
    val id: String,
    val regionId: String,
    val status: String,
    val version: Int,
    val masked: Boolean = true,
    val fullName: String,
    val phone: String? = null,
    val aadhaarLast4: String? = null,
    val rationCardNo: String? = null,
    val dob: String? = null,
    val ageDeclared: Int? = null,
    val birthYear: Int? = null,
    val gender: String? = null,
    val fatherOrHusband: String? = null,
    val permanentAddress: String? = null,
    val presentAddress: String? = null,
    val presentDistrict: String? = null,
    val currentSiteId: String? = null,
    val employerName: String? = null,
    val trade: String? = null,
    val bankAccount: String? = null,
    val bankName: String? = null,
    val bankBranch: String? = null,
    val bankVillageTown: String? = null,
    val ifsc: String? = null,
    val isMigrant: Boolean = false,
    val originVillageTown: String? = null,
    val originDistrict: String? = null,
    val originState: String? = null,
    val preferredLanguage: String? = null,
    val consents: List<String> = emptyList(),
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

/**
 * Body of `POST /v1/workers`, `PATCH /v1/workers/{id}` and the admin variants. Only non-null fields are sent.
 * The worker may self-edit preferred_language, addresses and bank fields only (server-enforced).
 */
@Serializable
data class WorkerFields(
    val regionId: String? = null,
    val fullName: String? = null,
    val phone: String? = null,
    val aadhaarNo: String? = null,
    val rationCardNo: String? = null,
    val dob: String? = null,
    val ageDeclared: Int? = null,
    val gender: String? = null,
    val fatherOrHusband: String? = null,
    val permanentAddress: String? = null,
    val presentAddress: String? = null,
    val presentDistrict: String? = null,
    val currentSiteId: String? = null,
    val employerName: String? = null,
    val trade: String? = null,
    val bankAccount: String? = null,
    val bankName: String? = null,
    val bankBranch: String? = null,
    val bankVillageTown: String? = null,
    val ifsc: String? = null,
    val isMigrant: Boolean? = null,
    val originVillageTown: String? = null,
    val originDistrict: String? = null,
    val originState: String? = null,
    val preferredLanguage: String? = null,
    val version: Int? = null,
    val status: String? = null,
    /** Admin add/override only (`/v1/admin/workers`): at least 10 characters, stored with the override record. */
    val reason: String? = null,
)

@Serializable data class IssueDto(val field: String, val code: String, val severity: String, val message: String = "", val relatedId: String? = null)

@Serializable
data class WorkerWriteResponse(
    val worker: WorkerDetail,
    val warnings: List<IssueDto> = emptyList(),
)

@Serializable
data class WorkerListItem(
    val id: String,
    val regionId: String,
    val displayName: String,
    val presentDistrict: String? = null,
    val status: String,
    val trade: String? = null,
    val aadhaarLast4: String? = null,
    val version: Int,
    val createdAt: String? = null,
)

@Serializable data class WorkerPage(val items: List<WorkerListItem>, val limit: Int, val offset: Int, val hasMore: Boolean)

@Serializable
data class NomineeView(
    val id: String,
    val workerId: String,
    val dependantId: String? = null,
    val fullName: String,
    val age: Int? = null,
    val relation: String,
    val phone: String? = null,
    val sharePercent: Double,
    val isMinor: Boolean = false,
    val guardianName: String? = null,
    val version: Int,
    val masked: Boolean = true,
)

@Serializable
data class NomineeRequest(
    val dependantId: String? = null,
    val fullName: String? = null,
    val fatherOrHusband: String? = null,
    val age: Int? = null,
    val relation: String? = null,
    val phone: String? = null,
    /** Sent as a plain decimal; the server sums shares exactly (hundredths). */
    val sharePercent: Double? = null,
    val isMinor: Boolean? = null,
    val guardianName: String? = null,
    val bankAccount: String? = null,
    val ifsc: String? = null,
    val version: Int? = null,
)

@Serializable data class NomineesReplaceRequest(val nominees: List<NomineeRequest>, val version: Int? = null)
@Serializable data class NomineesResponse(val nominees: List<NomineeView>, val warnings: List<IssueDto> = emptyList(), val version: Int)
@Serializable data class NomineeValidationResponse(val valid: Boolean, val errors: List<IssueDto> = emptyList(), val warnings: List<IssueDto> = emptyList())

@Serializable
data class DependantView(
    val id: String,
    val workerId: String,
    val fullName: String,
    val relation: String,
    val ageAtCapture: Int? = null,
    /** Today's age, from the day they were written down. */
    val age: Int? = null,
    val capturedOn: String? = null,
    val dob: String? = null,
    val gender: String? = null,
    val isStudent: Boolean = false,
    val schoolClass: String? = null,
    val isMinor: Boolean = false,
    val version: Int,
    val masked: Boolean = true,
)

@Serializable
data class EnrollmentView(
    val id: String,
    val workerId: String,
    val board: String,
    val formCode: String,
    val applicationNo: String? = null,
    val registrationNo: String? = null,
    val acknowledgementNo: String? = null,
    val membershipTerm: String,
    val enrolledOn: String? = null,
    val validUntil: String? = null,
    val renewalDueOn: String? = null,
    val status: String,
    val version: Int,
)

@Serializable data class CardNumberBody(val registrationNo: String)
@Serializable data class CardStepBody(val version: Int, val status: String)
/** What the card says. [renewed]: a new membership; without it the number, the date and the term of the current card are put right. */
@Serializable data class CardBody(val registrationNo: String, val approvedOn: String, val membershipTerm: String? = null, val renewed: Boolean = false, /** Only the card they have now is put right; a form on its way stays as it is. */ val right: Boolean = false)

@Serializable
data class ConsentView(
    val id: String,
    val workerId: String,
    val purpose: String,
    val noticeVersion: String,
    val language: String,
    val givenAt: String,
    val method: String,
    val withdrawnAt: String? = null,
    val givenBy: String = "",
    val version: Int,
)

@Serializable
data class ConsentRequest(
    val purpose: String,
    val noticeVersion: String,
    val language: String,
    val method: String,
    val givenAt: String? = null,
)

@Serializable data class WithdrawResponse(val consent: ConsentView, val workerStatus: String)
