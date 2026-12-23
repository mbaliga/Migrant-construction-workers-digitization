package support.ankita.field.tech

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import support.ankita.api.model.WorkerRecord
import support.ankita.api.schemes.ChipKind
import support.ankita.api.schemes.SchemeChips
import support.ankita.api.validation.FormRules
import support.ankita.core.sync.SyncWorker
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
import support.ankita.core.ui.Load
import support.ankita.core.ui.ProvenanceTag
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.core.ui.rememberLoad
import support.ankita.field.R
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp
import support.ankita.field.ui.LocalReadOnly

private data class WorkerLine(val id: String, val name: String, val detail: String, val onPhone: Boolean)

/**
 * T6 Workers: search the region copy on the phone (works without signal). In view-as-tech the phone has no copy of
 * that tech's region, so the search goes to the server (read-only token, audited).
 */
@Composable
fun WorkersScreen(onOpen: (String) -> Unit) {
    val app = LocalFieldApp.current
    val readOnly = LocalReadOnly.current
    var query by remember { mutableStateOf("") }
    val remote = rememberLoad(readOnly, query) {
        if (!readOnly) emptyList()
        else app.core.api.findWorkers(name = query.takeIf { it.length >= 2 }).items.map {
            WorkerLine(it.id, it.displayName, listOfNotNull(it.trade, it.presentDistrict).joinToString(" · "), false)
        }
    }
    val lines: List<WorkerLine> = if (!readOnly) {
        app.mirror.searchWorkers(query).map {
            WorkerLine(it.id, it.str("full_name") ?: "—", listOfNotNull(it.str("trade"), it.str("present_district")).joinToString(" · "), true)
        }
    } else {
        (remote.state as? Load.Ready)?.value ?: emptyList()
    }
    FScreen(stringResource(R.string.f_workers_title)) {
        InputField(query, { query = it.take(60) }, stringResource(R.string.f_search))
        if (lines.isEmpty()) Text(stringResource(R.string.f_workers_none))
        (remote.state as? Load.Failed)?.let { Text("⚠ " + stringResource(ErrorText.of(it.error)), color = MaterialTheme.colorScheme.error) }
        lines.forEach { w ->
            Column(Modifier.fillMaxWidth().clickable { onOpen(w.id) }.padding(vertical = 10.dp)) {
                Text(w.name, style = MaterialTheme.typography.titleMedium)
                if (w.detail.isNotBlank()) Text(w.detail, style = MaterialTheme.typography.bodyMedium)
                ProvenanceTag(onPhone = w.onPhone)
            }
            HorizontalDivider()
        }
        if (!readOnly) FindOnServer()
    }
}

/**
 * Workers from the NGO's own list are not copied to phones. The tech looks one person up by the exact card or phone number, needs signal for it,
 * and the server logs the look. A worker without a phone gets a one-time code here.
 */
@Composable
private fun FindOnServer() {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    var number by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<List<WorkerRecord>?>(null) }
    var codes by remember { mutableStateOf(mapOf<String, String>()) }
    var error by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun run(block: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                error = ErrorText.of(e)
            } finally {
                busy = false
            }
        }
    }
    Text(stringResource(R.string.f_find_title), style = MaterialTheme.typography.titleMedium)
    InputField(number, { number = it.uppercase().take(40); found = null }, stringResource(R.string.f_find_label))
    BigButton(stringResource(R.string.f_find), enabled = !busy && number.length >= 4, onClick = {
        run {
            val phone = FormRules.phoneE164(number)
            val page = if (phone != null) app.core.api.findRecords(phone = phone) else app.core.api.findRecords(registrationNo = number.trim())
            found = page.items.map { app.core.api.workerRecord(it.workerId) }
        }
    })
    error?.let { Text("⚠ " + stringResource(it), color = MaterialTheme.colorScheme.error) }
    if (found?.isEmpty() == true) Text(stringResource(R.string.f_find_none))
    found.orEmpty().forEach { w ->
        Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
            Text(w.name, style = MaterialTheme.typography.titleMedium)
            Text(listOfNotNull(w.registrationNo, w.phone, w.village, w.district).joinToString(" · "), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(cardWords(w)), style = MaterialTheme.typography.bodyLarge)
        }
        val code = codes[w.workerId]
        if (code == null) {
            Text(stringResource(R.string.f_signin_code_note), style = MaterialTheme.typography.bodyMedium)
            QuietButton(stringResource(R.string.f_signin_code), onClick = { run { codes = codes + (w.workerId to app.core.api.signInCode(w.workerId).code) } })
        } else {
            Text(code, style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.f_signin_code_shown), style = MaterialTheme.typography.bodyMedium)
        }
        HorizontalDivider()
    }
}

private fun cardWords(w: WorkerRecord): Int = when (w.cardStatus) {
    "approved" -> when (w.cardReceived) { "yes" -> R.string.f_card_approved_got; "no" -> R.string.f_card_approved_not_got; else -> R.string.f_card_approved }
    "waiting" -> R.string.f_card_waiting
    "renewal" -> R.string.f_card_renewing
    "not_approved", "rejected" -> R.string.f_card_refused
    else -> R.string.f_card_none
}

/** T7 Worker: details from the phone copy, small corrections queued offline, schemes when there is signal. */
@Composable
fun WorkerDetailScreen(id: String, onBack: () -> Unit) {
    val app = LocalFieldApp.current
    val readOnly = LocalReadOnly.current
    val context = LocalContext.current
    val row = remember(id) { app.mirror.get("worker", id) }
    var trade by remember { mutableStateOf(row?.str("trade").orEmpty()) }
    var district by remember { mutableStateOf(row?.str("present_district").orEmpty()) }
    var saved by remember { mutableStateOf(false) }
    val remoteName = rememberLoad(id, row == null) { if (row == null) app.core.api.worker(id).value.fullName else null }
    val schemes = rememberLoad(id) { app.core.api.workerSchemes(id) }
    FScreen(stringResource(R.string.f_worker_title), onBack = onBack) {
        val name = row?.str("full_name") ?: (remoteName.state as? Load.Ready)?.value ?: "—"
        Text(name, style = MaterialTheme.typography.headlineSmall)
        ProvenanceTag(onPhone = row != null)
        if (row != null && !readOnly) {
            InputField(trade, { trade = it.take(60); saved = false }, stringResource(R.string.f_trade))
            InputField(district, { district = it.take(60); saved = false }, stringResource(R.string.f_district))
            if (saved) {
                StateChip(StateGlyph.HALF, stringResource(R.string.f_queued))
            } else {
                BigButton(stringResource(R.string.f_save_offline), icon = Icons.Filled.Check, onClick = {
                    val patch = buildMap {
                        if (trade != row.str("trade").orEmpty()) put("trade", JsonPrimitive(trade.trim()))
                        if (district != row.str("present_district").orEmpty()) put("present_district", JsonPrimitive(district.trim()))
                    }
                    if (patch.isNotEmpty()) {
                        val p = JsonObject(patch)
                        app.queue.enqueue("worker", id, row.version ?: 0, p)
                        app.mirror.patchLocal("worker", id, p)
                        SyncWorker.kick(context)
                    }
                    saved = true
                })
            }
        } else if (row != null) {
            Text(listOfNotNull(row.str("trade"), row.str("present_district")).joinToString(" · "))
        }
        if (readOnly) Text(stringResource(R.string.f_read_only), style = MaterialTheme.typography.bodyMedium)
        HorizontalDivider()
        Text(stringResource(R.string.f_worker_schemes), style = MaterialTheme.typography.titleMedium)
        when (val s = schemes.state) {
            Load.Loading -> Text("…")
            is Load.Failed -> Text("⚠ " + stringResource(ErrorText.of(s.error)))
            is Load.Ready -> s.value.forEach { chip ->
                StateChip(glyphOf(SchemeChips.kindOf(chip)), chip.name + " — " + chip.reason)
            }
        }
    }
}

private fun glyphOf(k: ChipKind): StateGlyph = when (k) {
    ChipKind.ACTIVE, ChipKind.CLAIMED -> StateGlyph.FULL
    ChipKind.CLAIM_IN_PROGRESS, ChipKind.UNLOCKS_ON -> StateGlyph.HALF
    ChipKind.RENEWAL_DUE -> StateGlyph.ALERT
    ChipKind.NOT_ELIGIBLE, ChipKind.UNKNOWN -> StateGlyph.EMPTY
}
