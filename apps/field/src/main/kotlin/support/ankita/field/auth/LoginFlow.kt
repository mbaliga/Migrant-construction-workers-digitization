package support.ankita.field.auth

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.launch
import support.ankita.api.http.ApiException
import support.ankita.api.http.subjectOf
import support.ankita.api.model.StaffTicket
import support.ankita.api.validation.FormRules
import support.ankita.core.security.BiometricUnavailableException
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
import support.ankita.core.ui.QuietButton
import support.ankita.field.BuildConfig
import support.ankita.field.FieldApp
import support.ankita.field.R
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp

private enum class Step { WELCOME, PHONE, JOIN, STAFF }

/**
 * T0/T1/A0: everybody signs in with their mobile number, a code and a PIN; a field tech's phone then remembers them by its own key and the
 * fingerprint. Joining with an invite code stays for a tech whose number is not on the list. What opens is what an admin has granted.
 */
@Composable
fun LoginFlow(invite: MutableState<String?>, onSignedIn: () -> Unit, onLanguageChanged: () -> Unit) {
    val app = LocalFieldApp.current
    var step by remember { mutableStateOf(if (invite.value != null) Step.JOIN else Step.WELCOME) }
    if (invite.value != null && step != Step.JOIN) step = Step.JOIN
    when (step) {
        Step.WELCOME -> Welcome(
            app = app,
            onPhone = { step = Step.PHONE },
            onJoin = { step = Step.JOIN },
            onStaff = { step = Step.STAFF },
            onSignedIn = onSignedIn,
            onLanguageChanged = onLanguageChanged,
        )
        Step.PHONE -> PhoneSignIn(onBack = { step = Step.WELCOME }, onSignedIn = onSignedIn)
        Step.JOIN -> JoinScreen(prefill = invite.value, onBack = { invite.value = null; step = Step.WELCOME }, onJoined = {
            invite.value = null
            onSignedIn()
        })
        Step.STAFF -> StaffSignIn(onBack = { step = Step.WELCOME }, onSignedIn = onSignedIn)
    }
}

@Composable
private fun Welcome(app: FieldApp, onPhone: () -> Unit, onJoin: () -> Unit, onStaff: () -> Unit, onSignedIn: () -> Unit, onLanguageChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val identity = remember { app.identity?.takeIf { app.signer.exists() } }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    FScreen(stringResource(R.string.f_welcome), picture = support.ankita.core.R.drawable.pic_fieldclear) {
        Text(stringResource(R.string.f_welcome_sub), style = MaterialTheme.typography.bodyLarge)
        if (identity != null) {
            Text(stringResource(R.string.f_signed_in_as, identity.employeeCode), style = MaterialTheme.typography.titleMedium)
            BigButton(stringResource(R.string.f_tech_sign_in), icon = Icons.Filled.Lock, enabled = !busy, onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        app.core.api.techLogin(identity.employeeCode, identity.deviceId, app.signer)
                        onSignedIn()
                    } catch (e: Exception) {
                        error = context.getString(ErrorText.of(e))
                    } finally {
                        busy = false
                    }
                }
            })
        }
        if (identity == null) BigButton(stringResource(R.string.f_phone_go), onPhone, icon = Icons.Filled.Phone)
        else QuietButton(stringResource(R.string.f_phone_go), onPhone, icon = Icons.Filled.Phone)
        QuietButton(stringResource(R.string.f_join), onJoin, icon = Icons.Filled.Add)
        if (BuildConfig.OIDC_ISSUER.isNotBlank()) QuietButton(stringResource(R.string.f_staff_sign_in), onStaff, icon = Icons.Filled.AccountCircle)
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
        HorizontalDivider()
        Text(stringResource(R.string.f_language), style = MaterialTheme.typography.titleMedium)
        LANG_NAMES.keys.forEach { lang ->
            TextButton(onClick = {
                app.core.settings.language = lang
                onLanguageChanged()
            }) { Text(LANG_NAMES.getValue(lang)) }
        }
    }
}

val LANG_NAMES = mapOf("en" to "English", "te" to "తెలుగు", "hi" to "हिंदी")

/** T0: create the device key (StrongBox when present, biometric-bound) and enrol it with the invite code. */
@Composable
private fun JoinScreen(prefill: String?, onBack: () -> Unit, onJoined: () -> Unit) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var employee by remember { mutableStateOf(prefill.orEmpty()) }
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val strongBoxNote = stringResource(R.string.f_join_strongbox)
    FScreen(stringResource(R.string.f_join_title), onBack = onBack, picture = support.ankita.core.R.drawable.pic_codeclear) {
        Text(stringResource(R.string.f_join_hint), style = MaterialTheme.typography.bodyLarge)
        InputField(employee, { employee = it.trim().take(32) }, stringResource(R.string.f_employee_code))
        InputField(code, { code = it.trim().take(32) }, stringResource(R.string.f_invite_code), keyboard = KeyboardType.Ascii)
        BigButton(stringResource(R.string.f_join_go), icon = Icons.Filled.Lock, enabled = !busy && employee.isNotBlank() && code.isNotBlank(), onClick = {
            busy = true
            error = null
            scope.launch {
                try {
                    // A fresh key per enrolment: an old key (other tech, revoked phone) is never reused. A wrong code leaves the old one as it was.
                    val (fresh, strongBox) = app.freshSigner()
                    if (strongBox) note = strongBoxNote
                    val r = app.core.api.enrollDevice(employee, code, fresh, Build.MODEL, Build.VERSION.RELEASE)
                    app.belongsTo(fresh, employee, r.deviceId, r.techId)
                    app.core.api.techLogin(employee, r.deviceId, fresh)
                    onJoined()
                } catch (e: Exception) {
                    error = context.getString(noLock(e) ?: if ((e as? ApiException)?.code == "invalid_enrollment_code") R.string.f_join_wrong else ErrorText.of(e))
                } finally {
                    busy = false
                }
            }
        })
        note?.let { Text("● $it", style = MaterialTheme.typography.bodyMedium) }
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
    }
}

/** The number, the code that was sent to it, then the PIN: made at the first sign-in, asked for after that. */
@Composable
private fun PhoneSignIn(onBack: () -> Unit, onSignedIn: () -> Unit) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var number by remember { mutableStateOf("") }
    var sentTo by remember { mutableStateOf<String?>(null) }
    var code by remember { mutableStateOf("") }
    var ticket by remember { mutableStateOf<StaffTicket?>(null) }
    var pin by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val badNumber = stringResource(R.string.f_phone_bad)
    val pinsDiffer = stringResource(R.string.f_pin_differ)
    fun go(block: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                error = context.getString(signInError(e))
            } finally {
                busy = false
            }
        }
    }
    val phone = sentTo
    val t = ticket
    when {
        phone == null -> FScreen(stringResource(R.string.f_phone_go), onBack = onBack, picture = support.ankita.core.R.drawable.pic_smsclear) {
            Text(stringResource(R.string.f_phone_hint), style = MaterialTheme.typography.bodyLarge)
            InputField(number, { number = it.take(16) }, stringResource(R.string.f_phone_label), keyboard = KeyboardType.Phone, complete = FormRules.isWholePhone(number))
            BigButton(stringResource(R.string.f_code_send), icon = Icons.Filled.Phone, enabled = !busy && number.isNotBlank(), onClick = {
                val e164 = FormRules.phoneE164(number)
                if (e164 == null) error = badNumber else go { app.core.api.requestOtp(e164); sentTo = e164 }
            })
            error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
        }
        t == null -> FScreen(stringResource(R.string.f_code_title), onBack = { sentTo = null; code = ""; error = null }, picture = support.ankita.core.R.drawable.pic_codeclear) {
            Text(stringResource(if (BuildConfig.BETA || BuildConfig.DEBUG) R.string.f_code_beta else R.string.f_code_hint), style = MaterialTheme.typography.bodyLarge)
            InputField(code, { code = it.filter(Char::isDigit).take(6) }, stringResource(R.string.f_code_label), keyboard = KeyboardType.NumberPassword, complete = code.length == 6)
            BigButton(stringResource(R.string.f_continue), icon = Icons.Filled.Check, enabled = !busy && code.length == 6, onClick = { go { ticket = app.core.api.staffVerify(phone, code) } })
            QuietButton(stringResource(R.string.f_code_again), enabled = !busy, onClick = { go { app.core.api.requestOtp(phone); code = "" } })
            error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
        }
        else -> {
            val makes = t.pin == "create"
            FScreen(stringResource(if (makes) R.string.f_pin_make else R.string.f_pin_title), onBack = { ticket = null; sentTo = null; code = ""; pin = ""; again = ""; error = null }, picture = support.ankita.core.R.drawable.pic_secretclear) {
                Text(stringResource(if (makes) R.string.f_pin_make_hint else R.string.f_pin_hint), style = MaterialTheme.typography.bodyLarge)
                InputField(pin, { pin = it.filter(Char::isDigit).take(6) }, stringResource(if (makes) R.string.f_pin_new else R.string.f_pin_label), keyboard = KeyboardType.NumberPassword, secret = true, complete = pin.length == 6)
                if (makes) InputField(again, { again = it.filter(Char::isDigit).take(6) }, stringResource(R.string.f_pin_again), keyboard = KeyboardType.NumberPassword, secret = true, complete = again.length == 6)
                BigButton(stringResource(R.string.f_pin_go), icon = Icons.Filled.Lock, enabled = !busy && pin.length == 6 && (!makes || again.length == 6), onClick = {
                    if (makes && pin != again) error = pinsDiffer
                    else go {
                        // a fresh key for this person: a key of somebody who used the phone before is never taken over, and a wrong PIN takes nothing away
                        val fresh = if (t.needsKey) app.freshSigner().first else null
                        val s = app.core.api.staffLogin(t, pin, fresh, Build.MODEL, Build.VERSION.RELEASE)
                        val device = s.deviceId
                        val employee = s.employeeCode
                        val tech = subjectOf(s.accessToken)
                        if (fresh != null && device != null && employee != null && tech != null) app.belongsTo(fresh, employee, device, tech)
                        onSignedIn()
                    }
                })
                error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

/** The key that signs forms needs the phone's own lock: what to do, in words that fit this phone. */
private fun noLock(e: Exception): Int? = (e as? BiometricUnavailableException)?.let { if (it.needsFingerprint) R.string.f_no_finger else R.string.f_no_lock }

private fun signInError(e: Exception): Int = noLock(e) ?: when ((e as? ApiException)?.code) {
    "invalid_otp" -> R.string.f_code_wrong
    "no_access" -> R.string.f_no_access
    "setup_closed" -> R.string.f_pin_closed
    "wrong_pin" -> R.string.f_pin_wrong
    "pin_locked" -> R.string.f_pin_locked
    "weak_pin", "invalid_pin" -> R.string.f_pin_weak
    "invalid_ticket" -> R.string.f_ticket_old
    else -> ErrorText.of(e)
}

/** A0: OIDC (Authorization Code + PKCE) for office staff of an NGO with its own identity provider; shown only when one is set up. */
@Composable
private fun StaffSignIn(onBack: () -> Unit, onSignedIn: () -> Unit) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val oidc = remember { Oidc(context, BuildConfig.OIDC_ISSUER, BuildConfig.OIDC_CLIENT_ID, BuildConfig.OIDC_REDIRECT_URI) }
    DisposableEffect(oidc) { onDispose { oidc.dispose() } }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    // the server-issued nonce + binding of the sign-in in progress (single use); saveable: the activity may be recreated behind the browser
    var pendingNonce by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var pendingBinding by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val generic = stringResource(support.ankita.core.R.string.core_err_generic)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        scope.launch {
            try {
                val idToken = oidc.idTokenFrom(result.data)
                val start = support.ankita.api.model.OidcStartResponse(
                    pendingNonce ?: throw OidcException("no sign-in in progress"), pendingBinding ?: throw OidcException("no sign-in in progress"),
                )
                pendingNonce = null
                pendingBinding = null
                app.core.api.adminOidcLogin(idToken, start)
                onSignedIn()
            } catch (e: OidcException) {
                error = generic
            } catch (e: Exception) {
                error = context.getString(ErrorText.of(e))
            } finally {
                busy = false
            }
        }
    }
    FScreen(stringResource(R.string.f_staff_title), onBack = onBack, picture = support.ankita.core.R.drawable.pic_deskclear) {
        if (oidc.configured) {
            BigButton(stringResource(R.string.f_oidc_go), icon = Icons.Filled.AccountCircle, enabled = !busy, onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        val start = app.core.api.adminOidcStart()
                        pendingNonce = start.nonce
                        pendingBinding = start.loginBinding
                        launcher.launch(oidc.authorizationIntent(start.nonce))
                    } catch (e: Exception) {
                        error = generic
                        busy = false
                    }
                }
            })
        }
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
    }
}
