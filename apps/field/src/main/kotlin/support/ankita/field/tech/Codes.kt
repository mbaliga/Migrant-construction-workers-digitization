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
import support.ankita.api.model.EnrollmentView
import support.ankita.api.validation.BoardDate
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

/** What became of the form at the board, written down step by step. Benefits open for the worker only when the card is written down as approved. */
@Composable
internal fun CardStep(workerId: String) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    var form by remember(workerId) { mutableStateOf<EnrollmentView?>(null) }
    var open by remember(workerId) { mutableStateOf(false) }
    var number by remember(workerId) { mutableStateOf("") }
    var on by remember(workerId) { mutableStateOf("") }
    var no by remember(workerId) { mutableStateOf(false) }
    var saved by remember(workerId) { mutableStateOf<Int?>(null) }
    var error by remember(workerId) { mutableStateOf<Int?>(null) }
    var busy by remember(workerId) { mutableStateOf(false) }
    suspend fun load() {
        form = app.core.api.enrollments(workerId).value.maxByOrNull { it.id }      // the newest one: ids are made in the order of time
        number = form?.registrationNo ?: app.core.api.workerRecord(workerId).registrationNo.orEmpty()
        no = false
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
        val e = form
        Text(stringResource(R.string.f_card_step), style = MaterialTheme.typography.titleMedium)
        when (e?.status) {
            "captured" -> {
                Text(stringResource(R.string.f_card_filled), style = MaterialTheme.typography.bodyLarge)
                BigButton(stringResource(R.string.f_card_sent), enabled = !busy, onClick = { go(R.string.f_card_waiting) { app.core.api.cardStep(e.id, e.version, "submitted") } })
            }
            "submitted" -> {
                val day = BoardDate.parse(on)
                Text(stringResource(R.string.f_card_waiting), style = MaterialTheme.typography.bodyLarge)
                InputField(number, { number = it.uppercase().take(40) }, stringResource(R.string.f_card_no_label))
                InputField(on, { on = it.take(10) }, stringResource(R.string.f_card_date), error = if (on.length >= 8 && day == null) stringResource(R.string.f_card_date_wrong) else null)
                BigButton(stringResource(R.string.f_card_yes), enabled = !busy && day != null && number.count(Char::isDigit) >= 4, onClick = {
                    go(R.string.f_card_yes_done) { app.core.api.cardStep(e.id, e.version, "approved", number.trim(), day) }
                })
                if (!no) QuietButton(stringResource(R.string.f_card_no_answer), enabled = !busy, onClick = { no = true })
                else QuietButton(stringResource(R.string.f_card_no_sure), enabled = !busy, onClick = { go(R.string.f_card_refused) { app.core.api.cardStep(e.id, e.version, "rejected") } })
            }
            "rejected" -> Text(stringResource(R.string.f_card_refused), style = MaterialTheme.typography.bodyLarge)
            else -> {
                e?.validUntil?.let { Text(stringResource(R.string.f_card_until, it), style = MaterialTheme.typography.bodyLarge) }
                InputField(number, { number = it.uppercase().take(40); saved = null }, stringResource(R.string.f_card_no_label))
                BigButton(stringResource(R.string.f_card_no_save), enabled = !busy && number.count(Char::isDigit) >= 4, onClick = {
                    go(R.string.f_card_no_saved) { app.core.api.setCardNumber(workerId, number.trim()) }
                })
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
