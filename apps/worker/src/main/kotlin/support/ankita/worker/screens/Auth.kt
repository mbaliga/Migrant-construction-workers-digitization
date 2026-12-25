package support.ankita.worker.screens

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import support.ankita.api.http.ApiException
import support.ankita.api.validation.FormRules
import support.ankita.core.Settings
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.Tokens
import support.ankita.worker.LoginFlow
import support.ankita.worker.R
import support.ankita.worker.finishLogin
import support.ankita.worker.ui.LocalWorkerApp
import support.ankita.worker.ui.WScreen

/** W1: first-run language pick; each button is labelled in its own script so no reading of English is needed. */
@Composable
fun LanguageScreen(onPicked: (String) -> Unit) {
    WScreen(stringResource(R.string.w_lang_title), "", onBack = null, picture = support.ankita.core.R.drawable.pic_workerclear, ground = Tokens.Marigold) {
        // two in a row, so that all eight are in sight on a small phone: nobody should have to guess that their language is further down
        Settings.LANGUAGES.entries.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                pair.forEach { (lang, name) -> BigButton(name, onClick = { onPicked(lang) }, modifier = Modifier.weight(1f)) }
            }
        }
    }
}

/** W2: phone number, then an OTP by SMS. */
@Composable
fun PhoneScreen(onCodeSent: () -> Unit, onUsePin: () -> Unit, onStaffCode: () -> Unit, onLanguage: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    var phone by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val invalid = stringResource(R.string.w_phone_invalid)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    WScreen(stringResource(R.string.w_phone_title), stringResource(R.string.w_phone_hint), onBack = null, picture = support.ankita.core.R.drawable.pic_smsclear) {
        Text(stringResource(R.string.w_phone_hint), style = MaterialTheme.typography.bodyLarge)
        InputField(phone, { phone = it.take(16); error = null }, stringResource(R.string.w_phone_label), keyboard = KeyboardType.Phone, error = error, complete = FormRules.isWholePhone(phone))
        BigButton(stringResource(R.string.w_send_code), icon = Icons.Filled.Phone, enabled = !busy, onClick = {
            val e164 = FormRules.phoneE164(phone)
            if (e164 == null) {
                error = invalid
                return@BigButton
            }
            busy = true
            scope.launch {
                try {
                    app.core.api.requestOtp(e164, "login")
                    LoginFlow.phoneE164 = e164
                    LoginFlow.purpose = "login"
                    onCodeSent()
                } catch (e: Exception) {
                    error = ctx.getString(ErrorText.of(e))
                } finally {
                    busy = false
                }
            }
        })
        QuietButton(stringResource(R.string.w_use_pin), onClick = onUsePin, icon = Icons.Filled.Lock)
        QuietButton(stringResource(R.string.w_staff_use), onClick = onStaffCode, icon = Icons.Filled.Person)
        TextButton(onClick = onLanguage) { Text(stringResource(R.string.w_language)) }
    }
}

/** A wrong code or PIN has its own words: "please sign in again" is for a session that has ended. */
private fun wrongOr(e: Exception, wrong: Int): Int = if ((e as? ApiException)?.isAuth == true) wrong else ErrorText.of(e)

/** No SMS, or too late with it: another one, to the same number. */
@Composable
private fun CodeAgain(phone: String?, purpose: String, busy: Boolean, onBusy: (Boolean) -> Unit, onSaid: (String?) -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    QuietButton(stringResource(R.string.w_code_again), enabled = !busy && phone != null, icon = Icons.Filled.Refresh, onClick = {
        onBusy(true)
        scope.launch {
            onSaid(
                try {
                    app.core.api.requestOtp(phone!!, purpose)
                    null
                } catch (e: Exception) {
                    ctx.getString(ErrorText.of(e))
                },
            )
            onBusy(false)
        }
    })
}

/** W2 (second half): the 6-digit code. */
@Composable
fun OtpScreen(onBack: () -> Unit, onSignedIn: (firstLogin: Boolean) -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    // Android may close the app while the SMS is being read: the number the code went to comes back with the page
    val sentTo = rememberSaveable { LoginFlow.phoneE164.orEmpty() }
    remember { (LoginFlow.phoneE164 ?: sentTo.ifEmpty { null }).also { LoginFlow.phoneE164 = it } }
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val wrongApp = stringResource(R.string.w_wrong_app)
    var ticket by remember { mutableStateOf<String?>(null) }
    ticket?.let { t ->
        WhichWorker(t, onBack = onBack) {
            if (finishLogin(app)) {
                LoginFlow.phoneE164 = null
                onSignedIn(true)
            }
        }
        return
    }
    WScreen(stringResource(R.string.w_otp_title), stringResource(R.string.w_otp_hint), onBack = onBack, picture = support.ankita.core.R.drawable.pic_codeclear) {
        Text(stringResource(R.string.w_otp_hint), style = MaterialTheme.typography.bodyLarge)
        InputField(code, { code = it.filter(Char::isDigit).take(6); error = null }, stringResource(R.string.w_otp_label), keyboard = KeyboardType.NumberPassword, error = error, complete = code.length == 6)
        BigButton(stringResource(R.string.w_verify), icon = Icons.Filled.Check, enabled = !busy && code.length == 6, onClick = {
            val phone = LoginFlow.phoneE164 ?: return@BigButton onBack()
            busy = true
            scope.launch {
                try {
                    app.core.api.verifyOtp(phone, code)
                    if (finishLogin(app)) {
                        LoginFlow.phoneE164 = null
                        onSignedIn(true)
                    } else {
                        error = wrongApp
                    }
                } catch (e: Exception) {
                    ticket = e.choiceTicket()
                    if (ticket == null) error = ctx.getString(if ((e as? ApiException)?.code == "no_worker_record") R.string.w_staff_number else wrongOr(e, R.string.w_e_code))
                } finally {
                    busy = false
                }
            }
        })
        CodeAgain(LoginFlow.phoneE164, "login", busy, { busy = it }, { error = it; code = "" })
    }
}

/** Several workers use this phone: a right code was not enough, and the server never says who the others are. */
private fun Exception.choiceTicket(): String? = (this as? ApiException)?.takeIf { it.code == "worker_choice_needed" }?.problem?.choiceTicket

@Composable
private fun WhichWorker(ticket: String, onBack: () -> Unit, onChosen: suspend () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    var last by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var byPin by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    WScreen(stringResource(R.string.w_many_title), stringResource(R.string.w_many_hint), onBack = onBack, picture = support.ankita.core.R.drawable.pic_codeclear) {
        Text(stringResource(R.string.w_many_hint), style = MaterialTheme.typography.bodyLarge)
        // one box at a time, so that the button stays above the keyboard of a small phone; a PIN is never shown on a phone that others use too
        if (byPin) InputField(pin, { pin = it.filter(Char::isDigit).take(4); error = null }, stringResource(R.string.w_pin_or), keyboard = KeyboardType.NumberPassword, secret = true, error = error, complete = pin.length == 4)
        else InputField(last, { last = it.take(40); error = null }, stringResource(R.string.w_last_digits), error = error)
        BigButton(stringResource(R.string.w_verify), icon = Icons.Filled.Check, enabled = !busy && (if (byPin) pin.length == 4 else last.count(Char::isDigit) >= 4), onClick = {
            busy = true
            scope.launch {
                try {
                    app.core.api.chooseWorker(ticket, last.trim(), pin.ifEmpty { null })
                    onChosen()
                } catch (e: Exception) {
                    error = ctx.getString(
                        when ((e as? ApiException)?.code) {
                            "wrong_digits" -> R.string.w_last_wrong
                            "more_digits_needed" -> R.string.w_last_whole
                            "invalid_choice_ticket" -> R.string.w_staff_wrong_code
                            "too_many_tries" -> R.string.w_err_tries
                            else -> ErrorText.of(e)
                        },
                    )
                } finally {
                    busy = false
                }
            }
        })
        QuietButton(stringResource(if (byPin) R.string.w_last_digits else R.string.w_pin_or), onClick = { byPin = !byPin; last = ""; pin = ""; error = null })
    }
}

/** A worker without a phone: the one-time code from staff, then a PIN. */
@Composable
fun StaffCodeScreen(onBack: () -> Unit, onSignedIn: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    WScreen(stringResource(R.string.w_staff_title), stringResource(R.string.w_staff_hint), onBack = onBack, picture = support.ankita.core.R.drawable.pic_secretclear) {
        Text(stringResource(R.string.w_staff_hint), style = MaterialTheme.typography.bodyLarge)
        InputField(code, { code = it.uppercase().take(32); error = null }, stringResource(R.string.w_otp_label), error = error)
        BigButton(stringResource(R.string.w_verify), icon = Icons.Filled.Check, enabled = !busy && code.count(Char::isLetterOrDigit) >= 10, onClick = {
            busy = true
            scope.launch {
                try {
                    app.core.api.codeLogin(code.trim())
                    if (finishLogin(app)) onSignedIn()
                } catch (e: Exception) {
                    error = ctx.getString(if ((e as? ApiException)?.code == "invalid_code") R.string.w_staff_wrong else ErrorText.of(e))
                } finally {
                    busy = false
                }
            }
        })
    }
}

/** W3: set a PIN for SIM changes (skippable). */
@Composable
fun SetPinScreen(onDone: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val mismatch = stringResource(R.string.w_pin_mismatch)
    val simple = stringResource(R.string.w_pin_simple)
    WScreen(stringResource(R.string.w_setpin_title), stringResource(R.string.w_setpin_hint), onBack = null, picture = support.ankita.core.R.drawable.pic_secretclear) {
        Text(stringResource(R.string.w_setpin_hint), style = MaterialTheme.typography.bodyLarge)
        InputField(pin, { pin = it.filter(Char::isDigit).take(4); error = null }, stringResource(R.string.w_pin_label), keyboard = KeyboardType.NumberPassword, secret = true, complete = pin.length == 4)
        InputField(again, { again = it.filter(Char::isDigit).take(4); error = null }, stringResource(R.string.w_pin_again), keyboard = KeyboardType.NumberPassword, secret = true, error = error, complete = again.length == 4)
        BigButton(stringResource(R.string.w_save), icon = Icons.Filled.Lock, enabled = !busy, onClick = {
            when {
                pin != again -> error = mismatch
                FormRules.pin(pin) != null -> error = simple
                else -> {
                    busy = true
                    scope.launch {
                        try {
                            app.core.api.setPin(pin)
                            onDone()
                        } catch (e: Exception) {
                            error = if ((e as? ApiException)?.code == "weak_pin") simple else ctx.getString(ErrorText.of(e))
                        } finally {
                            busy = false
                        }
                    }
                }
            }
        })
        QuietButton(stringResource(R.string.w_skip), onClick = onDone)
    }
}

/** W4: PIN login when the SIM changed. */
@Composable
fun PinLoginScreen(onBack: () -> Unit, onSignedIn: () -> Unit, onForgot: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    var phone by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val invalid = stringResource(R.string.w_phone_invalid)
    val wrongApp = stringResource(R.string.w_wrong_app)
    var byCard by remember { mutableStateOf(false) }
    var card by remember { mutableStateOf("") }
    val wrongCard = stringResource(R.string.w_card_wrong)
    WScreen(stringResource(R.string.w_pinlogin_title), stringResource(R.string.w_pinlogin_title), onBack = onBack, picture = support.ankita.core.R.drawable.pic_secretclear) {
        if (byCard) InputField(card, { card = it.uppercase().take(40); error = null }, stringResource(R.string.w_card_label))
        else InputField(phone, { phone = it.take(16); error = null }, stringResource(R.string.w_phone_label), keyboard = KeyboardType.Phone, complete = FormRules.isWholePhone(phone))
        InputField(pin, { pin = it.filter(Char::isDigit).take(4); error = null }, stringResource(R.string.w_pin_label), keyboard = KeyboardType.NumberPassword, secret = true, error = error, complete = pin.length == 4)
        BigButton(stringResource(R.string.w_sign_in), icon = Icons.Filled.Lock, enabled = !busy && pin.length == 4, onClick = {
            val e164 = if (byCard) null else FormRules.phoneE164(phone) ?: run { error = invalid; return@BigButton }
            busy = true
            scope.launch {
                try {
                    if (e164 != null) app.core.api.pinLogin(e164, pin) else app.core.api.pinLoginWithCard(card.trim(), pin)
                    if (finishLogin(app)) onSignedIn() else { error = wrongApp }
                } catch (e: Exception) {
                    error = if (byCard && (e as? ApiException)?.isAuth == true) wrongCard else ctx.getString(wrongOr(e, R.string.w_e_pin))
                } finally {
                    busy = false
                }
            }
        })
        QuietButton(stringResource(if (byCard) R.string.w_phone_use else R.string.w_card_use), onClick = { byCard = !byCard; error = null })
        QuietButton(stringResource(R.string.w_forgot_pin), onClick = onForgot)
    }
}

/** W5: forgot PIN: OTP with purpose pin_reset, then the new PIN. */
@Composable
fun ForgotPinScreen(onBack: () -> Unit, onDone: () -> Unit, onSignedIn: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    var phone by remember { mutableStateOf("") }
    var codeSent by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val invalid = stringResource(R.string.w_phone_invalid)
    val simple = stringResource(R.string.w_pin_simple)
    var ticket by remember { mutableStateOf<String?>(null) }
    ticket?.let { t ->
        WhichWorker(t, onBack = onBack) {
            app.core.api.setPin(pin)
            if (finishLogin(app)) onSignedIn()
        }
        return
    }
    WScreen(stringResource(R.string.w_forgot_title), stringResource(R.string.w_forgot_hint), onBack = onBack, picture = support.ankita.core.R.drawable.pic_secretclear) {
        if (done) {
            Text(stringResource(R.string.w_pin_reset_done), style = MaterialTheme.typography.titleLarge)
            BigButton(stringResource(R.string.w_sign_in), onClick = onDone)
            return@WScreen
        }
        Text(stringResource(R.string.w_forgot_hint), style = MaterialTheme.typography.bodyLarge)
        InputField(phone, { phone = it.take(16); error = null }, stringResource(R.string.w_phone_label), keyboard = KeyboardType.Phone, enabled = !codeSent, complete = FormRules.isWholePhone(phone))
        if (!codeSent) {
            BigButton(stringResource(R.string.w_send_code), icon = Icons.Filled.Phone, enabled = !busy, onClick = {
                val e164 = FormRules.phoneE164(phone) ?: run { error = invalid; return@BigButton }
                busy = true
                scope.launch {
                    try {
                        app.core.api.requestOtp(e164, "pin_reset")
                        codeSent = true
                    } catch (e: Exception) {
                        error = ctx.getString(ErrorText.of(e))
                    } finally {
                        busy = false
                    }
                }
            })
        } else {
            InputField(code, { code = it.filter(Char::isDigit).take(6) }, stringResource(R.string.w_otp_label), keyboard = KeyboardType.NumberPassword, complete = code.length == 6)
            InputField(pin, { pin = it.filter(Char::isDigit).take(4) }, stringResource(R.string.w_new_pin), keyboard = KeyboardType.NumberPassword, secret = true, complete = pin.length == 4)
            BigButton(stringResource(R.string.w_save), icon = Icons.Filled.Lock, enabled = !busy && code.length == 6 && pin.length == 4, onClick = {
                if (FormRules.pin(pin) != null) {
                    error = simple
                    return@BigButton
                }
                val e164 = FormRules.phoneE164(phone) ?: return@BigButton
                busy = true
                scope.launch {
                    try {
                        app.core.api.resetPin(e164, code, pin)
                        done = true
                    } catch (e: Exception) {
                        ticket = e.choiceTicket()
                        if (ticket == null) error = ctx.getString(if ((e as? ApiException)?.code == "weak_pin") R.string.w_pin_simple else wrongOr(e, R.string.w_e_code))
                    } finally {
                        busy = false
                    }
                }
            })
            CodeAgain(FormRules.phoneE164(phone), "pin_reset", busy, { busy = it }, { error = it; code = "" })
        }
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(8.dp))
    }
}
