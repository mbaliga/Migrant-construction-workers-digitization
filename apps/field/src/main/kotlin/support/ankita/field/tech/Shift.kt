package support.ankita.field.tech

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import support.ankita.api.http.OfflineException
import support.ankita.api.signing.ShiftEvent
import support.ankita.api.signing.ShiftEventSigning
import support.ankita.api.sync.OutItem
import support.ankita.core.sync.SyncWorker
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.field.R
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * T3/T4 check-in/out: pick the site (from the synced region feed), take one GPS fix, sign the canonical payload with the
 * biometric-bound device key, store, send. No signal: the stored body is sent byte for byte later.
 */
@Composable
fun ShiftScreen(kind: ShiftEvent.Kind, onDone: () -> Unit) {
    val app = LocalFieldApp.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sites = remember { app.mirror.rows("site").sortedBy { it.str("name") ?: it.id } }
    val open = remember { app.openShift() }
    // a shift ends where it began: the server takes no other site for the check-out
    var siteId by remember { mutableStateOf(open?.siteId?.takeIf { kind == ShiftEvent.Kind.CHECK_OUT } ?: sites.singleOrNull()?.id) }
    val fixed = kind == ShiftEvent.Kind.CHECK_OUT && open?.siteId != null
    var fix by remember { mutableStateOf<Fix?>(null) }
    var locating by remember { mutableStateOf(false) }
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
    }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var refused by remember { mutableStateOf<String?>(null) }
    var waiting by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val noFix = stringResource(R.string.f_location_none)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        granted = r[Manifest.permission.ACCESS_FINE_LOCATION] == true
    }
    LaunchedEffect(Unit) {
        if (!granted) permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
    LaunchedEffect(granted) {
        if (granted && fix == null) {
            locating = true
            fix = Locator.current(context)
            locating = false
            if (fix == null) error = noFix
        }
    }

    val title = stringResource(if (kind == ShiftEvent.Kind.CHECK_IN) R.string.f_checkin_title else R.string.f_checkout_title)
    FScreen(title, onBack = onDone) {
        Text(stringResource(R.string.f_site), style = MaterialTheme.typography.titleMedium)
        if (sites.isEmpty() && !fixed) Text(stringResource(R.string.f_no_sites))
        if (fixed) Text(sites.firstOrNull { it.id == siteId }?.str("name") ?: stringResource(R.string.f_site_same), style = MaterialTheme.typography.bodyLarge)
        else sites.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = siteId == s.id, onClick = { siteId = s.id })
                Text(s.str("name") ?: s.id)
            }
        }
        when {
            !granted -> Text(stringResource(R.string.f_location_denied), color = MaterialTheme.colorScheme.error)
            locating -> Text(stringResource(R.string.f_location_wait))
            fix != null -> {
                val f = fix!!
                StateChip(StateGlyph.FULL, stringResource(R.string.f_location, "%.0f".format(f.accuracyM)))
                if (f.mock) StateChip(StateGlyph.ALERT, stringResource(R.string.f_mock_location))
            }
        }
        if (result == null && refused == null) {
            BigButton(
                stringResource(R.string.f_sign_and_send),
                icon = Icons.Filled.Lock,
                enabled = !busy && siteId != null && fix != null && app.identity != null,
                onClick = {
                    val id = app.identity ?: return@BigButton
                    val f = fix ?: return@BigButton
                    busy = true
                    error = null
                    scope.launch {
                        val event = ShiftEvent(
                            kind = kind,
                            techId = id.techId,
                            deviceId = id.deviceId,
                            siteId = siteId!!,
                            lat = f.lat,
                            lng = f.lng,
                            accuracyM = f.accuracyM,
                            deviceTimestamp = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
                            nonce = UUID.randomUUID().toString().replace("-", ""),
                            mockLocation = f.mock,
                        )
                        try {
                            // signed first and stored, then sent: whatever happens to the connection, the event is on this phone
                            val body = ShiftEventSigning.signedBody(app.signer, event)
                            app.outbox.add(OutItem(event.nonce, kind.wire, body, event.deviceTimestamp, siteId = event.siteId))
                            try {
                                app.flushOutbox()
                            } catch (e: OfflineException) {
                                // still in the list: said below
                            }
                            val left = app.outbox.find(event.nonce)
                            if (left?.refused != null) {
                                refused = context.getString(OutWords.reason(left))
                            } else {
                                if (left != null) SyncWorker.kick(context)
                                waiting = left != null
                                result = context.getString(if (left == null) R.string.f_sent else R.string.f_saved_offline)
                            }
                        } catch (e: Exception) {
                            error = context.getString(ErrorText.of(e))
                        } finally {
                            busy = false
                        }
                    }
                },
            )
        } else {
            refused?.let { StateChip(StateGlyph.ALERT, stringResource(R.string.f_refused_now, it)) }
            result?.let { StateChip(if (waiting) StateGlyph.HALF else StateGlyph.FULL, it) }
            BigButton(stringResource(support.ankita.core.R.string.core_back), onDone)
        }
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
    }
}
