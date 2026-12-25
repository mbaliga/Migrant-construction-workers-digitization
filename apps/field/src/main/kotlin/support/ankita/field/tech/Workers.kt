package support.ankita.field.tech

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import support.ankita.api.http.ApiException
import support.ankita.api.model.ErasureItem
import support.ankita.api.model.FamilyYes
import support.ankita.api.model.HiddenRecord
import support.ankita.api.model.WorkerRecord
import support.ankita.api.routing.Capabilities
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
import support.ankita.field.FieldApp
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
        var changes by remember { mutableStateOf(0) }
        if (!readOnly) FindOnServer(onHidden = { changes++ })
        if (!readOnly && may(app, Capabilities.CONFIRM_ERASE)) {
            ErasureRequests(changes, onChange = { changes++ })
            HiddenRecords(changes, onChange = { changes++ })
        }
    }
}

internal fun may(app: FieldApp, capability: String) = capability in app.lastProfile?.capabilities.orEmpty()

private fun stepError(e: Exception): Int = when ((e as? ApiException)?.code) {
    "same_person" -> R.string.f_erase_same
    "already_asked" -> R.string.f_erase_twice
    "worker_hidden" -> R.string.f_hidden
    else -> ErrorText.of(e)
}

/**
 * Hiding a record is all a field tech can do alone. Deleting for good starts here too, but needs the worker's own yes and an admin's.
 * Each step is closed until it is tapped, and needs a reason.
 */
@Composable
private fun RecordSteps(id: String, onHidden: () -> Unit) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    var open by remember(id) { mutableStateOf<String?>(null) }
    var reason by remember(id) { mutableStateOf("") }
    var asked by remember(id) { mutableStateOf(false) }
    var error by remember(id) { mutableStateOf<Int?>(null) }
    var busy by remember(id) { mutableStateOf(false) }
    fun go(block: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                block()
                reason = ""
                open = null
            } catch (e: Exception) {
                error = stepError(e)
            } finally {
                busy = false
            }
        }
    }
    if (may(app, Capabilities.HIDE_WORKER)) {
        QuietButton(stringResource(R.string.f_hide), onClick = { open = if (open == "hide") null else "hide"; error = null })
        if (open == "hide") {
            Text(stringResource(R.string.f_hide_note), style = MaterialTheme.typography.bodyMedium)
            InputField(reason, { reason = it.take(200) }, stringResource(R.string.f_step_reason))
            BigButton(stringResource(R.string.f_hide), enabled = !busy && reason.trim().length >= 3, onClick = {
                go {
                    app.core.api.hideWorker(id, reason.trim())
                    app.mirror.removeLocal("worker", id)
                    onHidden()
                }
            })
        }
    }
    if (may(app, Capabilities.CONFIRM_ERASE)) {
        if (asked) Text(stringResource(R.string.f_erase_asked), style = MaterialTheme.typography.bodyLarge)
        else QuietButton(stringResource(R.string.f_erase_ask), onClick = { open = if (open == "ask") null else "ask"; error = null })
        if (open == "ask") {
            Text(stringResource(R.string.f_erase_ask_note), style = MaterialTheme.typography.bodyMedium)
            InputField(reason, { reason = it.take(200) }, stringResource(R.string.f_step_reason))
            BigButton(stringResource(R.string.f_erase_yes), enabled = !busy && reason.trim().length >= 3, onClick = { go { app.core.api.askErasure(id, reason.trim()); asked = true } })
        }
    }
    error?.let { Text("⚠ " + stringResource(it), color = MaterialTheme.colorScheme.error) }
}

/** Open requests in this area. A field tech says yes only for a worker who told them so. */
@Composable
private fun ErasureRequests(changes: Int, onChange: () -> Unit) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    val load = rememberLoad(app, changes) { app.core.api.erasures() }
    var error by remember { mutableStateOf<Pair<String, Int>?>(null) }
    val list = (load.state as? Load.Ready<List<ErasureItem>>)?.value.orEmpty()
    if (list.isEmpty()) return
    fun answer(id: String, block: suspend () -> Unit) {
        error = null
        scope.launch {
            try {
                block()
                onChange()
            } catch (e: Exception) {
                error = id to stepError(e)
            }
        }
    }
    HorizontalDivider()
    Text(stringResource(R.string.f_erase_title), style = MaterialTheme.typography.titleMedium)
    list.forEach { r ->
        Text(r.name, style = MaterialTheme.typography.titleMedium)
        r.reason?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
        val kin = r.family
        if (kin != null) {
            Text(kin.name + " · " + stringResource(RELATIONS[kin.relation] ?: R.string.f_kin_other), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(R.string.f_kin_done), style = MaterialTheme.typography.bodyLarge)
        } else {
            Text(stringResource(if (r.workerConfirmed) R.string.f_erase_worker_yes else R.string.f_erase_worker_not), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(if (r.techConfirmed) R.string.f_erase_team_yes else R.string.f_erase_check), style = MaterialTheme.typography.bodyLarge)
        }
        QuietButton(stringResource(R.string.f_erase_no), onClick = { answer(r.workerId) { app.core.api.refuseErasure(r.workerId) } })
        if (!r.techConfirmed) QuietButton(stringResource(R.string.f_erase_yes), onClick = { answer(r.workerId) { app.core.api.confirmErasure(r.workerId) } })
        error?.takeIf { it.first == r.workerId }?.let { Text("⚠ " + stringResource(it.second), color = MaterialTheme.colorScheme.error) }
        HorizontalDivider()
    }
}

private val RELATIONS = linkedMapOf(
    "spouse" to R.string.f_kin_spouse, "child" to R.string.f_kin_child, "parent" to R.string.f_kin_parent, "sibling" to R.string.f_kin_sibling, "other" to R.string.f_kin_other,
)

/**
 * Hidden records in this area. When the worker cannot answer any more, somebody of the family says yes here, in front of a field tech who has
 * looked at their papers. Two admins have to approve after that; until then the record stays hidden.
 */
@Composable
private fun HiddenRecords(changes: Int, onChange: () -> Unit) {
    val app = LocalFieldApp.current
    val load = rememberLoad(app, changes) { app.core.api.hiddenRecords() }
    val list = (load.state as? Load.Ready<List<HiddenRecord>>)?.value.orEmpty().filter { !it.asked }
    var open by remember { mutableStateOf<String?>(null) }
    if (list.isEmpty()) return
    HorizontalDivider()
    Text(stringResource(R.string.f_kin_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.f_kin_note), style = MaterialTheme.typography.bodyLarge)
    Text(stringResource(R.string.f_kin_self), style = MaterialTheme.typography.titleMedium)
    list.forEach { r ->
        HorizontalDivider()
        Text(r.name, style = MaterialTheme.typography.titleMedium)
        Text(listOfNotNull(r.district, r.reason).joinToString(" · "), style = MaterialTheme.typography.bodyLarge)
        QuietButton(stringResource(R.string.f_kin_ask), onClick = { open = if (open == r.workerId) null else r.workerId })
        if (open == r.workerId) FamilyForm(r.workerId, onDone = { open = null; onChange() })
    }
}

@Composable
private fun FamilyForm(id: String, onDone: () -> Unit) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    var cannot by remember(id) { mutableStateOf<String?>(null) }
    var name by remember(id) { mutableStateOf("") }
    var relation by remember(id) { mutableStateOf<String?>(null) }
    var proof by remember(id) { mutableStateOf(false) }
    var certificate by remember(id) { mutableStateOf(false) }
    var error by remember(id) { mutableStateOf<Int?>(null) }
    var busy by remember(id) { mutableStateOf(false) }
    Text(stringResource(R.string.f_kin_why), style = MaterialTheme.typography.titleMedium)
    Choice(cannot == "died", stringResource(R.string.f_kin_died)) { cannot = "died" }
    Choice(cannot == "cannot_reach", stringResource(R.string.f_kin_away)) { cannot = "cannot_reach" }
    InputField(name, { name = it.take(120) }, stringResource(R.string.f_kin_name))
    Text(stringResource(R.string.f_kin_relation), style = MaterialTheme.typography.titleMedium)
    RELATIONS.forEach { (code, word) -> Choice(relation == code, stringResource(word)) { relation = code } }
    Text(stringResource(R.string.f_kin_papers), style = MaterialTheme.typography.titleMedium)
    Tick(proof, stringResource(R.string.f_kin_proof)) { proof = it }
    Tick(certificate, stringResource(R.string.f_kin_certificate)) { certificate = it }
    error?.let { Text("⚠ " + stringResource(it), color = MaterialTheme.colorScheme.error) }
    BigButton(stringResource(R.string.f_kin_yes), enabled = !busy, onClick = {
        val why = cannot
        val kin = relation
        if (why == null || kin == null || name.trim().length < 2 || !proof || (why == "died" && !certificate)) {
            error = R.string.f_kin_missing
        } else {
            busy = true
            error = null
            scope.launch {
                try {
                    app.core.api.familyErasure(id, FamilyYes(why, name.trim(), kin, listOfNotNull("family_proof", "death_certificate".takeIf { certificate })))
                    onDone()
                } catch (e: Exception) {
                    error = stepError(e)
                } finally {
                    busy = false
                }
            }
        }
    })
}

@Composable
internal fun Choice(on: Boolean, text: String, onPick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = on, role = Role.RadioButton, onClick = onPick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = on, onClick = null)
        Text(text, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
internal fun Tick(on: Boolean, text: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = on, role = Role.Checkbox, onValueChange = onChange), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = on, onCheckedChange = null)
        Text(text, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * Workers from the NGO's own list are not copied to phones. The tech looks one person up by the exact card number, phone number or name, needs signal for it,
 * and the server logs the look. A worker without a phone gets a one-time code here.
 */
@Composable
private fun FindOnServer(onHidden: () -> Unit) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    var number by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<List<WorkerRecord>?>(null) }
    var hidden by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun ask(block: suspend () -> Unit) {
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
    InputField(number, { number = it.take(80); found = null }, stringResource(R.string.f_find_label))
    BigButton(stringResource(R.string.f_find), enabled = !busy && number.trim().length >= 3, onClick = {
        ask {
            val phone = FormRules.phoneE164(number)
            val typed = number.trim()
            val page = when {
                phone != null -> app.core.api.findRecords(phone = phone)
                typed.any(Char::isDigit) -> app.core.api.findRecords(registrationNo = typed)
                else -> app.core.api.findRecords(name = typed)
            }
            hidden = false
            found = page.items.map { app.core.api.workerRecord(it.workerId) }
        }
    })
    error?.let { Text("⚠ " + stringResource(it), color = MaterialTheme.colorScheme.error) }
    if (hidden) Text(stringResource(R.string.f_hidden)) else if (found?.isEmpty() == true) Text(stringResource(R.string.f_find_none))
    found.orEmpty().forEach { w ->
        Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
            Text(w.name, style = MaterialTheme.typography.titleMedium)
            Text(listOfNotNull(w.registrationNo, w.phone, w.village, w.district).joinToString(" · "), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(cardWords(w)), style = MaterialTheme.typography.bodyLarge)
        }
        if (w.pinPaused) Text(stringResource(R.string.f_pin_paused), style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(R.string.f_signin_code_note), style = MaterialTheme.typography.bodyMedium)
        SignInCodeStep(w.workerId)
        CardStep(w.workerId)
        CaseStep(w.workerId)
        RecordSteps(w.workerId, onHidden = { found = found?.filter { it.workerId != w.workerId }; hidden = true; onHidden() })
        HorizontalDivider()
    }
}

private fun cardWords(w: WorkerRecord): Int = when (w.cardStatus) {
    "approved" -> when (w.cardReceived) { "yes" -> R.string.f_card_approved_got; "no" -> R.string.f_card_approved_not_got; else -> R.string.f_card_approved }
    "filled" -> R.string.f_card_filled
    "waiting" -> R.string.f_card_waiting
    "renewal" -> R.string.f_card_renewing
    "lapsed" -> R.string.f_card_lapsed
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
        if (!readOnly) {
            HorizontalDivider()
            Text(stringResource(R.string.f_signin_code_note), style = MaterialTheme.typography.bodyMedium)
            SignInCodeStep(id)
            CardStep(id)
            CaseStep(id)
            HorizontalDivider()
            RecordSteps(id, onHidden = onBack)
        }
    }
}

private fun glyphOf(k: ChipKind): StateGlyph = when (k) {
    ChipKind.ACTIVE, ChipKind.FAMILY, ChipKind.CLAIMED -> StateGlyph.FULL
    ChipKind.CLAIM_IN_PROGRESS, ChipKind.UNLOCKS_ON -> StateGlyph.HALF
    ChipKind.RENEWAL_DUE -> StateGlyph.ALERT
    ChipKind.NOT_ELIGIBLE, ChipKind.UNKNOWN -> StateGlyph.EMPTY
}
