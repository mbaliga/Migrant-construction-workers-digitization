package support.ankita.api.model

import kotlinx.serialization.Serializable

/** `GET /v1/me/record` and `GET /v1/workers/{id}/record`: which camps a worker came to and what became of the labour card. */
@Serializable
data class WorkerRecord(
    val workerId: String, val masked: Boolean = false, val name: String, val phone: String? = null, val district: String? = null, val village: String? = null,
    val registrationNo: String? = null, val receiptNo: String? = null,
    /** not_applied, filled, lapsed, waiting, renewal, approved, not_approved, rejected */
    val cardStatus: String = "not_applied",
    /** yes, no, or unknown: nobody wrote it down. Never show unknown as no. */
    val cardReceived: String = "unknown",
    /** Too many wrong tries: the PIN rests, and a code from staff lets them make a new one. */
    val pinPaused: Boolean = false,
    val isRenewal: Boolean = false, val validUntil: String? = null, val renewalDueOn: String? = null, val camps: List<CampVisit> = emptyList(),
)

@Serializable data class CampVisit(val date: String? = null, val district: String, val mandal: String? = null, val site: String? = null)

@Serializable data class RecordRow(val workerId: String, val displayName: String, val district: String? = null, val cardStatus: String = "not_applied")
@Serializable data class RecordPage(val items: List<RecordRow>, val hasMore: Boolean = false)
@Serializable data class SignInCode(val code: String, val expiresAt: String)
