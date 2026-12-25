package support.ankita.api.http

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.IOException

/** RFC 7807 problem+json as the API sends it. `errors[]` holds field + code, never submitted values. */
@Serializable
data class Problem(
    val type: String? = null,
    val title: String? = null,
    val status: JsonElement? = null,
    val detail: String? = null,
    val code: String? = null,
    val requestId: String? = null,
    val errors: List<ProblemFieldError> = emptyList(),
    val currentVersion: Int? = null,
    val conflictId: String? = null,
    /** With `worker_choice_needed`: several workers use this phone, say which one with this ticket. */
    val choiceTicket: String? = null,
    /** With `duplicate_phone` and `person_differs`: the record that has this mobile, when the caller may see it. */
    val existingWorkerId: String? = null,
    /** Enough of that person to recognise them by. */
    val existingInitials: String? = null,
    val existingAge: Int? = null,
    /** With `maybe_listed`: the people who have a record and this name, as far as the caller may see them. */
    val listed: List<ListedPerson> = emptyList(),
    /** There are more of them than [listed]: the end of the card number narrows it down. */
    val more: Boolean = false,
    /** Another district has somebody with this name too. */
    val elsewhere: Boolean = false,
    /** With `other_district`: `mobile` or `name`. */
    val by: String? = null,
    /** With `said_before`: somebody has looked again already, and found nobody. */
    val looked: Boolean = false,
    /** With `old_mobile`: how the mobile in the record ends. */
    val phoneEnds: String? = null,
) {
    val statusCode: Int? get() = (status as? JsonPrimitive)?.intOrNull
}

@Serializable data class ListedPerson(val workerId: String, val village: String? = null, val district: String? = null, val age: Int? = null, val cardEnds: String? = null, val phoneEnds: String? = null)

@Serializable data class ProblemFieldError(val field: String? = null, val code: String? = null)

/**
 * Any non-2xx answer. The message carries status, stable code and request id only (safe to log); switch on [code]
 * and translate it in the app.
 */
class ApiException(val status: Int, val problem: Problem?) :
    Exception("HTTP $status code=${problem?.code ?: "-"} request_id=${problem?.requestId ?: "-"}") {
    val code: String? get() = problem?.code
    val isAuth: Boolean get() = status == 401
    val isConflict: Boolean get() = status == 409
    val isValidation: Boolean get() = status == 422
    val isNotFound: Boolean get() = status == 404
    /** The server is restarting or busy: what was saved is still right, and nobody has been signed out. */
    val isServerTrouble: Boolean get() = status in 500..599 && status != 501
}

/** No connection, timeout or TLS failure: the request may be retried later; cached data should be shown. */
class OfflineException(cause: IOException) : Exception("network unavailable: ${cause.javaClass.simpleName}", cause)

/** The session ended (refresh failed or no refresh token, e.g. an emulation token expired): go back to login. */
class SessionExpiredException : Exception("session expired")
