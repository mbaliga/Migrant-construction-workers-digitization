package support.ankita.field.tech

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.launch
import support.ankita.api.http.ApiException
import support.ankita.api.model.CaseDeathBody
import support.ankita.api.model.CaseNominee
import support.ankita.api.model.CaseNomineeBody
import support.ankita.api.model.CasePersonBody
import support.ankita.api.model.CasePhoneBody
import support.ankita.api.model.CaseRelativeBody
import support.ankita.api.model.ClaimCreateRequest
import support.ankita.api.model.ClaimStepBody
import support.ankita.api.model.ClaimView
import support.ankita.api.model.WorkerCase
import support.ankita.api.routing.Capabilities
import support.ankita.api.schemes.SchemeChips
import support.ankita.api.validation.BoardDate
import support.ankita.api.validation.FormRules
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
import support.ankita.core.ui.Load
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.core.ui.rememberLoad
import support.ankita.field.R
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp

private val SEX = linkedMapOf("female" to R.string.f_case_woman, "male" to R.string.f_case_man, "other" to R.string.f_case_other_sex)
private val KIN = linkedMapOf(
    "spouse" to R.string.f_kin_spouse, "son" to R.string.f_case_son, "daughter" to R.string.f_case_daughter, "mother" to R.string.f_case_mother, "father" to R.string.f_case_father,
    "brother" to R.string.f_case_brother, "sister" to R.string.f_case_sister, "grandchild" to R.string.f_case_grandchild, "other" to R.string.f_kin_other,
)

private fun caseError(e: Exception): Int = when ((e as? ApiException)?.code) {
    "claim_exists" -> R.string.f_claim_exists
    "scheme_not_active" -> R.string.f_claim_not_open
    "duplicate_phone" -> R.string.f_why_phone
    "nominee_chosen" -> R.string.f_case_nominee_stays
    "claim_filed" -> R.string.f_case_claim_filed
    "claim_not_draft", "invalid_transition", "version_conflict" -> R.string.f_claim_changed
    "validation_failed" -> R.string.f_case_look_again
    else -> ErrorText.of(e)
}

/** One thing at a time, with its error or what was done under the button that did it. */
private class Work(val busy: Boolean, val error: Int?, val go: (suspend () -> Unit) -> Unit)

@Composable
private fun rememberWork(key: Any?): Work {
    val scope = rememberCoroutineScope()
    var busy by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<Int?>(null) }
    return Work(busy, error) { block ->
        busy = true
        error = null
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                error = caseError(e)
            } finally {
                busy = false
            }
        }
    }
}

@Composable
private fun Wrong(error: Int?) {
    error?.let { Text("⚠ " + stringResource(it), color = MaterialTheme.colorScheme.error) }
}

/**
 * What the NGO's list and a short form leave open and the benefits rest on: is the worker a woman, how old are they, who is in the family, who is
 * the nominee. Also that somebody has died, and the claims. Needs signal; every look is logged.
 */
@Composable
internal fun CaseStep(workerId: String) {
    val app = LocalFieldApp.current
    if (!may(app, Capabilities.MANAGE_CLAIMS)) return
    var case by remember(workerId) { mutableStateOf<WorkerCase?>(null) }
    var part by remember(workerId) { mutableStateOf<String?>(null) }
    var saved by remember(workerId) { mutableStateOf<Int?>(null) }
    val work = rememberWork(workerId)
    suspend fun load() { case = app.core.api.case(workerId) }
    // Written down is written down, also when the signal goes before the page is read again: the parts close then, so that nobody sends the same twice.
    val change: (Int, suspend () -> Unit) -> Unit = { done, block ->
        saved = null
        work.go {
            block()
            try { load() } catch (e: Exception) { case = null }
            saved = done
        }
    }
    fun toggle(name: String) { part = if (part == name && case != null) null else name; saved = null; if (case == null) work.go { load() } }

    PartTitle(R.string.f_case_claims, part == "claims" && case != null, !work.busy) { toggle("claims") }
    case?.takeIf { part == "claims" }?.let { ClaimsPart(it, work.busy, change) }
    PartTitle(R.string.f_case_person, part == "person" && case != null, !work.busy) { toggle("person") }
    case?.takeIf { part == "person" }?.let { PersonPart(it, work.busy, change) }
    PartTitle(R.string.f_case_death, part == "death" && case != null, !work.busy) { toggle("death") }
    case?.takeIf { part == "death" }?.let { DeathPart(it, work.busy, change) }
    Answer(saved, work.error)
}

/** Opens one part and closes the one before. That one may have been long and further up, so the page goes to where the new part begins. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PartTitle(title: Int, open: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val here = remember { BringIntoViewRequester() }
    Column(Modifier.bringIntoViewRequester(here)) { QuietButton(stringResource(title), enabled = enabled, onClick = onClick) }
    LaunchedEffect(open) { if (open) here.bringIntoView() }
}

/** What a step did, or why it did not work. The parts above can be longer than the screen, so the page goes to where the answer is. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Answer(saved: Int?, error: Int?) {
    if (saved == null && error == null) return
    val here = remember { BringIntoViewRequester() }
    Column(Modifier.bringIntoViewRequester(here)) {
        saved?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyLarge) }
        Wrong(error)
    }
    LaunchedEffect(saved, error) { here.bringIntoView() }
}

@Composable
private fun ClaimsPart(c: WorkerCase, busy: Boolean, change: (Int, suspend () -> Unit) -> Unit) {
    val app = LocalFieldApp.current
    if (c.stopped) Text(stringResource(R.string.f_case_stopped), style = MaterialTheme.typography.bodyLarge)
    else if (!c.dead && !c.tracked) Text(stringResource(R.string.f_case_not_asked), style = MaterialTheme.typography.bodyLarge)
    else if (!c.dead) {
        var sure by remember(c) { mutableStateOf(false) }
        QuietButton(stringResource(if (sure) R.string.f_case_stop_sure else R.string.f_case_stop), enabled = !busy, onClick = { if (sure) change(R.string.f_case_stop_done) { app.core.api.caseStop(c.workerId) } else sure = true })
    }
    c.claims.forEach { claim ->
        Text(claim.schemeName, style = MaterialTheme.typography.titleMedium)
        ClaimSteps(claim, busy, change)
        HorizontalDivider()
    }
    val can = c.benefits.filter { it.claimFor != null }
    if (can.isNotEmpty()) Text(stringResource(R.string.f_case_can), style = MaterialTheme.typography.titleMedium)
    can.forEach { b ->
        Text(b.name, style = MaterialTheme.typography.bodyLarge)
        val who = if (b.claimFor == "nominee") c.nominees.filter { b.claimNominees?.contains(it.id) != false } else emptyList()
        if (who.isEmpty()) {
            QuietButton(stringResource(R.string.f_claim_start), enabled = !busy, onClick = { change(R.string.f_claim_started) { app.core.api.createClaim(ClaimCreateRequest(c.workerId, b.schemeCode, "worker")) } })
        } else who.forEach { n ->
            QuietButton(stringResource(R.string.f_claim_start_for, if (c.nominees.size > 1) n.name + ", " + share(n) else n.name), enabled = !busy, onClick = { change(R.string.f_claim_started) { app.core.api.createClaim(ClaimCreateRequest(c.workerId, b.schemeCode, "nominee", n.id)) } })
        }
    }
    val later = c.benefits.filter { !c.dead && it.claimFor == null && SchemeChips.isForFamily(it.schemeCode) && it.stateChip in setOf("active", "renewal_due") }
    if (later.isNotEmpty()) Text(stringResource(R.string.f_case_later), style = MaterialTheme.typography.titleMedium)
    later.forEach { Text(it.name, style = MaterialTheme.typography.bodyLarge) }
    val rest = c.benefits.filter { it.claimFor == null && it.stateChip != "claim_in_progress" && it !in later }
    if (rest.isNotEmpty()) Text(stringResource(R.string.f_case_not_open), style = MaterialTheme.typography.titleMedium)
    rest.forEach { Text(it.name + ": " + it.reason, style = MaterialTheme.typography.bodyLarge) }
}

/** Where one claim stands, and what a field tech can write down about it: sent, not sent after all, or taken away. The board's answers are for the office. */
@Composable
private fun ClaimSteps(claim: ClaimView, busy: Boolean, change: (Int, suspend () -> Unit) -> Unit) {
    val app = LocalFieldApp.current
    var dropping by remember(claim.id) { mutableStateOf(false) }
    var why by remember(claim.id) { mutableStateOf("") }
    Text(
        stringResource(
            when (claim.status) {
                "draft" -> R.string.f_claim_draft
                "filed" -> R.string.f_claim_filed
                "under_review" -> R.string.f_claim_review
                "paid" -> R.string.f_claim_paid
                else -> R.string.f_claim_rejected
            },
        ) + (if (claim.claimantType == "nominee") " " + stringResource(R.string.f_claim_for_nominee) else "") + claim.statusReason?.let { " $it" }.orEmpty(),
        style = MaterialTheme.typography.bodyLarge,
    )
    when (claim.status) {
        "draft" -> {
            BigButton(stringResource(R.string.f_claim_sent), enabled = !busy, onClick = { change(R.string.f_claim_sent_done) { app.core.api.claimStep(claim.id, ClaimStepBody(claim.version, "filed")) } })
            if (!dropping) {
                QuietButton(stringResource(R.string.f_claim_drop), enabled = !busy, onClick = { dropping = true })
            } else {
                InputField(why, { why = it.take(200) }, stringResource(R.string.f_step_reason))
                QuietButton(stringResource(R.string.f_claim_drop_sure), enabled = !busy && why.trim().length >= 3, onClick = { change(R.string.f_claim_dropped) { app.core.api.dropClaim(claim.id, why.trim()) } })
            }
        }
        "filed" -> QuietButton(stringResource(R.string.f_claim_back), enabled = !busy, onClick = { change(R.string.f_claim_back_done) { app.core.api.claimStep(claim.id, ClaimStepBody(claim.version, "draft")) } })
    }
}

@Composable
private fun PersonPart(c: WorkerCase, busy: Boolean, change: (Int, suspend () -> Unit) -> Unit) {
    val app = LocalFieldApp.current
    var gender by remember(c) { mutableStateOf(c.gender) }
    var age by remember(c) { mutableStateOf(c.age?.toString().orEmpty()) }
    var name by remember(c) { mutableStateOf("") }
    Text(stringResource(R.string.f_case_why), style = MaterialTheme.typography.bodyLarge)
    Text(stringResource(R.string.f_case_sex), style = MaterialTheme.typography.titleMedium)
    SEX.forEach { (code, word) -> Choice(gender == code, stringResource(word)) { gender = code } }
    if (!c.birthDateKnown) InputField(age, { age = it.filter(Char::isDigit).take(3) }, stringResource(R.string.f_case_age), keyboard = KeyboardType.Number)
    val years = age.toIntOrNull().takeIf { !c.birthDateKnown && it != c.age }
    InputField(name, { name = it.take(100) }, stringResource(R.string.f_case_name))
    BigButton(stringResource(R.string.f_case_save), enabled = !busy && (years != null || name.isNotBlank() || (gender != null && gender != c.gender)), onClick = {
        change(R.string.f_case_saved) { app.core.api.casePerson(c.workerId, CasePersonBody(gender.takeIf { it != c.gender }, years, name.trim().ifEmpty { null })) }
    })
    HorizontalDivider()
    if (!c.dead) MobileForm(c, busy, change)
    Text(stringResource(R.string.f_case_family), style = MaterialTheme.typography.titleMedium)
    if (c.family.isEmpty()) Text(stringResource(R.string.f_case_nobody), style = MaterialTheme.typography.bodyLarge)
    var off by remember(c) { mutableStateOf<String?>(null) }
    c.family.forEach { p ->
        Text(line(p.name, p.relation, p.age, if (p.isStudent == true) stringResource(R.string.f_case_school_line, p.schoolClass ?: "?") else null), style = MaterialTheme.typography.bodyLarge)
        if (off != p.id) QuietButton(stringResource(R.string.f_case_take_off), enabled = !busy, onClick = { off = p.id })
        else QuietButton(stringResource(R.string.f_case_take_off_sure), enabled = !busy, onClick = { change(R.string.f_case_taken_off) { app.core.api.removeRelative(c.workerId, p.id) } })
    }
    var adding by remember(c) { mutableStateOf(false) }
    if (!adding) QuietButton(stringResource(R.string.f_case_add), enabled = !busy, onClick = { adding = true }) else RelativeForm(c, busy, change)
    HorizontalDivider()
    Text(stringResource(R.string.f_case_nominee), style = MaterialTheme.typography.titleMedium)
    if (c.nominees.isEmpty()) Text(stringResource(R.string.f_case_no_nominee), style = MaterialTheme.typography.bodyLarge)
    c.nominees.forEach { n -> Text(line(n.name, n.relation, n.age, listOfNotNull(share(n).takeIf { c.nominees.size > 1 }, n.guardianName?.let { stringResource(R.string.f_case_guardian_line, it) }).joinToString(" · ").ifEmpty { null }), style = MaterialTheme.typography.bodyLarge) }
    var choosing by remember(c) { mutableStateOf(false) }
    if (!c.dead || c.nominees.isEmpty()) {
        if (!choosing) QuietButton(stringResource(if (c.nominees.isEmpty()) R.string.f_case_nominee_add else R.string.f_case_nominee_other), enabled = !busy, onClick = { choosing = true }) else NomineeForm(c, busy, change)
    }
}

private fun share(n: CaseNominee): String = n.sharePercent.toBigDecimal().stripTrailingZeros().toPlainString() + "%"

/** The worker has a new mobile, or none any more: the old one opens nothing from then on. */
@Composable
private fun MobileForm(c: WorkerCase, busy: Boolean, change: (Int, suspend () -> Unit) -> Unit) {
    val app = LocalFieldApp.current
    var open by remember(c) { mutableStateOf(false) }
    var phone by remember(c) { mutableStateOf("") }
    var none by remember(c) { mutableStateOf(false) }
    var taken by remember(c) { mutableStateOf(false) }
    if (!open) return QuietButton(stringResource(R.string.f_case_mobile), enabled = !busy, onClick = { open = true })
    Text(stringResource(R.string.f_case_mobile_note), style = MaterialTheme.typography.bodyLarge)
    if (!none) InputField(phone, { phone = it.filter(Char::isDigit).take(10); taken = false }, stringResource(R.string.f_phone), keyboard = KeyboardType.Phone, complete = phone.length == 10 && FormRules.phone(phone) == null)
    Tick(none, stringResource(R.string.f_no_phone)) { none = it; taken = false }
    val ready = !busy && (none || (phone.length == 10 && FormRules.phone(phone) == null))
    fun go(shared: Boolean) = change(if (none || shared) R.string.f_case_mobile_code else R.string.f_case_mobile_done) {
        try {
            app.core.api.casePhone(c.workerId, CasePhoneBody(if (none) null else FormRules.phoneE164(phone), true.takeIf { shared }))
        } catch (e: ApiException) {
            taken = e.code == "duplicate_phone"
            throw e
        }
    }
    BigButton(stringResource(R.string.f_case_save), enabled = ready, onClick = { go(false) })
    if (taken) QuietButton(stringResource(R.string.f_case_mobile_shared), enabled = ready, onClick = { go(true) })
    HorizontalDivider()
}

@Composable
private fun line(name: String, relation: String, age: Int?, more: String?): String =
    listOfNotNull(name, KIN[relation]?.let { stringResource(it) } ?: relation, age?.toString(), more).joinToString(" · ")

@Composable
private fun RelativeForm(c: WorkerCase, busy: Boolean, change: (Int, suspend () -> Unit) -> Unit) {
    val app = LocalFieldApp.current
    var name by remember(c) { mutableStateOf("") }
    var relation by remember(c) { mutableStateOf<String?>(null) }
    var age by remember(c) { mutableStateOf("") }
    var gender by remember(c) { mutableStateOf<String?>(null) }
    var school by remember(c) { mutableStateOf<Boolean?>(null) }
    var level by remember(c) { mutableStateOf("") }
    InputField(name, { name = it.take(120) }, stringResource(R.string.f_kin_name))
    Text(stringResource(R.string.f_kin_relation), style = MaterialTheme.typography.titleMedium)
    KIN.forEach { (code, word) -> Choice(relation == code, stringResource(word)) { relation = code } }
    InputField(age, { age = it.filter(Char::isDigit).take(3) }, stringResource(R.string.f_case_age), keyboard = KeyboardType.Number)
    Text(stringResource(R.string.f_case_sex_kin), style = MaterialTheme.typography.titleMedium)
    SEX.forEach { (code, word) -> Choice(gender == code, stringResource(word)) { gender = code } }
    Text(stringResource(R.string.f_case_school), style = MaterialTheme.typography.titleMedium)
    Choice(school == true, stringResource(R.string.f_case_school_yes)) { school = true }
    Choice(school == false, stringResource(R.string.f_case_school_no)) { school = false }
    if (school == true) InputField(level, { level = it.take(10) }, stringResource(R.string.f_case_class))
    val kin = relation
    BigButton(stringResource(R.string.f_case_add_go), enabled = !busy && name.trim().length >= 2 && kin != null, onClick = {
        change(R.string.f_case_added) { app.core.api.addRelative(c.workerId, CaseRelativeBody(name.trim(), kin!!, age.toIntOrNull(), gender, school, level.trim().takeIf { school == true && it.isNotEmpty() })) }
    })
}

@Composable
private fun NomineeForm(c: WorkerCase, busy: Boolean, change: (Int, suspend () -> Unit) -> Unit) {
    val app = LocalFieldApp.current
    var name by remember(c) { mutableStateOf("") }
    var relation by remember(c) { mutableStateOf<String?>(null) }
    var age by remember(c) { mutableStateOf("") }
    var guardian by remember(c) { mutableStateOf("") }
    InputField(name, { name = it.take(120) }, stringResource(R.string.f_case_nominee_name))
    Text(stringResource(R.string.f_kin_relation), style = MaterialTheme.typography.titleMedium)
    KIN.forEach { (code, word) -> Choice(relation == code, stringResource(word)) { relation = code } }
    InputField(age, { age = it.filter(Char::isDigit).take(3) }, stringResource(R.string.f_case_age), keyboard = KeyboardType.Number)
    val child = age.toIntOrNull()?.let { it < 18 } == true
    if (child) InputField(guardian, { guardian = it.take(120) }, stringResource(R.string.f_case_guardian))
    val kin = relation
    BigButton(stringResource(R.string.f_case_nominee_go), enabled = !busy && name.trim().length >= 2 && kin != null && (!child || guardian.trim().length >= 2), onClick = {
        change(R.string.f_case_nominee_done) { app.core.api.caseNominee(c.workerId, CaseNomineeBody(name.trim(), kin!!, age.toIntOrNull(), guardian.trim().takeIf { child })) }
    })
}

@Composable
private fun DeathPart(c: WorkerCase, busy: Boolean, change: (Int, suspend () -> Unit) -> Unit) {
    val app = LocalFieldApp.current
    var on by remember(c) { mutableStateOf(c.diedOn?.let(BoardDate::write).orEmpty()) }
    var seen by remember(c) { mutableStateOf(false) }
    var sure by remember(c) { mutableStateOf(false) }
    val day = BoardDate.parse(on)
    Text(if (c.dead) stringResource(R.string.f_case_died_on, c.diedOn?.let(BoardDate::write).orEmpty()) else stringResource(R.string.f_case_death_note), style = MaterialTheme.typography.bodyLarge)
    InputField(on, { on = it.take(10) }, stringResource(R.string.f_case_death_date), error = if (on.length >= 8 && day == null) stringResource(R.string.f_card_date_wrong) else null)
    Tick(seen, stringResource(R.string.f_case_certificate)) { seen = it }
    BigButton(stringResource(R.string.f_case_death_go), enabled = !busy && seen && day != null, onClick = { change(R.string.f_case_death_done) { app.core.api.died(c.workerId, CaseDeathBody(day!!, true)) } })
    if (c.dead) {
        if (!sure) QuietButton(stringResource(R.string.f_case_alive), enabled = !busy, onClick = { sure = true })
        else QuietButton(stringResource(R.string.f_case_alive_sure), enabled = !busy, onClick = { change(R.string.f_case_alive_done) { app.core.api.aliveAfterAll(c.workerId) } })
    }
}

/** Every claim of this area that still waits, whoever started it: the worker on their own phone, or staff. */
@Composable
fun ClaimsScreen(onBack: () -> Unit, onOpen: (String) -> Unit) {
    val app = LocalFieldApp.current
    var from by remember { mutableStateOf(0) }
    var turn by remember { mutableStateOf(0) }
    val load = rememberLoad(from, turn) { app.core.api.openClaims(from) }
    val work = rememberWork(Unit)
    var saved by remember { mutableStateOf<Int?>(null) }
    FScreen(stringResource(R.string.f_claims_title), onBack = onBack) {
        Text(stringResource(R.string.f_claims_note), style = MaterialTheme.typography.bodyLarge)
        saved?.let { StateChip(StateGlyph.FULL, stringResource(it)) }
        Wrong(work.error)
        when (val s = load.state) {
            Load.Loading -> Text("…")
            is Load.Failed -> Text("⚠ " + stringResource(ErrorText.of(s.error)), color = MaterialTheme.colorScheme.error)
            is Load.Ready -> {
                if (s.value.items.isEmpty()) Text(stringResource(R.string.f_claims_none), style = MaterialTheme.typography.bodyLarge)
                s.value.items.forEach { c ->
                    HorizontalDivider()
                    Text(c.schemeName, style = MaterialTheme.typography.titleMedium)
                    Text(listOfNotNull(c.workerName, c.workerDistrict).joinToString(" · "), style = MaterialTheme.typography.bodyLarge)
                    ClaimSteps(c, work.busy) { done, block -> saved = null; work.go { block(); saved = done; turn++ } }
                    QuietButton(stringResource(R.string.f_claims_open), onClick = { onOpen(c.workerId) })
                }
                if (from > 0) QuietButton(stringResource(R.string.f_claims_before), onClick = { from -= 50 })
                if (s.value.hasMore) QuietButton(stringResource(R.string.f_claims_more), onClick = { from += 50 })
            }
        }
    }
}
