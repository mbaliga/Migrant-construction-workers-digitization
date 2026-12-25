package support.ankita.api.model

import kotlinx.serialization.Serializable

@Serializable
data class UploadTarget(
    val kind: String,
    val id: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val expiresAt: String? = null,
)

/** A form from the field as the lists show it. [workerId] is null until it is somebody's record; [recordProblem] says why it waits. */
@Serializable
data class BundleSummary(
    val id: String,
    val status: String,
    val version: Int,
    val capturedAt: String,
    val workerId: String? = null,
    val recordProblem: String? = null,
    val techCode: String? = null,
    val district: String? = null,
)

/** `POST /v1/bundles` answer (201 new, 200 repeat with fresh URLs for files still missing). */
@Serializable
data class BundleCreated(val bundle: BundleSummary, val uploads: List<UploadTarget> = emptyList())

@Serializable data class BundlePage(val items: List<BundleSummary>, val hasMore: Boolean = false)

@Serializable data class BundleField(val fieldKey: String, val value: String? = null)

@Serializable
data class BundleDetail(val id: String, val status: String, val version: Int, val workerId: String? = null, val fields: List<BundleField> = emptyList()) {
    fun value(key: String): String = fields.firstOrNull { it.fieldKey == key }?.value.orEmpty()
}

@Serializable data class FieldPatch(val fieldKey: String, val value: String)
@Serializable data class FieldsPatch(val version: Int, val fields: List<FieldPatch>)
/** [samePerson]: staff have looked at both, although the name or the age differs. [sharedPhone]: it is somebody else on the same mobile.
 * [notListed]: it is none of the people with a record and this name. One answer can bring up the next question, so all of them go along. */
@Serializable data class FormRecordBody(val workerId: String? = null, val samePerson: Boolean? = null, val sharedPhone: Boolean? = null, val version: Int? = null, val notListed: Boolean? = null, /** Of the people with this name, list only those whose card number ends like this. */ val cardEnds: String? = null, /** They were registered before and nobody fits: look again by another spelling, an old mobile or the card number. */ val lookFor: String? = null, /** The form knows no mobile, the record has one: `keep` or `gone`. */ val oldMobile: String? = null)

/** `POST /v1/bundles/{id}/record`: the form is a worker's record now. [signIn]: `phone`, or `staff_code` for a worker without a mobile of their own. */
@Serializable data class FormRecord(val bundle: BundleSummary, val workerId: String, val created: Boolean, val signIn: String, /** The others on a shared mobile: the SMS alone does not open their record any more. */ val sharesWith: List<String> = emptyList(), /** False: nothing new goes to the board, because a form is on its way or the card is good for longer. */ val newForm: Boolean? = null)
