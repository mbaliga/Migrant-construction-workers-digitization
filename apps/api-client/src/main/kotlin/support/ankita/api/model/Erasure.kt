package support.ankita.api.model

import kotlinx.serialization.Serializable

/** The worker's side of deleting their record for good: nothing happens before they, a field tech and an admin have each said yes. */
@Serializable
data class MyErasure(val open: Boolean, val youConfirmed: Boolean = false, val staffConfirmed: Boolean = false, val askedAt: String? = null, val expiresAt: String? = null)

/** An open request, as the field team and the admin see it. */
@Serializable
data class ErasureItem(
    val id: String, val workerId: String, val name: String, val district: String? = null, val askedBy: String, val reason: String? = null,
    val workerConfirmed: Boolean = false, val techConfirmed: Boolean = false, val missing: List<String> = emptyList(),
    val family: FamilyYes? = null,
)

/** The worker cannot answer any more, and somebody of the family has said yes: set only on a hidden record, and two admins come after it. */
@Serializable
data class FamilyYes(val cannot: String, val name: String, val relation: String, val papers: List<String> = emptyList())

/** A hidden record in the field tech's area. */
@Serializable
data class HiddenRecord(val workerId: String, val name: String, val district: String? = null, val hiddenAt: String, val reason: String? = null, val asked: Boolean = false)

@Serializable data class ErasureAsk(val reason: String)
