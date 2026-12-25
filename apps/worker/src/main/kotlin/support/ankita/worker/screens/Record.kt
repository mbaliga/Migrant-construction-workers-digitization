package support.ankita.worker.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Instant
import kotlinx.coroutines.launch
import support.ankita.api.http.ApiException
import support.ankita.api.model.ConsentRequest
import support.ankita.api.model.ConsentView
import support.ankita.api.model.DependantView
import support.ankita.api.model.EnrollmentView
import support.ankita.api.model.WorkerDetail
import support.ankita.api.model.MyErasure
import support.ankita.api.model.WorkerRecord
import support.ankita.api.model.WorkerFields
import support.ankita.api.validation.CardDates
import support.ankita.api.validation.FormRules
import support.ankita.core.consentNotice
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.Dates
import support.ankita.core.ui.ErrorPanel
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.FullSheetConfirm
import support.ankita.core.ui.InputField
import support.ankita.core.ui.Load
import support.ankita.core.ui.Loading
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.core.ui.SyncLine
import support.ankita.core.ui.rememberLoad
import support.ankita.worker.R
import support.ankita.worker.Routes
import support.ankita.worker.ui.LocalWorkerApp
import support.ankita.worker.ui.WScreen

private data class RecordData(val worker: WorkerDetail, val enrollment: EnrollmentView?, val record: WorkerRecord?, val erasure: MyErasure?, val stale: Boolean)

/** What the board has said, in words. A card without a known end date is "approved", never "good". */
private fun cardWords(r: WorkerRecord): Int = when (r.cardStatus) {
    "approved" -> R.string.w_card_approved
    "filled" -> R.string.w_card_filled
    "waiting" -> R.string.w_card_waiting
    "renewal" -> R.string.w_card_renewing
    "lapsed" -> R.string.w_renewal_over
    "not_approved", "rejected" -> R.string.w_card_refused
    else -> R.string.w_card_none
}

private fun latest(list: List<EnrollmentView>): EnrollmentView? = CardDates(list).card ?: list.maxByOrNull { it.id }

/** W8: my record / ID card. Aadhaar is shown as the last four digits only. */
@Composable
fun RecordScreen(onOpen: (String) -> Unit, onSignedOut: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    var confirmSignOut by remember { mutableStateOf(false) }
    val load = rememberLoad(app) {
        val id = app.workerId ?: error("not signed in")
        val w = app.core.api.worker(id)
        val e = runCatching { app.core.api.enrollments(id) }.getOrNull()
        val r = runCatching { app.core.api.myRecord() }.getOrNull()
        val x = runCatching { app.core.api.myErasure() }.getOrNull()
        RecordData(w.value, e?.value?.let(::latest), r?.value, x, w.isStale)
    }
    if (confirmSignOut) {
        FullSheetConfirm(stringResource(R.string.w_sign_out_confirm), stringResource(R.string.w_sign_out), onConfirm = {
            scope.launch {
                runCatching { app.core.api.logout() }
                onSignedOut()
            }
        }, onBack = { confirmSignOut = false })
        return
    }
    val data = (load.state as? Load.Ready<RecordData>)?.value
    val lines = data?.let { d ->
        listOfNotNull(
            d.worker.fullName,
            d.worker.aadhaarLast4?.let { stringResource(R.string.w_aadhaar_last4, it) },
            (d.enrollment?.registrationNo ?: d.record?.registrationNo)?.let { stringResource(R.string.w_registration_no, it) },
            d.enrollment?.validUntil?.takeIf { it >= java.time.LocalDate.now().toString() }?.let { stringResource(R.string.w_valid_until, Dates.day(it)) },
            d.record?.let { stringResource(cardWords(it)) },
            when (d.record?.takeIf { it.cardStatus == "approved" }?.cardReceived) {
                "yes" -> stringResource(R.string.w_card_got)
                "no" -> stringResource(R.string.w_card_not_got)
                else -> null
            },
        )
    }.orEmpty()
    WScreen(stringResource(R.string.w_record_title), lines.joinToString(". "), onBack = null) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> {
                SyncLine(stale = s.value.stale, queued = 0)
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        lines.forEachIndexed { i, l -> Text(l, style = if (i == 0) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge) }
                    }
                }
                // staff have asked for this record to be deleted: the worker's answer is needed, so it does not hide in the list below
                if (s.value.erasure?.let { it.open && !it.youConfirmed } == true) {
                    Text("⚠ " + stringResource(R.string.w_erase_asked), style = MaterialTheme.typography.titleMedium)
                    BigButton(stringResource(R.string.w_erase_h), { onOpen(Routes.ERASE) }, icon = Icons.Filled.Delete)
                }
                val camps = s.value.record?.camps.orEmpty()
                if (camps.isNotEmpty()) {
                    Text(stringResource(R.string.w_camps), style = MaterialTheme.typography.titleMedium)
                    camps.forEach { c ->
                        val place = listOfNotNull(c.site, c.mandal, c.district).distinct().joinToString(", ")
                        Text((c.date?.let { Dates.day(it) } ?: stringResource(R.string.w_camp_no_date)) + "\n" + place, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
        QuietButton(stringResource(R.string.w_nominee), { onOpen(Routes.NOMINEE) }, icon = Icons.Filled.Favorite)
        QuietButton(stringResource(R.string.w_family), { onOpen(Routes.FAMILY) }, icon = Icons.Filled.Person)
        QuietButton(stringResource(R.string.w_renewal), { onOpen(Routes.RENEWAL) }, icon = Icons.Filled.DateRange)
        QuietButton(stringResource(R.string.w_my_details), { onOpen(Routes.DETAILS) }, icon = Icons.Filled.Edit)
        QuietButton(stringResource(R.string.w_consents), { onOpen(Routes.CONSENTS) }, icon = Icons.Filled.Lock)
        QuietButton(stringResource(R.string.w_language), { onOpen(Routes.LANG) }, icon = Icons.Filled.Settings)
        QuietButton(stringResource(R.string.w_erase_h), { onOpen(Routes.ERASE) }, icon = Icons.Filled.Delete)
        QuietButton(stringResource(R.string.w_sign_out), { confirmSignOut = true }, icon = Icons.AutoMirrored.Filled.ExitToApp)
    }
}

/**
 * Deleting everything Ankita has about the worker. Their own yes is the first of three; a field tech and an admin come after it, and until
 * then it can be taken back here. Asked twice, because it cannot be undone.
 */
@Composable
fun EraseScreen(onBack: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val load = rememberLoad(app) { app.core.api.myErasure() }
    var now by remember { mutableStateOf<MyErasure?>(null) }
    var sure by remember { mutableStateOf(false) }
    var kept by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val state = now ?: (load.state as? Load.Ready<MyErasure>)?.value
    fun answer(yes: Boolean) {
        busy = true
        error = null
        scope.launch {
            try {
                now = if (yes) app.core.api.confirmMyErasure() else app.core.api.keepMyRecord()
                kept = !yes
                sure = false
            } catch (e: Exception) {
                error = context.getString(ErrorText.of(e))
            } finally {
                busy = false
            }
        }
    }
    val gone = stringResource(R.string.w_erase_p)
    val card = stringResource(R.string.w_erase_card)
    val who = stringResource(R.string.w_erase_who)
    val lines = when {
        state == null -> emptyList()
        state.youConfirmed -> listOf(stringResource(R.string.w_erase_wait))
        kept -> listOf(stringResource(R.string.w_erase_kept))
        else -> listOfNotNull(if (state.open) stringResource(R.string.w_erase_asked) else null, gone, card, who)
    }
    if (sure) {
        FullSheetConfirm(gone, stringResource(R.string.w_erase_yes), onConfirm = { if (!busy) answer(true) }, onBack = { sure = false })
        return
    }
    WScreen(stringResource(R.string.w_erase_h), lines.joinToString(" "), onBack = onBack) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> {
                lines.forEachIndexed { i, l -> Text(l, style = if (i == 0) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge) }
                if (state?.youConfirmed == true) {
                    BigButton(stringResource(R.string.w_erase_no), { answer(false) }, enabled = !busy)
                } else if (!kept) {
                    BigButton(stringResource(R.string.w_erase_no), { if (state?.open == true) answer(false) else onBack() }, enabled = !busy)
                    QuietButton(stringResource(R.string.w_erase_b), { sure = true }, icon = Icons.Filled.Delete, enabled = !busy)
                }
                error?.let { Text("⚠ $it", style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}

/** W9: renewal due. No self-service renewal exists; the worker is routed to a tech via the NGO. */
@Composable
fun RenewalScreen(onBack: () -> Unit, onHelp: () -> Unit) {
    val app = LocalWorkerApp.current
    val load = rememberLoad(app) {
        val forms = app.core.api.enrollments(app.workerId ?: error("not signed in")).value
        CardDates(forms) to runCatching { app.core.api.myRecord() }.getOrNull()?.value
    }
    val dueText = (load.state as? Load.Ready<Pair<CardDates, WorkerRecord?>>)?.value?.let { (dates, record) ->
        val until = dates.card?.validUntil?.let { Dates.day(it) }.orEmpty()
        when (dates.renewal(record?.cardStatus)) {
            CardDates.Renewal.UNKNOWN -> stringResource(R.string.w_renewal_unknown)
            CardDates.Renewal.STATE -> stringResource(cardWords(record!!))
            CardDates.Renewal.LATER -> stringResource(R.string.w_renewal_none) + "\n" + stringResource(R.string.w_valid_until, until)
            CardDates.Renewal.SOON -> stringResource(R.string.w_renewal_due_on, until)
            CardDates.Renewal.WAITING -> stringResource(if (dates.waiting?.status == "submitted") R.string.w_card_waiting else R.string.w_card_filled) + if (dates.over || until.isEmpty()) "" else "\n" + stringResource(R.string.w_valid_until, until)
            CardDates.Renewal.OVER -> stringResource(R.string.w_renewal_over)
        }
    }.orEmpty()
    val how = stringResource(R.string.w_renewal_how)
    WScreen(stringResource(R.string.w_renewal_title), "$dueText. $how", onBack = onBack) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> {
                Text(dueText, style = MaterialTheme.typography.titleLarge)
                Text(how, style = MaterialTheme.typography.bodyLarge)
                BigButton(stringResource(R.string.w_help_call), onHelp, icon = Icons.Filled.Call)
            }
        }
    }
}

/** W11: family (read-only for the worker). */
@Composable
fun FamilyScreen(onBack: () -> Unit) {
    val app = LocalWorkerApp.current
    val load = rememberLoad(app) { app.core.api.dependants(app.workerId ?: error("not signed in")) }
    val people = (load.state as? Load.Ready<support.ankita.api.http.Fetched<List<DependantView>>>)?.value?.value.orEmpty()
    val note = stringResource(R.string.w_family_note)
    val relWords = people.map { relationWord(it.relation) }
    WScreen(stringResource(R.string.w_family_title), people.zip(relWords).joinToString(". ") { (p, r) -> "${p.fullName}, $r" } + ". " + note, onBack = onBack) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> {
                SyncLine(stale = s.value.isStale, queued = 0)
                if (people.isEmpty()) Text(stringResource(R.string.w_family_none), style = MaterialTheme.typography.bodyLarge)
                people.zip(relWords).forEach { (p, r) ->
                    Card(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Icon(Icons.Filled.AccountCircle, contentDescription = null)
                            Column(Modifier.padding(start = 12.dp)) {
                                Text(p.fullName, style = MaterialTheme.typography.titleMedium)
                                Text(listOfNotNull(r, (p.age ?: p.ageAtCapture)?.toString(), if (p.isStudent) stringResource(R.string.w_student) else null).joinToString(" · "))
                            }
                        }
                    }
                }
                Text(note, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** W14: self-edit of the fields the server lets a worker change (address, bank, language). */
@Composable
fun DetailsScreen(onBack: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val load = rememberLoad(app) { app.core.api.worker(app.workerId ?: error("not signed in")).value }
    val worker = (load.state as? Load.Ready<WorkerDetail>)?.value
    var address by remember(worker) { mutableStateOf(worker?.presentAddress.orEmpty()) }
    // the server shows only the last digits, so a new number is typed whole and twice, never into the old one
    var account by remember(worker) { mutableStateOf("") }
    var accountAgain by remember(worker) { mutableStateOf("") }
    var accountError by remember { mutableStateOf<String?>(null) }
    var bank by remember(worker) { mutableStateOf(worker?.bankName.orEmpty()) }
    var ifsc by remember(worker) { mutableStateOf(worker?.ifsc.orEmpty()) }
    var ifscError by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val ifscBad = stringResource(R.string.w_err_ifsc)
    val accountBad = stringResource(R.string.w_err_account)
    val saved = stringResource(R.string.w_saved)
    val note = stringResource(R.string.w_details_note)
    WScreen(stringResource(R.string.w_details_title), note, onBack = onBack) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> {
                Text(note, style = MaterialTheme.typography.bodyMedium)
                InputField(address, { address = it }, stringResource(R.string.w_present_address), singleLine = false)
                InputField(account, { account = it.filter(Char::isDigit).take(20); accountError = null }, stringResource(R.string.w_bank_account), keyboard = KeyboardType.Number)
                FormRules.lastDigits(s.value.bankAccount)?.let { Text(stringResource(R.string.w_account_now, it), style = MaterialTheme.typography.bodyLarge) }
                if (account.isNotEmpty()) InputField(accountAgain, { accountAgain = it.filter(Char::isDigit).take(20); accountError = null }, stringResource(R.string.w_account_again), keyboard = KeyboardType.Number, error = accountError)
                InputField(bank, { bank = it }, stringResource(R.string.w_bank_name))
                InputField(ifsc, { ifsc = it.uppercase().take(11); ifscError = null }, stringResource(R.string.w_ifsc), error = ifscError)
                BigButton(stringResource(R.string.w_save), icon = Icons.Filled.Check, enabled = !busy, onClick = {
                    val w = s.value
                    if (ifsc.isNotBlank() && FormRules.ifsc(ifsc) != null) {
                        ifscError = ifscBad
                        return@BigButton
                    }
                    if (!FormRules.accountTyped(account, accountAgain)) {
                        accountError = accountBad
                        return@BigButton
                    }
                    val fields = WorkerFields(
                        presentAddress = address.takeIf { it != w.presentAddress.orEmpty() },
                        bankAccount = account.ifEmpty { null },
                        bankName = bank.takeIf { it != w.bankName.orEmpty() },
                        ifsc = ifsc.takeIf { it != w.ifsc.orEmpty() },
                        preferredLanguage = app.core.settings.language?.takeIf { it != w.preferredLanguage },
                    )
                    busy = true
                    scope.launch {
                        message = try {
                            app.core.api.patchWorker(w.id, w.version, fields)
                            load.reload()
                            saved
                        } catch (e: Exception) {
                            if ((e as? ApiException)?.isConflict == true) load.reload()      // what somebody else wrote is what they look at next
                            context.getString(ErrorText.of(e))
                        } finally {
                            busy = false
                        }
                    }
                })
                message?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}

private val PURPOSES = listOf("enrollment", "benefit_tracking", "research")

/** W15: consents. `enrollment` cannot be withdrawn; withdrawing benefit tracking pauses benefits (server returns draft). */
@Composable
fun ConsentsScreen(onBack: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val load = rememberLoad(app) { app.core.api.consents(app.workerId ?: error("not signed in")) }
    var confirm by remember { mutableStateOf<ConsentView?>(null) }
    var asking by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val pending = confirm
    if (pending != null) {
        val text = stringResource(if (pending.purpose == "benefit_tracking") R.string.w_consent_withdraw_tracking else R.string.w_consent_withdraw_research)
        FullSheetConfirm(text, stringResource(R.string.w_consent_withdraw), onConfirm = {
            scope.launch {
                message = try {
                    app.core.api.withdrawConsent(pending.workerId, pending.id)
                    null
                } catch (e: Exception) {
                    context.getString(ErrorText.of(e))
                }
                confirm = null
                load.reload()
            }
        }, onBack = { confirm = null })
        return
    }
    asking?.let { purpose ->
        YesScreen(purposeTitle(purpose), onBack = { asking = null }) { notice, language ->
            app.core.api.giveConsent(app.workerId ?: error("not signed in"), ConsentRequest(purpose, notice, language, "app_tap", Instant.now().toString()))
            asking = null
            load.reload()
        }
        return
    }
    val consents = (load.state as? Load.Ready<List<ConsentView>>)?.value.orEmpty()
    val titles = PURPOSES.associateWith { purposeTitle(it) }
    WScreen(stringResource(R.string.w_consents_title), titles.values.joinToString(". "), onBack = onBack) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> PURPOSES.forEach { purpose ->
                val active = consents.firstOrNull { it.purpose == purpose && it.withdrawnAt == null }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(titles.getValue(purpose), style = MaterialTheme.typography.titleMedium)
                        if (active != null) StateChip(StateGlyph.FULL, stringResource(R.string.w_consent_given, Dates.day(active.givenAt)))
                        else StateChip(StateGlyph.EMPTY, stringResource(R.string.w_consent_off))
                        when {
                            purpose == "enrollment" -> Text(stringResource(if (active != null) R.string.w_consent_required else R.string.w_consent_ask), style = MaterialTheme.typography.bodyMedium)
                            active != null -> QuietButton(stringResource(R.string.w_consent_withdraw), { confirm = active })
                            else -> QuietButton(stringResource(R.string.w_consent_give), { message = null; asking = purpose })
                        }
                    }
                }
            }
        }
        message?.let { Text("⚠ $it", style = MaterialTheme.typography.bodyLarge) }
    }
}

/** What the worker says yes to, shown and read out before the yes: the same notice that is played before a form, and its version goes with the yes. */
@Composable
private fun YesScreen(purpose: String, onBack: () -> Unit, onYes: suspend (notice: String, language: String) -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val notice = remember { consentNotice(context) }
    val text = notice.languages.firstOrNull { it.code == app.core.settings.language } ?: notice.languages.first { it.code == "en" }
    val rows = remember(text) { text.rowsFor(purpose) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    WScreen(stringResource(R.string.w_consents_title), (rows.map { it.first } + text.ask).joinToString(". "), onBack = onBack) {
        CheckingNotice()
        rows.forEach { (words, heading) -> Text(words, style = if (heading) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge) }
        Text(text.ask, style = MaterialTheme.typography.headlineSmall)
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge) }
        BigButton(text.yes, icon = Icons.Filled.Check, enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    onYes(notice.version, text.code)
                } catch (e: Exception) {
                    error = context.getString(ErrorText.of(e))
                } finally {
                    busy = false
                }
            }
        })
        QuietButton(text.no, onBack)
    }
}

@Composable
private fun purposeTitle(p: String): String = stringResource(
    when (p) {
        "enrollment" -> R.string.w_consent_enrollment
        "benefit_tracking" -> R.string.w_consent_benefit_tracking
        else -> R.string.w_consent_research
    },
)

@Composable
fun relationWord(code: String?): String = stringResource(
    when (FormRules.relationOf(code)?.code) {
        "spouse" -> R.string.w_rel_spouse
        "son" -> R.string.w_rel_son
        "daughter" -> R.string.w_rel_daughter
        "mother" -> R.string.w_rel_mother
        "father" -> R.string.w_rel_father
        "brother" -> R.string.w_rel_brother
        "sister" -> R.string.w_rel_sister
        "grandchild" -> R.string.w_rel_grandchild
        else -> R.string.w_rel_other
    },
)
