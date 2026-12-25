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
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.rememberLoad
import support.ankita.core.ui.Load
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

/** The number on the card, when the board has given one: with it and a PIN the worker signs in without any mobile. */
@Composable
internal fun CardNumberStep(workerId: String) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    var form by remember(workerId) { mutableStateOf<EnrollmentView?>(null) }
    var number by remember(workerId) { mutableStateOf("") }
    var saved by remember(workerId) { mutableStateOf(false) }
    var error by remember(workerId) { mutableStateOf<Int?>(null) }
    var busy by remember(workerId) { mutableStateOf(false) }
    fun go(block: suspend () -> Unit) {
        busy = true
        error = null
        saved = false
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                error = if ((e as? ApiException)?.code == "registration_no_in_use") R.string.f_card_no_used else ErrorText.of(e)
            } finally {
                busy = false
            }
        }
    }
    suspend fun load() {
        form = app.core.api.enrollments(workerId).value.filter { it.status != "rejected" }.maxByOrNull { it.enrolledOn.orEmpty() + it.id }
        number = form?.registrationNo.orEmpty()
    }
    val open = form
    if (open == null) {
        QuietButton(stringResource(R.string.f_card_no), enabled = !busy, onClick = { go { load(); if (form == null) error = R.string.f_card_no_form } })
    } else {
        InputField(number, { number = it.uppercase().take(40); saved = false }, stringResource(R.string.f_card_no_label))
        BigButton(stringResource(R.string.f_card_no_save), enabled = !busy && number.count(Char::isDigit) >= 4 && number.trim() != open.registrationNo, onClick = {
            go { app.core.api.setCardNumber(open.id, open.version, number.trim()); load(); saved = true }
        })
        if (saved) Text(stringResource(R.string.f_card_no_saved), style = MaterialTheme.typography.bodyLarge)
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
