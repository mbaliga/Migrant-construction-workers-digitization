package support.ankita.field.admin

import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import support.ankita.api.http.ApiException
import support.ankita.api.model.DashboardResponse
import support.ankita.api.model.TechCreateRequest
import support.ankita.api.model.TechItem
import support.ankita.api.model.WorkerFields
import support.ankita.api.model.WorkerListItem
import support.ankita.api.routing.Capabilities
import support.ankita.api.routing.RoomSet
import support.ankita.api.validation.FormRules
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.Dates
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
import support.ankita.core.ui.Load
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.core.ui.rememberLoad
import support.ankita.field.R
import support.ankita.field.startEmulation
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp
import support.ankita.field.ui.Tab
import support.ankita.field.ui.TabbedRooms

private sealed interface AdminScreen {
    data object Tabs : AdminScreen
    data object Invite : AdminScreen
    data class ViewAs(val tech: TechItem) : AdminScreen
}

/** Admin rooms on the phone: Overview, Field team (invite, view as tech), Conflicts, Add/correct worker. Tabs follow capabilities. */
@Composable
fun AdminRooms(set: RoomSet.AdminRooms, onSignedOut: () -> Unit, onEmulationStarted: () -> Unit) {
    val app = LocalFieldApp.current
    val scope = rememberCoroutineScope()
    val caps = set.capabilities
    var tab by rememberSaveable { mutableStateOf("overview") }
    var screen by remember { mutableStateOf<AdminScreen>(AdminScreen.Tabs) }
    val tabs = buildList {
        add(Tab("overview", stringResource(R.string.f_tab_overview), Icons.Filled.Home))
        if (Capabilities.INVITE_TECH in caps || Capabilities.EMULATE_TECH in caps) add(Tab("team", stringResource(R.string.f_tab_team), Icons.Filled.Person))
        if (Capabilities.REVIEW_CONFLICTS in caps) add(Tab("conflicts", stringResource(R.string.f_tab_conflicts), Icons.Filled.Warning))
        if (Capabilities.OVERRIDE_WORKER in caps) add(Tab("add", stringResource(R.string.f_tab_add), Icons.Filled.Add))
    }
    val signOut = {
        scope.launch {
            runCatching { app.core.api.logout() }
            app.signOutLocal(forgetDevice = false)
            onSignedOut()
        }
        Unit
    }
    when (val s = screen) {
        AdminScreen.Invite -> InviteScreen(onBack = { screen = AdminScreen.Tabs })
        is AdminScreen.ViewAs -> ViewAsScreen(s.tech, onBack = { screen = AdminScreen.Tabs }, onStarted = onEmulationStarted)
        AdminScreen.Tabs -> TabbedRooms(tabs, selected = tab, onSelect = { tab = it }) { key ->
            when (key) {
                "team" -> TeamScreen(caps, onInvite = { screen = AdminScreen.Invite }, onViewAs = { screen = AdminScreen.ViewAs(it) })
                "conflicts" -> ConflictsScreen()
                "add" -> AddOrOverrideScreen()
                else -> OverviewScreen(caps, signOut)
            }
        }
    }
}

/** The server's canned dashboards (`GET /v1/admin/dashboard/{name}`); each answers several tiles. */
private val CARDS = listOf(
    "overview" to R.string.f_card_overview,
    "field-team" to R.string.f_card_field_team,
    "renewals" to R.string.f_card_renewals,
)

/** A2 Overview: de-identified cards (small groups already suppressed by the server). */
@Composable
private fun OverviewScreen(caps: Set<String>, onSignOut: () -> Unit) {
    FScreen(stringResource(R.string.f_overview_title), actions = {
        TextButton(onClick = onSignOut, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) { Text(stringResource(R.string.f_sign_out)) }
    }) {
        CARDS.forEach { (card, title) ->
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            CardBody(card)
            HorizontalDivider()
        }
    }
}

@Composable
private fun CardBody(card: String) {
    val app = LocalFieldApp.current
    val load = rememberLoad(card) { app.core.api.dashboard(card) }
    when (val s = load.state) {
        Load.Loading -> Text("…")
        is Load.Failed -> {
            val e = s.error
            Text(
                if (e is ApiException && (e.status == 404 || e.status == 501)) stringResource(R.string.f_card_unavailable) else "⚠ " + stringResource(ErrorText.of(e)),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        is Load.Ready -> CardTable(s.value)
    }
}

@Composable
private fun CardTable(d: DashboardResponse) {
    // one small table per tile; tiles the admin may not see are left out by the server (omitted_tiles)
    d.tiles.forEach { t ->
        Text(t.title, style = MaterialTheme.typography.titleSmall)
        if (t.columns.isNotEmpty()) Text(t.columns.joinToString("  ·  ") { it.name }, style = MaterialTheme.typography.labelLarge)
        if (t.rows.isEmpty()) Text("—", style = MaterialTheme.typography.bodyMedium)
        t.rows.take(20).forEach { row ->
            Text(row.joinToString("  ·  ") { (it as? JsonPrimitive)?.content ?: if (it is JsonNull) "—" else it.toString() }, style = MaterialTheme.typography.bodyMedium)
        }
        if (t.truncated || t.rows.size > 20) Text("…", style = MaterialTheme.typography.bodySmall)
    }
    d.caveats.forEach { Text("ⓘ $it", style = MaterialTheme.typography.bodySmall) }
}

/** A5 Field team. */
@Composable
private fun TeamScreen(caps: Set<String>, onInvite: () -> Unit, onViewAs: (TechItem) -> Unit) {
    val app = LocalFieldApp.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val load = rememberLoad(Unit) { app.core.api.techs() }
    var note by remember { mutableStateOf<String?>(null) }
    FScreen(stringResource(R.string.f_team_title)) {
        if (Capabilities.INVITE_TECH in caps) BigButton(stringResource(R.string.f_invite_tech), onInvite, icon = Icons.Filled.Add)
        note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        when (val s = load.state) {
            Load.Loading -> Text("…")
            is Load.Failed -> Text("⚠ " + stringResource(ErrorText.of(s.error)))
            is Load.Ready -> {
                if (s.value.items.isEmpty()) Text(stringResource(R.string.f_team_none))
                s.value.items.forEach { t ->
                    Text(t.fullName ?: t.employeeCode, style = MaterialTheme.typography.titleMedium)
                    Text(listOfNotNull(t.employeeCode, t.status, t.lastShiftAt?.let { Dates.day(it) }).joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
                    Row {
                        if (Capabilities.EMULATE_TECH in caps && t.status == "active") {
                            TextButton(onClick = { onViewAs(t) }) { Text(stringResource(R.string.f_view_as)) }
                        }
                        if (Capabilities.INVITE_TECH in caps && t.status != "active") {
                            TextButton(onClick = {
                                scope.launch {
                                    note = try {
                                        app.core.api.inviteTech(t.id, "sms")
                                        context.getString(R.string.f_invite_sent)
                                    } catch (e: Exception) {
                                        context.getString(ErrorText.of(e))
                                    }
                                }
                            }) { Text(stringResource(R.string.f_send_invite)) }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

/**
 * Picks a region id (the server types `assigned_region_id` / `region_id` as a UUID): the admin's regions from `/v1/me/regions` (every
 * region for a super admin), or the last profile's regions without signal. Districts are listed by name, never as raw ids.
 */
@Composable
private fun RegionPicker(selected: String, onSelect: (String) -> Unit) {
    val app = LocalFieldApp.current
    val load = rememberLoad(Unit) {
        runCatching { app.core.api.regions() }.getOrElse { e -> app.lastProfile?.regions?.takeIf { it.isNotEmpty() } ?: throw e }
    }
    Text(stringResource(R.string.f_region), style = MaterialTheme.typography.titleMedium)
    when (val s = load.state) {
        Load.Loading -> Text("…")
        is Load.Failed -> Text("⚠ " + stringResource(ErrorText.of(s.error)))
        is Load.Ready -> {
            if (s.value.isEmpty()) Text(stringResource(R.string.f_region_none), style = MaterialTheme.typography.bodyMedium)
            // districts first (where techs and workers are placed), then whole states
            s.value.sortedWith(compareBy({ it.district == null }, { it.state }, { it.district })).forEach { r ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = selected == r.id, onClick = { onSelect(r.id) })
                    Text(listOfNotNull(r.district, r.state).joinToString(", ").ifBlank { "—" })
                }
            }
        }
    }
}

/** A6 Invite: create the tech record, then send the invite by SMS or show the code to read out in person. */
@Composable
private fun InviteScreen(onBack: () -> Unit) {
    val app = LocalFieldApp.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var region by remember { mutableStateOf("") }
    val langs = remember { mutableStateListOf("te") }
    var channel by remember { mutableStateOf("sms") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    FScreen(stringResource(R.string.f_invite_title), onBack = onBack) {
        val phoneError = phone.takeIf { it.isNotBlank() }?.let { FormRules.phone(it) }
        InputField(name, { name = it.take(100) }, stringResource(R.string.f_full_name))
        InputField(phone, { phone = it.filter(Char::isDigit).take(10) }, stringResource(R.string.f_phone), keyboard = KeyboardType.Phone,
            error = phoneError?.let { stringResource(support.ankita.core.R.string.core_err_validation) })
        RegionPicker(region) { region = it }
        Text(stringResource(R.string.f_languages), style = MaterialTheme.typography.titleMedium)
        listOf("te" to "తెలుగు", "hi" to "हिंदी", "en" to "English").forEach { (code, label) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(checked = code in langs, onCheckedChange = { if (it) langs.add(code) else langs.remove(code) })
                Text(label)
            }
        }
        listOf("sms" to R.string.f_channel_sms, "in_person" to R.string.f_channel_in_person).forEach { (c, label) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = channel == c, onClick = { channel = c })
                Text(stringResource(label))
            }
        }
        if (result == null) {
            BigButton(stringResource(R.string.f_send_invite), icon = Icons.AutoMirrored.Filled.Send,
                enabled = !busy && name.isNotBlank() && phone.isNotBlank() && phoneError == null && region.isNotBlank() && langs.isNotEmpty(),
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            val e164 = FormRules.phoneE164(phone) ?: phone
                            val tech = app.core.api.createTech(TechCreateRequest(name.trim(), e164, region, langs.toList()))
                            val inv = app.core.api.inviteTech(tech.id, channel)
                            result = inv.code?.let { context.getString(R.string.f_invite_code_show, it, Dates.dateTime(inv.expiresAt)) }
                                ?: context.getString(R.string.f_invite_sent)
                        } catch (e: Exception) {
                            error = context.getString(ErrorText.of(e))
                        } finally {
                            busy = false
                        }
                    }
                })
        } else {
            StateChip(StateGlyph.FULL, result!!)
            BigButton(stringResource(support.ankita.core.R.string.core_back), onBack)
        }
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
    }
}

/** A11 View as tech: a reason is required and audited; the session is read-only and expires. */
@Composable
private fun ViewAsScreen(tech: TechItem, onBack: () -> Unit, onStarted: () -> Unit) {
    val app = LocalFieldApp.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reason by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val display = tech.fullName ?: tech.employeeCode
    FScreen(stringResource(R.string.f_view_as_title, display), onBack = onBack) {
        Text(stringResource(R.string.f_view_as_hint), style = MaterialTheme.typography.bodyLarge)
        val short = reason.isNotBlank() && FormRules.reason(reason) != null
        InputField(reason, { reason = it.take(500) }, stringResource(R.string.f_reason), singleLine = false,
            error = if (short) stringResource(R.string.f_reason_short) else null)
        BigButton(stringResource(R.string.f_start), icon = Icons.Filled.Search,
            enabled = !busy && reason.isNotBlank() && !short,
            onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        startEmulation(app, tech.id, display, reason.trim())
                        onStarted()
                    } catch (e: Exception) {
                        error = context.getString(ErrorText.of(e))
                    } finally {
                        busy = false
                    }
                }
            })
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
    }
}

/** A9 Conflicts (read here; resolution stays on the admin web console, which shows both versions side by side). */
@Composable
private fun ConflictsScreen() {
    val app = LocalFieldApp.current
    val load = rememberLoad(Unit) { app.core.api.conflicts() }
    FScreen(stringResource(R.string.f_conflicts_title)) {
        when (val s = load.state) {
            Load.Loading -> Text("…")
            is Load.Failed -> Text("⚠ " + stringResource(ErrorText.of(s.error)))
            is Load.Ready -> {
                if (s.value.items.isEmpty()) Text(stringResource(R.string.f_conflicts_none))
                s.value.items.forEach { c ->
                    Text(stringResource(R.string.f_conflict_line, c.entity, c.patchFields.joinToString()), style = MaterialTheme.typography.titleMedium)
                    Text(Dates.dateTime(c.createdAt), style = MaterialTheme.typography.bodyMedium)
                    HorizontalDivider()
                }
            }
        }
    }
}

/** A8 Add a worker or correct one; both need a reason that goes into the override record. */
@Composable
private fun AddOrOverrideScreen() {
    val app = LocalFieldApp.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf("new") }
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<WorkerListItem?>(null) }
    var name by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var district by remember { mutableStateOf("") }
    var region by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val found = rememberLoad(mode, query) {
        if (mode == "override" && query.length >= 2) app.core.api.findWorkers(name = query, limit = 20).items else emptyList()
    }
    FScreen(stringResource(R.string.f_add_title)) {
        listOf("new" to R.string.f_add_new, "override" to R.string.f_override).forEach { (m, label) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = mode == m, onClick = { mode = m; picked = null; message = null })
                Text(stringResource(label))
            }
        }
        if (mode == "override" && picked == null) {
            InputField(query, { query = it.take(60) }, stringResource(R.string.f_pick_worker))
            (found.state as? Load.Ready)?.value?.forEach { w ->
                TextButton(onClick = {
                    picked = w
                    name = w.displayName
                    district = w.presentDistrict.orEmpty()
                    phone = ""
                }) { Text(listOfNotNull(w.displayName, w.presentDistrict).joinToString(" · ")) }
            }
            return@FScreen
        }
        val phoneError = phone.takeIf { it.isNotBlank() }?.let { FormRules.phone(it) }
        InputField(name, { name = it.take(100) }, stringResource(R.string.f_full_name))
        InputField(phone, { phone = it.filter(Char::isDigit).take(10) }, stringResource(R.string.f_phone), keyboard = KeyboardType.Phone,
            error = phoneError?.let { stringResource(support.ankita.core.R.string.core_err_validation) })
        InputField(district, { district = it.take(60) }, stringResource(R.string.f_district))
        if (mode == "new") RegionPicker(region) { region = it }
        val short = reason.isNotBlank() && FormRules.reason(reason) != null
        InputField(reason, { reason = it.take(500) }, stringResource(R.string.f_reason), singleLine = false,
            error = if (short) stringResource(R.string.f_reason_short) else null)
        val ready = !busy && name.isNotBlank() && phoneError == null && reason.isNotBlank() && !short && (mode != "new" || (region.isNotBlank() && phone.isNotBlank()))
        BigButton(stringResource(if (mode == "new") R.string.f_add_new else R.string.f_override),
            icon = Icons.Filled.Add, enabled = ready, onClick = {
                busy = true
                message = null
                scope.launch {
                    message = try {
                        val e164 = phone.takeIf { it.isNotBlank() }?.let { FormRules.phoneE164(it) ?: it }
                        val p = picked
                        if (mode == "new") {
                            app.core.api.adminCreateWorker(WorkerFields(regionId = region, fullName = name.trim(), phone = e164, presentDistrict = district.ifBlank { null }, reason = reason.trim()))
                            context.getString(R.string.f_created)
                        } else if (p != null) {
                            app.core.api.adminOverrideWorker(p.id, p.version, WorkerFields(
                                fullName = name.trim().takeIf { it != p.displayName },
                                phone = e164,
                                presentDistrict = district.ifBlank { null }?.takeIf { it != p.presentDistrict },
                                reason = reason.trim(),
                            ))
                            picked = null
                            context.getString(R.string.f_override_saved)
                        } else null
                    } catch (e: Exception) {
                        context.getString(ErrorText.of(e))
                    } finally {
                        busy = false
                    }
                }
            })
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}
