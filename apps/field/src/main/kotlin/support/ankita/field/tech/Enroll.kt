package support.ankita.field.tech

import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import support.ankita.api.http.OfflineException
import support.ankita.api.signing.BundleSigning
import support.ankita.api.signing.Canonical
import support.ankita.api.validation.FormRules
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.CapsuleField
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.field.R
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp
import java.time.Instant
import java.time.temporal.ChronoUnit

/** One scanned page, already hashed; the bytes stay in app storage until the upload URL arrives. */
data class ScannedPage(val id: String, val docType: String, val sha256: String, val contentType: String, val size: Long)

/**
 * Seam for the shared document scanner (edge detection, on-device OCR). Not wired yet: the skeleton types fields
 * instead and sends a fields-only bundle. See docs/TODO-PRODUCTION.md.
 */
interface DocumentCapture {
    val available: Boolean
    suspend fun scan(docType: String): ScannedPage?
}

object NoDocumentCapture : DocumentCapture {
    override val available = false
    override suspend fun scan(docType: String): ScannedPage? = null
}

/** T5 Enroll (skeleton): scan seam -> typed fields -> consent read aloud -> sign the bundle envelope and send. */
@Composable
fun EnrollScreen(onDone: () -> Unit, capture: DocumentCapture = NoDocumentCapture) {
    val app = LocalFieldApp.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var age by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sent by remember { mutableStateOf(false) }
    var queuedOffline by remember { mutableStateOf(false) }
    val bundleId = remember { app.newId() }
    val noFix = stringResource(R.string.f_location_none)

    FScreen(stringResource(R.string.f_enroll_title), onBack = onDone) {
        when (step) {
            0 -> {
                Text(stringResource(R.string.f_step_scan), style = MaterialTheme.typography.titleMedium)
                if (!capture.available) Text(stringResource(R.string.f_scan_placeholder))
                QuietButton(stringResource(R.string.f_scan_type_instead), { step = 1 })
            }
            1 -> {
                Text(stringResource(R.string.f_step_details), style = MaterialTheme.typography.titleMedium)
                val phoneError = phone.takeIf { it.isNotBlank() }?.let { FormRules.phone(it) }
                CapsuleField(name, { name = it.take(100) }, stringResource(R.string.f_full_name))
                CapsuleField(phone, { phone = it.filter(Char::isDigit).take(10) }, stringResource(R.string.f_phone), keyboard = KeyboardType.Phone,
                    error = phoneError?.let { stringResource(support.ankita.core.R.string.core_err_validation) })
                CapsuleField(age, { age = it.filter(Char::isDigit).take(2) }, stringResource(R.string.f_age), keyboard = KeyboardType.Number)
                BigButton(stringResource(R.string.f_next), { step = 2 }, enabled = name.isNotBlank() && phone.isNotBlank() && phoneError == null)
            }
            2 -> {
                Text(stringResource(R.string.f_step_consent), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.f_consent_text), style = MaterialTheme.typography.bodyLarge)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = consent, onCheckedChange = { consent = it })
                    Text(stringResource(R.string.f_consent_given))
                }
                BigButton(stringResource(R.string.f_next), { step = 3 }, enabled = consent)
            }
            else -> {
                Text(stringResource(R.string.f_step_sign), style = MaterialTheme.typography.titleMedium)
                if (sent) {
                    if (queuedOffline) StateChip(StateGlyph.HALF, stringResource(R.string.f_bundle_queued))
                    else StateChip(StateGlyph.FULL, stringResource(R.string.f_bundle_sent))
                    BigButton(stringResource(support.ankita.core.R.string.core_back), onDone)
                } else {
                    BigButton(stringResource(R.string.f_sign_and_send), icon = Icons.Filled.Lock, accent = true, enabled = !busy, onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                val fix = Locator.current(context) ?: run { error = noFix; return@launch }
                                val fields = buildList {
                                    add(field("worker.full_name", name.trim()))
                                    add(field("worker.phone", phone))
                                    if (age.isNotBlank()) add(field("worker.age_declared", age))
                                    add(field("consent.registration", "given"))
                                }
                                val envelope = JsonObject(
                                    mapOf(
                                        "id" to JsonPrimitive(bundleId),
                                        "captured_at" to JsonPrimitive(Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()),
                                        "lat" to Canonical.coordinate(fix.lat),
                                        "lng" to Canonical.coordinate(fix.lng),
                                        "gps_accuracy_m" to Canonical.metres(fix.accuracyM),
                                        "manifest" to JsonObject(
                                            mapOf(
                                                "scans" to JsonArray(emptyList()),
                                                "voice_notes" to JsonArray(emptyList()),
                                                "fields" to JsonArray(fields),
                                            ),
                                        ),
                                    ),
                                )
                                val sealed = BundleSigning.seal(app.signer, envelope)
                                try {
                                    app.core.api.createBundle(sealed.body)
                                } catch (e: OfflineException) {
                                    // no signal: the signed bundle is kept on the phone and sent by the sync agent (same id: idempotent)
                                    app.queueBundle(bundleId, sealed.body)
                                    support.ankita.core.sync.SyncWorker.kick(context)
                                    queuedOffline = true
                                }
                                sent = true
                            } catch (e: Exception) {
                                error = context.getString(ErrorText.of(e))
                            } finally {
                                busy = false
                            }
                        }
                    })
                }
            }
        }
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
    }
}

private fun field(key: String, value: String) = JsonObject(
    mapOf("field_key" to JsonPrimitive(key), "value" to JsonPrimitive(value), "source" to JsonPrimitive("typed")),
)
