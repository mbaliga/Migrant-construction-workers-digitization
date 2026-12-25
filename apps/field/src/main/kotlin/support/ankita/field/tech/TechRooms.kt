package support.ankita.field.tech

import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch
import support.ankita.api.http.OfflineException
import support.ankita.api.model.TechSummary
import support.ankita.api.signing.ShiftEvent
import support.ankita.api.sync.OutItem
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.Dates
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.FullSheetConfirm
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.core.ui.SyncLine
import support.ankita.field.R
import support.ankita.field.auth.LANG_NAMES
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp
import support.ankita.field.ui.LocalReadOnly
import support.ankita.field.ui.Tab
import support.ankita.field.ui.TabbedRooms

/** Inner screens of the tech rooms; tabs keep their own top screen. */
sealed interface TechScreen {
    data object Tabs : TechScreen
    data class Shift(val kind: ShiftEvent.Kind) : TechScreen
    data class Worker(val id: String) : TechScreen
    /** One go at one form, whose id is [form]. [again]: a form of this tech that waits (on this phone or on the server) and is to be corrected; null for a new one. */
    data class Enroll(val form: String, val again: FormSource? = null) : TechScreen
    data object Forms : TechScreen
    data object Claims : TechScreen

    companion object {
        /** The room somebody is in survives a turned phone and a call in between; without it the next worker would find the last one's words in the boxes. */
        val Saver = androidx.compose.runtime.saveable.listSaver<TechScreen, String>(
            save = { s ->
                when (s) {
                    Tabs -> listOf("tabs")
                    Forms -> listOf("forms")
                    Claims -> listOf("claims")
                    is Shift -> listOf("shift", s.kind.name)
                    is Worker -> listOf("worker", s.id)
                    is Enroll -> when (val a = s.again) {
                        null -> listOf("enroll", s.form)
                        is FormSource.OnPhone -> listOf("enroll", s.form, "phone", a.id)
                        is FormSource.OnServer -> listOf("enroll", s.form, "server", a.id) + listOfNotNull(a.problem)
                    }
                }
            },
            restore = { l ->
                when (l[0]) {
                    "forms" -> Forms
                    "claims" -> Claims
                    "shift" -> Shift(ShiftEvent.Kind.valueOf(l[1]))
                    "worker" -> Worker(l[1])
                    "enroll" -> Enroll(l[1], when (l.getOrNull(2)) { "phone" -> FormSource.OnPhone(l[3]); "server" -> FormSource.OnServer(l[3], l.getOrNull(4)); else -> null })
                    else -> Tabs
                }
            },
        )
    }
}

@Composable
fun TechRooms(onSignedOut: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf("today") }
    val app = LocalFieldApp.current
    var screen by rememberSaveable(stateSaver = TechScreen.Saver) { mutableStateOf<TechScreen>(TechScreen.Tabs) }
    when (val s = screen) {
        is TechScreen.Shift -> ShiftScreen(s.kind, onDone = { screen = TechScreen.Tabs })
        is TechScreen.Worker -> WorkerDetailScreen(s.id, onBack = { screen = TechScreen.Tabs })
        // nothing typed or agreed to for one form is ever there for the next
        is TechScreen.Enroll -> androidx.compose.runtime.key(s.form) { EnrollScreen(s.form, onDone = { screen = if (s.again == null) TechScreen.Tabs else TechScreen.Forms }, again = s.again) }
        TechScreen.Forms -> FormsScreen(onBack = { screen = TechScreen.Tabs }, onCorrect = { screen = TechScreen.Enroll(app.newId(), it) }, onOpen = { screen = TechScreen.Worker(it) })
        TechScreen.Claims -> ClaimsScreen(onBack = { screen = TechScreen.Tabs }, onOpen = { screen = TechScreen.Worker(it) })
        TechScreen.Tabs -> TabbedRooms(
            tabs = listOf(
                Tab("today", stringResource(R.string.f_tab_today), Icons.Filled.DateRange),
                Tab("workers", stringResource(R.string.f_tab_workers), Icons.Filled.Face),
                Tab("me", stringResource(R.string.f_tab_me), Icons.Filled.AccountCircle),
            ),
            selected = tab,
            onSelect = { tab = it },
        ) { key ->
            when (key) {
                "today" -> TodayScreen(
                    onShift = { screen = TechScreen.Shift(it) },
                    onEnroll = { screen = TechScreen.Enroll(app.newId()) },
                    onForms = { screen = TechScreen.Forms },
                    onClaims = { screen = TechScreen.Claims },
                )
                "workers" -> WorkersScreen(onOpen = { screen = TechScreen.Worker(it) })
                else -> MeScreen(onSignedOut)
            }
        }
    }
}

/** T2 Today: shift state, own numbers, queue and sync. Works without signal from local state. */
@Composable
private fun TodayScreen(onShift: (ShiftEvent.Kind) -> Unit, onEnroll: () -> Unit, onForms: () -> Unit, onClaims: () -> Unit) {
    val app = LocalFieldApp.current
    val readOnly = LocalReadOnly.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var open by remember { mutableStateOf(app.openShift()) }
    var flags by remember { mutableStateOf(emptyList<String>()) }
    var summary by remember { mutableStateOf<TechSummary?>(null) }
    var offline by remember { mutableStateOf(false) }
    var queued by remember { mutableStateOf(app.unsent()) }
    var waitingForms by remember { mutableStateOf(0) }
    var toSend by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
    var claims by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
    var refused by remember { mutableStateOf(app.outbox.refused()) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }

    androidx.compose.runtime.LaunchedEffect(tick) {
        offline = false
        try {
            flags = app.refreshShift()?.integrityFlags.orEmpty()
        } catch (e: OfflineException) {
            offline = true
        } catch (e: Exception) {
            message = context.getString(ErrorText.of(e))
        }
        // Optional endpoint: absent (404) or not yet deployed -> the card says so.
        summary = runCatching { app.core.api.techSummary() }.getOrNull()
        if (!readOnly) waitingForms = runCatching { app.core.api.openBundles().items.size }.getOrDefault(0)
        if (!readOnly && may(app, support.ankita.api.routing.Capabilities.MANAGE_CLAIMS)) toSend = runCatching { app.core.api.formsToSend().let { it.items.size to it.hasMore } }.getOrNull()
        if (!readOnly && may(app, support.ankita.api.routing.Capabilities.MANAGE_CLAIMS)) claims = runCatching { app.core.api.openClaims().let { it.items.size to it.hasMore } }.getOrNull()
        open = app.openShift()
        queued = app.unsent()
        refused = app.outbox.refused()
    }

    FScreen(stringResource(R.string.f_today_title)) {
        val on = open
        if (on != null) {
            StateChip(StateGlyph.FULL, stringResource(R.string.f_shift_open, Dates.dateTime(on.since)))
            if (flags.isNotEmpty()) StateChip(StateGlyph.ALERT, stringResource(R.string.f_flags, flags.joinToString()))
        } else {
            StateChip(StateGlyph.EMPTY, stringResource(R.string.f_shift_none))
        }
        if (app.outbox.waiting().any { it.isShift }) StateChip(StateGlyph.HALF, stringResource(R.string.f_pending_event))
        if (!readOnly) {
            if (on == null) {
                BigButton(stringResource(R.string.f_check_in), { onShift(ShiftEvent.Kind.CHECK_IN) }, icon = Icons.Filled.LocationOn)
            } else {
                BigButton(stringResource(R.string.f_check_out), { onShift(ShiftEvent.Kind.CHECK_OUT) }, icon = Icons.Filled.LocationOn)
            }
            // enrolling does not wait for a work site: the server takes a form without a shift
            BigButton(stringResource(R.string.f_enroll), onEnroll, icon = Icons.Filled.Add)
            if (waitingForms + app.outbox.all().count { it.kind == OutItem.FORM } > 0) {
                QuietButton(stringResource(R.string.f_forms_waiting, waitingForms + app.outbox.all().count { it.kind == OutItem.FORM }), onForms)
            }
            toSend?.takeIf { it.first > 0 }?.let { (n, more) -> QuietButton(stringResource(R.string.f_to_send_count, "$n" + if (more) "+" else ""), onForms) }
            // what workers asked for on their own phones is work for somebody: here is where it is seen
            claims?.takeIf { it.first > 0 }?.let { (n, more) -> QuietButton(stringResource(R.string.f_claims_waiting, "$n" + if (more) "+" else ""), onClaims) }
            Refused(refused.filter { it.kind != OutItem.FORM }, onSeen = { app.outbox.remove(it); refused = app.outbox.refused() })
        } else {
            Text(stringResource(R.string.f_read_only), style = MaterialTheme.typography.bodyMedium)
        }
        HorizontalDivider()
        val s = summary
        if (s != null) {
            Text(
                stringResource(R.string.f_summary, s.enrollmentsThisWeek.toString(), "%.1f".format(s.hoursOnSiteThisWeek)),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                stringResource(R.string.f_summary_more, s.shiftsThisWeek, s.workersRegisteredThisWeek, s.enrollmentsTotal),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                stringResource(R.string.f_summary_quality, s.correctionRatePct?.let { "%.0f%%".format(it) } ?: "–", s.flaggedCheckIns, s.renewalsDue30d, s.openConflicts),
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            Text(stringResource(R.string.f_summary_missing), style = MaterialTheme.typography.bodyMedium)
        }
        HorizontalDivider()
        SyncLine(stale = offline, queued = queued)
        Text(app.lastSyncAt?.let { stringResource(R.string.f_last_sync, Dates.dateTime(it)) } ?: stringResource(R.string.f_never_synced))
        // above the button: under it, on a full page, the answer would be out of sight
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (!readOnly) {
            QuietButton(stringResource(R.string.f_sync_now), icon = Icons.Filled.Refresh, enabled = !busy, onClick = {
                busy = true
                message = null
                scope.launch {
                    try {
                        val r = app.syncNow()
                        message = context.getString(
                            R.string.f_sync_result,
                            r.push.applied.size, r.push.conflicts.size, r.push.rejected.size, r.changesPulled,
                        )
                    } catch (e: Exception) {
                        message = context.getString(ErrorText.of(e))
                    } finally {
                        busy = false
                        tick++
                    }
                }
            })
        }
    }
}

/** T12 Me: device, language, data saver, sign out, remove key. */
@Composable
private fun MeScreen(onSignedOut: () -> Unit) {
    val app = LocalFieldApp.current
    val readOnly = LocalReadOnly.current
    val scope = rememberCoroutineScope()
    var dataSaver by remember { mutableStateOf(app.core.settings.dataSaver) }
    var leaving by remember { mutableStateOf<Boolean?>(null) }   // true: also remove the key
    var unsent by remember { mutableStateOf(app.unsent()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    fun leave(forget: Boolean) {
        busy = true
        scope.launch {
            runCatching { app.core.api.logout() }
            app.signOutLocal(forgetDevice = forget)
            onSignedOut()
        }
    }
    val forget = leaving
    if (forget != null && unsent > 0) {
        // unsent work first: send it, or leave it here knowingly. Nothing on this page deletes it
        FScreen(stringResource(if (forget) R.string.f_forget_device else R.string.f_sign_out), onBack = { leaving = null; error = null }) {
            Text(stringResource(R.string.f_unsent, unsent), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(if (forget) R.string.f_unsent_forget else R.string.f_unsent_keep), style = MaterialTheme.typography.bodyLarge)
            error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
            BigButton(stringResource(R.string.f_unsent_send), enabled = !busy, icon = Icons.Filled.Refresh, onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        app.syncNow()
                    } catch (e: Exception) {
                        error = context.getString(ErrorText.of(e))
                    }
                    unsent = app.unsent()
                    busy = false
                    if (unsent == 0 && !forget) leave(false)
                }
            })
            QuietButton(stringResource(if (forget) R.string.f_unsent_forget_go else R.string.f_unsent_go), enabled = !busy, onClick = { leave(forget) })
        }
        return
    }
    if (forget == true) {
        FullSheetConfirm(message = stringResource(R.string.f_forget_confirm), confirm = stringResource(R.string.f_forget_device), onConfirm = { leave(true) }, onBack = { leaving = null })
        return
    }
    FScreen(stringResource(R.string.f_me_title)) {
        app.identity?.let { Text(stringResource(R.string.f_device, it.employeeCode), style = MaterialTheme.typography.titleMedium) }
        Text(stringResource(R.string.f_language), style = MaterialTheme.typography.titleMedium)
        Text(LANG_NAMES[app.core.settings.language ?: "en"] ?: "English")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.f_data_saver), Modifier.weight(1f))
            Switch(checked = dataSaver, onCheckedChange = { dataSaver = it; app.core.settings.dataSaver = it })
        }
        Text(stringResource(R.string.f_mode_note), style = MaterialTheme.typography.bodyMedium)
        HorizontalDivider()
        if (!readOnly) {
            val lost = remember { app.core.files.unreadable() }
            if (lost > 0) StateChip(StateGlyph.ALERT, stringResource(R.string.f_unreadable, lost))
            QuietButton(stringResource(R.string.f_sign_out), icon = Icons.AutoMirrored.Filled.ExitToApp, enabled = !busy, onClick = {
                unsent = app.unsent()
                if (unsent == 0) leave(false) else leaving = false
            })
            TextButton(onClick = { unsent = app.unsent(); leaving = true }) { Text(stringResource(R.string.f_forget_device)) }
        }
    }
}
