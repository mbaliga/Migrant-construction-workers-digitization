package org.bocw.shared.draft

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.DocumentAttached
import org.bocw.shared.enums.DurationUnit
import org.bocw.shared.enums.EnrollmentStatus
import org.bocw.shared.enums.Gender
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.enums.SignatureType
import org.bocw.shared.enums.SocialCategory
import org.bocw.shared.enums.Trade
import org.bocw.shared.enums.WorkerStatus
import org.bocw.shared.validation.Percent2

/*
 * Plain-Kotlin drafts whose properties mirror the worker / dependant / nominee / enrollment columns
 * (docs/architecture.md, V2/V3 migrations). A `_enc` column appears here as the plain value without the suffix
 * (the api encrypts it); a `_bidx` column appears as `<name>BidxInput`, the already-normalised text to HMAC.
 * toString never prints values.
 */

data class WorkerDraft(
    val id: String,
    val fullName: String,                       // full_name_enc
    val nameBidxInput: String,                  // name_bidx input
    val phone: String?,                         // phone_enc, E.164
    val phoneBidxInput: String?,                // phone_bidx input (E.164)
    val photoObjectKey: String?,
    val aadhaarLast4: String?,
    val aadhaarRef: String?,                    // aadhaar_ref_enc: 12 digits, separate key
    val rationCardNo: String?,                  // ration_card_no_enc (normalised)
    val rationCardBidxInput: String?,
    val voterId: String?,                       // voter_id_enc
    val eshramUan: String?,                     // eshram_uan_enc
    val socialCategory: SocialCategory?,        // social_category_enc: OWN key, restricted
    val dob: LocalDate?,                        // dob_enc
    val ageDeclared: Int?,
    val birthYear: Int?,
    val gender: Gender?,
    val fatherOrHusband: String?,               // father_or_husband_enc
    val permanentAddress: String?,              // permanent_address_enc
    val presentAddress: String?,                // present_address_enc
    val presentDistrict: String?,
    val currentSiteId: String?,
    val employerName: String?,
    val employerAddress: String?,
    val trade: Trade?,
    val workDurationValue: Int?,
    val workDurationUnit: DurationUnit?,
    val bankAccount: String?,                   // bank_account_enc
    val bankName: String?,
    val bankBranch: String?,
    val bankVillageTown: String?,
    val ifsc: String?,
    val hasJanashreeBima: Boolean?,
    val hasAamAadmiBima: Boolean?,
    val hasAarogyasri: Boolean?,
    val isMigrant: Boolean,
    val originVillageTown: String?,
    val originDistrict: String?,
    val originState: String?,
    val migrationNotesEn: String?,
    val preferredLanguage: String?,
    val status: WorkerStatus,
) { override fun toString() = "WorkerDraft(id=$id)" }

data class DependantDraft(
    val id: String,
    val workerId: String,
    val fullName: String,                       // full_name_enc
    val relation: String,                       // Relation code, or the cleaned original text when unrecognised
    val ageAtCapture: Int?,
    val capturedOn: LocalDate,
    val dob: LocalDate?,                        // dob_enc
    val gender: Gender?,
    val isStudent: Boolean?,
    val schoolClass: String?,
    val disability: Boolean?,
) { override fun toString() = "DependantDraft(id=$id)" }

data class NomineeDraft(
    val id: String,
    val workerId: String,
    /** Link intent: id of the [DependantDraft] this nominee is the same person as (spouse rule), if any. */
    val dependantId: String?,
    val fullName: String,                       // full_name_enc
    val fatherOrHusband: String?,               // father_or_husband_enc
    val age: Int?,
    val relation: String,
    val phone: String?,                         // phone_enc, E.164
    val sharePercent: Percent2,
    val isMinor: Boolean,
    val guardianName: String?,                  // guardian_name_enc
    val bankAccount: String?,                   // bank_account_enc
    val ifsc: String?,
) { override fun toString() = "NomineeDraft(id=$id)" }

data class EnrollmentDraft(
    val id: String,
    val workerId: String,
    val board: String,
    val formCode: String,
    val applicationNo: String?,
    val registrationNo: String?,
    val acknowledgementNo: String?,
    val membershipTerm: MembershipTerm?,        // null only when the form gave neither term nor a valid fee pair
    val registrationFeeInr: Int?,
    val membershipFeeInr: Int?,
    val feePaidOn: LocalDate?,
    val declaredOn: LocalDate?,
    val declaredPlace: String?,
    val signatureType: SignatureType?,
    val documentsAttached: List<DocumentAttached>,
    val enrolledOn: LocalDate?,
    val validUntil: LocalDate?,
    val renewalDueOn: LocalDate?,
    val captureBundleId: String?,
    val status: EnrollmentStatus,
) { override fun toString() = "EnrollmentDraft(id=$id)" }
