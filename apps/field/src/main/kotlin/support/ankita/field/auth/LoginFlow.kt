package support.ankita.field.auth

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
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
import support.ankita.core.Settings
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
import support.ankita.core.ui.QuietButton
import support.ankita.field.BuildConfig
import support.ankita.field.FieldApp
import support.ankita.field.R
import support.ankita.field.TechIdentity
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp

private enum class Step { WELCOME, JOIN, STAFF }

/** T0/T1/A0: join with an invite, tech fingerprint sign-in, or office staff sign-in. */
@Composable
fun LoginFlow(invite: MutableState<String?>, onSignedIn: () -> Unit, onLanguageChanged: () -> Unit) {
    val app = LocalFieldApp.current
    var step by remember { mutableStateOf(if (invite.value != null) Step.JOIN else Step.WELCOME) }
    if (invite.value != null && step != Step.JOIN) step = Step.JOIN
    when (step) {
        Step.WELCOME -> Welcome(
            app = app,
            onJoin = { step = Step.JOIN },
            onStaff = { step = Step.STAFF },
            onSignedIn = onSignedIn,
            onLanguageChanged = onLanguageChanged,
        )
        Step.JOIN -> JoinScreen(prefill = invite.value, onBack = { invite.value = null; step = Step.WELCOME }, onJoined = {
            invite.value = null
            onSignedIn()
        })
        Step.STAFF -> StaffSignIn(onBack = { step = Step.WELCOME }, onSignedIn = onSignedIn)
    }
}

@Composable
private fun Welcome(app: FieldApp, onJoin: () -> Unit, onStaff: () -> Unit, onSignedIn: () -> Unit, onLanguageChanged: () -> Unit) {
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
        QuietButton(stringResource(R.string.f_join), onJoin, icon = Icons.Filled.Add)
        QuietButton(stringResource(R.string.f_staff_sign_in), onStaff, icon = Icons.Filled.AccountCircle)
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
        HorizontalDivider()
        Text(stringResource(R.string.f_language), style = MaterialTheme.typography.titleMedium)
        Settings.LANGUAGES.forEach { lang ->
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
                    // A fresh key per enrolment: an old key (other tech, revoked phone) is never reused.
                    app.signer.delete()
                    if (app.signer.ensureKey(app)) note = strongBoxNote
                    val r = app.core.api.enrollDevice(employee, code, app.signer, Build.MODEL, Build.VERSION.RELEASE)
                    app.identity = TechIdentity(employee, r.deviceId, r.techId)
                    app.core.api.techLogin(employee, r.deviceId, app.signer)
                    onJoined()
                } catch (e: Exception) {
                    error = context.getString(ErrorText.of(e))
                } finally {
                    busy = false
                }
            }
        })
        note?.let { Text("● $it", style = MaterialTheme.typography.bodyMedium) }
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
    }
}

/** A0: OIDC (Authorization Code + PKCE) for admins; username/password only in debug and beta builds (the server allows it under its dev and beta profiles only). */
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
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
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
        } else if (!BuildConfig.BETA) {
            Text(stringResource(R.string.f_oidc_missing), style = MaterialTheme.typography.bodyLarge)
        }
        if (BuildConfig.DEBUG || BuildConfig.BETA) {
            HorizontalDivider()
            Text(stringResource(if (BuildConfig.BETA) R.string.f_beta_title else R.string.f_dev_title), style = MaterialTheme.typography.titleMedium)
            InputField(user, { user = it }, stringResource(R.string.f_username))
            InputField(password, { password = it }, stringResource(R.string.f_password), secret = true)
            QuietButton(stringResource(R.string.f_staff_sign_in), icon = Icons.Filled.Settings, enabled = !busy && user.isNotBlank(), onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        app.core.api.adminDevLogin(user, password)
                        onSignedIn()
                    } catch (e: Exception) {
                        error = context.getString(ErrorText.of(e))
                    } finally {
                        busy = false
                    }
                }
            })
        }
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
    }
}
