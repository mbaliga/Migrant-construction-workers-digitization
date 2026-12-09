package support.ankita.field.tech

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Row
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
import support.ankita.api.model.ShiftDto
import support.ankita.api.model.TechSummary
import support.ankita.api.signing.ShiftEvent
import support.ankita.api.sync.SyncRunner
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
import java.time.Instant

/** Inner screens of the tech rooms; tabs keep their own top screen. */
sealed interface TechScreen {
    data object Tabs : TechScreen
    data class Shift(val kind: ShiftEvent.Kind) : TechScreen
    data class Worker(val id: String) : TechScreen
    data object Enroll : TechScreen
}

@Composable
fun TechRooms(onSignedOut: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf("today") }
    var screen by remember { mutableStateOf<TechScreen>(TechScreen.Tabs) }
    when (val s = screen) {
        is TechScreen.Shift -> ShiftScreen(s.kind, onDone = { screen = TechScreen.Tabs })
        is TechScreen.Worker -> WorkerDetailScreen(s.id, onBack = { screen = TechScreen.Tabs })
        TechScreen.Enroll -> EnrollScreen(onDone = { screen = TechScreen.Tabs })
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
                    onEnroll = { screen = TechScreen.Enroll },
                )
                "workers" -> WorkersScreen(onOpen = { screen = TechScreen.Worker(it) })
                else -> MeScreen(onSignedOut)
            }
        }
    }
}

/** T2 Today: shift state, own numbers, queue and sync. Works without signal from local state. */
@Composable
private fun TodayScreen(onShift: (ShiftEvent.Kind) -> Unit, onEnroll: () -> Unit) {
    val app = LocalFieldApp.current
    val readOnly = LocalReadOnly.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var shift by remember { mutableStateOf<ShiftDto?>(null) }
    var summary by remember { mutableStateOf<TechSummary?>(null) }
    var offline by remember { mutableStateOf(false) }
    var queued by remember { mutableStateOf(app.queue.size() + app.pendingBundles.size) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }

    androidx.compose.runtime.LaunchedEffect(tick) {
        offline = false
        try {
            shift = app.core.api.currentShift()
        } catch (e: OfflineException) {
            offline = true
        } catch (e: Exception) {
            message = context.getString(ErrorText.of(e))
        }
        // Optional endpoint: absent (404) or not yet deployed -> the card says so.
        summary = runCatching { app.core.api.techSummary() }.getOrNull()
        queued = app.queue.size() + app.pendingBundles.size
    }

    FScreen(stringResource(R.string.f_today_title)) {
        val open = shift?.takeIf { it.checkOutAt == null }
        if (open != null) {
            StateChip(StateGlyph.FULL, stringResource(R.string.f_shift_open, Dates.dateTime(open.checkInAt)))
            if (open.integrityFlags.isNotEmpty()) {
                StateChip(StateGlyph.ALERT, stringResource(R.string.f_flags, open.integrityFlags.joinToString()))
            }
        } else {
            StateChip(StateGlyph.EMPTY, stringResource(R.string.f_shift_none))
        }
        if (app.pendingShiftEvent != null) StateChip(StateGlyph.HALF, stringResource(R.string.f_pending_event))
        if (!readOnly) {
            if (open == null) {
                BigButton(stringResource(R.string.f_check_in), { onShift(ShiftEvent.Kind.CHECK_IN) }, icon = Icons.Filled.LocationOn, accent = true)
            } else {
                BigButton(stringResource(R.string.f_check_out), { onShift(ShiftEvent.Kind.CHECK_OUT) }, icon = Icons.Filled.LocationOn)
                BigButton(stringResource(R.string.f_enroll), onEnroll, icon = Icons.Filled.Add, accent = true)
            }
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
        if (!readOnly) {
            QuietButton(stringResource(R.string.f_sync_now), icon = Icons.Filled.Refresh, enabled = !busy, onClick = {
                busy = true
                message = null
                scope.launch {
                    try {
                        app.flushPendingShiftEvent()
                        val r = SyncRunner(app.core.api, app.queue, app.mirror).runOnce()
                        app.lastSyncAt = Instant.now().toString()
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
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}

/** T12 Me: device, language, data saver, sign out, remove key. */
@Composable
private fun MeScreen(onSignedOut: () -> Unit) {
    val app = LocalFieldApp.current
    val readOnly = LocalReadOnly.current
    val scope = rememberCoroutineScope()
    var confirmForget by remember { mutableStateOf(false) }
    var dataSaver by remember { mutableStateOf(app.core.settings.dataSaver) }
    if (confirmForget) {
        FullSheetConfirm(
            message = stringResource(R.string.f_forget_confirm),
            confirm = stringResource(R.string.f_forget_device),
            onConfirm = {
                scope.launch {
                    runCatching { app.core.api.logout() }
                    app.signOutLocal(forgetDevice = true)
                    onSignedOut()
                }
            },
            onBack = { confirmForget = false },
        )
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
            QuietButton(stringResource(R.string.f_sign_out), icon = Icons.AutoMirrored.Filled.ExitToApp, onClick = {
                scope.launch {
                    runCatching { app.core.api.logout() }
                    app.signOutLocal(forgetDevice = false)
                    onSignedOut()
                }
            })
            TextButton(onClick = { confirmForget = true }) { Text(stringResource(R.string.f_forget_device)) }
        }
    }
}
