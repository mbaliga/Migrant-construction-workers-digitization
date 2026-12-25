package support.ankita.field.tech

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch
import support.ankita.api.http.ApiException
import support.ankita.api.validation.BoardDate
import support.ankita.api.validation.CardDates
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
import support.ankita.core.ui.Load
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.rememberLoad
import support.ankita.field.R
import support.ankita.field.ui.LocalFieldApp

/** A one-time code for a worker who cannot sign in by SMS alone, with the worker in front of the tech. Shown once, works once; a new one cancels the one before. */
@Composable
internal fun SignInCodeStep(workerId: String) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    var code by remember(workerId) { mutableStateOf<String?>(null) }
    var error by remember(workerId) { mutableStateOf<Int?>(null) }
    var busy by remember(workerId) { mutableStateOf(false) }
    val shown = code
    if (shown == null) {
        QuietButton(stringResource(R.string.f_signin_code), enabled = !busy, onClick = {
            busy = true
            error = null
            scope.launch {
                try {
                    code = app.core.api.signInCode(workerId).code
                } catch (e: Exception) {
                    error = ErrorText.of(e)
                } finally {
                    busy = false
                }
            }
        })
    } else {
        Text(shown, style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.f_signin_code_shown), style = MaterialTheme.typography.bodyMedium)
    }
    error?.let { Text("⚠ " + stringResource(it), color = MaterialTheme.colorScheme.error) }
}

/**
 * What became of the form at the board, and what the card says: number, date, 1 or 5 years. The current card can be put right or renewed, and somebody who
 * is only on the NGO's list gets their first card here. Benefits open for the worker with the date.
 */
@Composable
internal fun CardStep(workerId: String) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    var dates by remember(workerId) { mutableStateOf(CardDates(emptyList())) }
    var open by remember(workerId) { mutableStateOf(false) }
    var number by remember(workerId) { mutableStateOf("") }
    var on by remember(workerId) { mutableStateOf("") }
    var term by remember(workerId) { mutableStateOf("") }
    var no by remember(workerId) { mutableStateOf(false) }
    var fix by remember(workerId) { mutableStateOf(false) }      // the card they have now, while its renewal is with the board: its own values in the boxes
    var back by remember(workerId) { mutableStateOf<String?>(null) }
    var saved by remember(workerId) { mutableStateOf<Int?>(null) }
    var error by remember(workerId) { mutableStateOf<Int?>(null) }
    var busy by remember(workerId) { mutableStateOf(false) }
    suspend fun load() {
        val d = CardDates(app.core.api.enrollments(workerId).value)
        dates = d
        number = d.card?.registrationNo ?: app.core.api.workerRecord(workerId).registrationNo.orEmpty()
        on = d.card?.enrolledOn?.takeIf { d.waiting?.status != "submitted" }?.let(BoardDate::write).orEmpty()
        term = (d.waiting?.takeIf { it.status == "submitted" } ?: d.card ?: d.newest)?.membershipTerm.orEmpty()
        no = false
        fix = false
        back = null
        open = true
    }
    fun go(done: Int?, block: suspend () -> Unit) {
        busy = true
        error = null
        saved = null
        scope.launch {
            try {
                block()
                load()
                saved = done
            } catch (e: Exception) {
                error = when ((e as? ApiException)?.code) {
                    "registration_no_in_use" -> R.string.f_card_no_used
                    "no_form_yet" -> R.string.f_card_no_form
                    "validation_failed" -> R.string.f_card_not_newer
                    else -> ErrorText.of(e)
                }
            } finally {
                busy = false
            }
        }
    }
    if (!open) {
        QuietButton(stringResource(R.string.f_card_step), enabled = !busy, onClick = { go(null) {} })
    } else {
        val way = dates.waiting
        val card = dates.card
        val day = BoardDate.parse(on)
        val hasNumber = number.count(Char::isDigit) >= 4
        val whole = !busy && hasNumber && day != null && term.isNotEmpty()
        fun write(renewed: Boolean, done: Int, right: Boolean = false) = go(done) { app.core.api.card(workerId, number.trim(), day!!, term, renewed, right) }
        Text(stringResource(R.string.f_card_step), style = MaterialTheme.typography.titleMedium)
        card?.let { Text(stringResource(if (dates.over) R.string.f_card_over else R.string.f_card_until, BoardDate.write(it.validUntil!!)), style = MaterialTheme.typography.bodyLarge) }
        Text(
            stringResource(
                when {
                    way?.status == "captured" -> R.string.f_card_filled
                    fix -> R.string.f_card_wrong_now
                    way != null -> R.string.f_card_waiting
                    card != null -> R.string.f_card_change
                    dates.newest?.status == "rejected" -> R.string.f_card_refused_next
                    else -> R.string.f_card_first
                },
            ), style = MaterialTheme.typography.bodyLarge,
        )
        if (way?.status == "captured") {
            BigButton(stringResource(R.string.f_card_sent), enabled = !busy, onClick = { go(R.string.f_card_waiting) { app.core.api.cardStep(way.id, way.version, "submitted") } })
            val why = back
            if (why == null) QuietButton(stringResource(R.string.f_card_back), enabled = !busy, onClick = { back = "" })
            else {
                InputField(why, { back = it.take(200) }, stringResource(R.string.f_step_reason))
                QuietButton(stringResource(R.string.f_card_back_sure), enabled = !busy && why.trim().length >= 3, onClick = { go(R.string.f_card_back_done) { app.core.api.takeFormBack(way.id, why.trim()) } })
            }
            if (card != null) Text(stringResource(R.string.f_card_wrong_now), style = MaterialTheme.typography.bodyLarge)
        }
        if (way?.status != "captured" || card != null) {
            InputField(number, { number = it.uppercase().take(40); saved = null }, stringResource(R.string.f_card_no_label))
            InputField(on, { on = it.take(10); saved = null }, stringResource(R.string.f_card_date), error = if (on.length >= 8 && day == null) stringResource(R.string.f_card_date_wrong) else null)
            Text(stringResource(R.string.f_term), style = MaterialTheme.typography.titleMedium)
            Choice(term == "1y", stringResource(R.string.f_term_1)) { term = "1y" }
            Choice(term == "5y", stringResource(R.string.f_term_5)) { term = "5y" }
            when {
                way?.status == "captured" -> QuietButton(stringResource(R.string.f_card_right), enabled = whole, onClick = { write(false, R.string.f_card_right_done, right = true) })
                fix -> {
                    BigButton(stringResource(R.string.f_card_right), enabled = whole, onClick = { write(false, R.string.f_card_right_done, right = true) })
                    QuietButton(stringResource(R.string.f_card_fix_not), enabled = !busy, onClick = { go(null) {} })
                }
                way != null -> {
                    BigButton(stringResource(R.string.f_card_yes), enabled = whole, onClick = { write(card != null, R.string.f_card_yes_done) })
                    if (!no) QuietButton(stringResource(R.string.f_card_no_answer), enabled = !busy, onClick = { no = true })
                    else QuietButton(stringResource(R.string.f_card_no_sure), enabled = !busy, onClick = { go(R.string.f_card_refused) { app.core.api.cardStep(way.id, way.version, "rejected") } })
                    if (card != null) QuietButton(stringResource(R.string.f_card_fix), enabled = !busy, onClick = {
                        fix = true
                        saved = null
                        number = card.registrationNo.orEmpty()
                        on = card.enrolledOn?.let(BoardDate::write).orEmpty()
                        term = card.membershipTerm.orEmpty()
                    })
                }
                card != null -> {
                    BigButton(stringResource(R.string.f_card_renewed), enabled = whole && on != card.enrolledOn?.let(BoardDate::write), onClick = { write(true, R.string.f_card_renewed_done) })
                    QuietButton(stringResource(R.string.f_card_right), enabled = whole, onClick = { write(false, R.string.f_card_right_done, right = true) })
                }
                else -> {
                    BigButton(stringResource(R.string.f_card_write), enabled = whole, onClick = { write(false, R.string.f_card_yes_done) })
                    QuietButton(stringResource(R.string.f_card_no_save), enabled = !busy && hasNumber, onClick = { go(R.string.f_card_no_saved) { app.core.api.setCardNumber(workerId, number.trim()) } })
                }
            }
        }
        saved?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyLarge) }
    }
    error?.let { Text("⚠ " + stringResource(it), color = MaterialTheme.colorScheme.error) }
}

/** Two people on one mobile: from now on the SMS code alone opens neither record, also not for the one who was there first. */
@Composable
internal fun OthersOnMobile(workerIds: List<String>) {
    val app = LocalFieldApp.current
    Text(stringResource(R.string.f_shared_note), style = MaterialTheme.typography.bodyLarge)
    workerIds.forEach { id ->
        val name = rememberLoad(id) { app.mirror.get("worker", id)?.str("full_name") ?: app.core.api.workerRecord(id).name }
        Text((name.state as? Load.Ready)?.value ?: "…", style = MaterialTheme.typography.titleMedium)
        SignInCodeStep(id)
    }
}
