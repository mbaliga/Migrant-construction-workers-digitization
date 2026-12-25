package support.ankita.api.validation

import java.time.LocalDate
import support.ankita.api.model.EnrollmentView

/** What the forms of one worker say about their card. The phone never says that a card is good, or need not be renewed, when nobody wrote its date down. */
class CardDates(forms: List<EnrollmentView>, private val today: LocalDate = LocalDate.now()) {
    /** The form that is on its way to the board. */
    val waiting: EnrollmentView? = forms.filter { it.status == "captured" || it.status == "submitted" }.maxByOrNull { it.id }

    /** The card that counts: the one that is approved, or else the last one that was. */
    val card: EnrollmentView? = forms.filter { it.validUntil != null && (it.status == "approved" || it.status == "lapsed") }
        .maxWithOrNull(compareBy<EnrollmentView>({ it.status == "approved" }, { it.validUntil }))
    val over: Boolean = card != null && (card.status == "lapsed" || card.validUntil!! < today.toString())
    val newest: EnrollmentView? = forms.maxByOrNull { it.id }      // ids are made in the order of time

    /** [WAITING]: a form is on its way, so nobody is told to renew a second time. [STATE]: there is no date to speak of, and the record says why: no card yet, or refused. */
    enum class Renewal { UNKNOWN, STATE, LATER, SOON, WAITING, OVER }

    /** [listed]: the state in the worker's record, which also knows the NGO's list. Null when it could not be read. */
    fun renewal(listed: String?): Renewal = when {
        card != null && !over && (card.renewalDueOn ?: card.validUntil!!) > today.toString() -> Renewal.LATER
        waiting != null -> Renewal.WAITING
        card != null -> if (over) Renewal.OVER else Renewal.SOON
        listed == null || listed == "approved" -> Renewal.UNKNOWN
        else -> Renewal.STATE
    }
}
