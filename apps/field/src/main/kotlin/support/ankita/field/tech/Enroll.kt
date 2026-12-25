package support.ankita.field.tech

import android.content.Context
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import support.ankita.api.consent.ConsentNotice
import support.ankita.api.consent.WorkerForm
import support.ankita.api.http.ApiException
import support.ankita.api.http.OfflineException
import support.ankita.api.http.Problem
import support.ankita.api.model.FieldPatch
import support.ankita.api.model.FieldsPatch
import support.ankita.api.model.FormRecordBody
import support.ankita.api.signing.BundleSigning
import support.ankita.api.signing.Canonical
import support.ankita.api.sync.OutItem
import support.ankita.api.validation.FormRules
import support.ankita.core.consentNotice
import support.ankita.core.speech.Speaker
import support.ankita.core.sync.SyncWorker
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
import support.ankita.core.ui.ListenButton
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.field.FieldApp
import support.ankita.field.R
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp

/** A form that could not be finished and is opened again: still on this phone (the server refused it), or on the server. */
sealed interface FormSource {
    data class OnPhone(val id: String) : FormSource
    data class OnServer(val id: String, val problem: String?) : FormSource
}

/** How sending a form ended. */
private sealed interface Sent {
    /** A worker with a record. [code]: no mobile of their own, so staff give them a code. [others]: who else is on the mobile they share, as far as the tech may see. [nothingNew]: their card or a form before this one stands. */
    data class Done(val workerId: String, val code: Boolean, val others: List<String>? = null, val nothingNew: Boolean = false) : Sent
    data class Waiting(val code: Boolean) : Sent
    data class Unfinished(val reason: Int) : Sent

    companion object {
        val Saver = androidx.compose.runtime.saveable.listSaver<Sent?, Any>(
            save = { s -> when (s) { null -> emptyList(); is Done -> listOf("done", s.workerId, s.code, s.others?.joinToString(" ") ?: "-"); is Waiting -> listOf("waiting", s.code); is Unfinished -> listOf("unfinished", s.reason) } },
            restore = { l -> when (l.firstOrNull()) { "done" -> Done(l[1] as String, l[2] as Boolean, (l[3] as String).takeIf { it != "-" }?.split(" ")?.filter { it.isNotEmpty() }); "waiting" -> Waiting(l[1] as Boolean); "unfinished" -> Unfinished(l[1] as Int); else -> null } },
        )
    }
}

/**
 * T5: the worker hears the notice in their own language and answers it themselves, then the tech types the details, signs and sends. The server
 * makes the record at once; when it cannot (somebody has this mobile, a value is wrong) the form waits under "Forms to finish" with the reason.
 * Nothing is written down before the worker's yes.
 */
@Composable
fun EnrollScreen(formId: String, onDone: () -> Unit, again: FormSource? = null) {
    val app = LocalFieldApp.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notice = remember { consentNotice(context) }
    val old = remember { (again as? FormSource.OnPhone)?.let { app.outbox.find(it.id) }?.let(::fieldsOf).orEmpty() }
    val onServer = again as? FormSource.OnServer

    var step by rememberSaveable { mutableIntStateOf(if (again == null || onServer?.problem == "consent_missing") CONSENT else DETAILS) }
    // typed words survive a turned phone or a call in between
    var language by rememberSaveable { mutableStateOf("") }
    var played by rememberSaveable { mutableStateOf(false) }
    var agreed by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf(old[WorkerForm.NAME].orEmpty()) }
    var phone by rememberSaveable { mutableStateOf(old[WorkerForm.PHONE].orEmpty()) }
    var noPhone by rememberSaveable { mutableStateOf(old.isNotEmpty() && old[WorkerForm.PHONE].isNullOrBlank()) }
    var age by rememberSaveable { mutableStateOf(old[WorkerForm.AGE].orEmpty()) }
    var term by rememberSaveable { mutableStateOf(old[WorkerForm.TERM].orEmpty()) }
    var newHere by rememberSaveable { mutableStateOf(old[WorkerForm.NEW_HERE].orEmpty()) }
    var version by rememberSaveable { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sent by rememberSaveable(stateSaver = Sent.Saver) { mutableStateOf<Sent?>(null) }
    // somebody else's record is in the way of this form: whose, and what the server said about it
    var clash by remember { mutableStateOf<Problem?>(null) }
    var ends by remember { mutableStateOf("") }
    var earlier by remember { mutableStateOf("") }
    // what was answered so far: one answer can bring up the next question
    var said by remember { mutableStateOf(FormRecordBody()) }
    var reload by remember { mutableIntStateOf(0) }

    fun form() = WorkerForm(name, phone, noPhone, age, term, language.ifBlank { old[WorkerForm.LANGUAGE].orEmpty() }, newHere)
    fun work(block: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                block()
            } catch (e: ApiException) {
                clash = e.problem?.takeIf { e.code in setOf("duplicate_phone", "person_differs", "maybe_listed", "other_district", "said_before", "old_mobile") }
                if (e.code == "version_conflict") { version = 0; reload++ }       // the office was at it meanwhile: show what is there now
                error = context.getString(OutWords.reason(e.code) ?: ErrorText.of(e))
            } catch (e: Exception) {
                error = context.getString(ErrorText.of(e))
            } finally {
                busy = false
            }
        }
    }

    /** What the boxes say now goes to the server before a record is made from the form, whichever button is pressed. */
    suspend fun keep(id: String) {
        val yes = if (agreed) WorkerForm.consent(notice, language, played) else emptyList()
        // an emptied box is sent too: the server keeps what was there before otherwise
        val changes = form().fields() + listOfNotNull((WorkerForm.PHONE to "").takeIf { noPhone }) + yes
        app.core.api.correctBundle(id, FieldsPatch(version, changes.map { FieldPatch(it.first, it.second) }))
        version = app.core.api.bundle(id).version
    }

    fun make(answer: FormRecordBody) = work {
        val id = onServer!!.id
        said = answer
        keep(id)
        val r = app.core.api.bundleRecord(id, answer.copy(version = version))
        sent = Sent.Done(r.workerId, code = r.signIn == "staff_code" || answer.sharedPhone == true, others = r.sharesWith.takeIf { answer.sharedPhone == true }, nothingNew = r.newForm == false)
    }

    fun sign() = work {
        val yes = if (agreed) WorkerForm.consent(notice, language, played) else old.filterKeys { it.startsWith(WorkerForm.CONSENT) }.toList()
        val body = seal(app, context, formId, form().fields() + yes)
        if (body == null) {
            error = context.getString(R.string.f_location_none)
            return@work
        }
        // stored before it is sent: whatever happens to the connection, the form is on this phone
        app.outbox.add(OutItem(formId, OutItem.FORM, body, Instant.now().toString(), label = name.trim()))
        (again as? FormSource.OnPhone)?.let { app.outbox.remove(it.id) }
        sent = send(app, context, formId, noPhone)
    }
    // the form says where it was signed: asked for here, because a tech may enrol before their first check-in
    val location = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (Locator.allowed(context)) sign() else error = context.getString(R.string.f_location_form)
    }

    // the app was closed while this form was on its way: it is not signed a second time
    LaunchedEffect(Unit) {
        if (sent == null && onServer == null && (app.outbox.find(formId) != null || app.answerTo(formId) != null)) work { sent = send(app, context, formId, noPhone) }
    }
    if (onServer != null) LaunchedEffect(onServer.id, reload) {
        val changed = error
        if (version == 0) work {
            val b = app.core.api.bundle(onServer.id)
            val f = WorkerForm.of { key -> b.value(key) }
            name = f.name; phone = f.phone; noPhone = f.noPhone; age = f.age; term = f.term; language = f.language; newHere = f.newHere
            version = b.version
            if (reload > 0) error = changed
        }
    }

    // a new step starts at its top
    key(step, sent != null) { FScreen(stringResource(if (again == null) R.string.f_enroll_title else R.string.f_form_correct), onBack = onDone) {
        val s = sent
        when {
            s != null -> Finished(app, s, onDone)
            step == CONSENT -> ConsentStep(
                notice, language, onLanguage = { language = it; played = false }, onPlayed = { played = true },
                onYes = { agreed = true; step = DETAILS }, onNo = { step = REFUSED },
            )
            step == REFUSED -> {
                Text(stringResource(R.string.f_consent_no), style = MaterialTheme.typography.titleMedium)
                BigButton(stringResource(support.ankita.core.R.string.core_back), onDone)
            }
            else -> {
                if (step == DETAILS) {
                    Text(stringResource(R.string.f_step_details), style = MaterialTheme.typography.titleMedium)
                    val phoneError = phone.takeIf { it.length == 10 }?.let { FormRules.phone(it) }
                    val ageError = age.takeIf { it.length == 2 }?.toIntOrNull()?.takeIf { it !in WorkerForm.AGES }
                    InputField(name, { name = it.take(100) }, stringResource(R.string.f_full_name))
                    if (!noPhone) InputField(
                        phone, { phone = it.filter(Char::isDigit).take(10) }, stringResource(R.string.f_phone), keyboard = KeyboardType.Phone,
                        error = phoneError?.let { stringResource(support.ankita.core.R.string.core_err_validation) }, complete = phone.length == 10 && phoneError == null,
                    )
                    Tick(noPhone, stringResource(R.string.f_no_phone)) { noPhone = it; if (it) phone = "" }
                    InputField(
                        age, { age = it.filter(Char::isDigit).take(2) }, stringResource(R.string.f_age), keyboard = KeyboardType.Number,
                        error = ageError?.let { stringResource(R.string.f_age_wrong) }, complete = age.length == 2 && ageError == null,
                    )
                    Text(stringResource(R.string.f_term), style = MaterialTheme.typography.titleMedium)
                    Choice(term == "1y", stringResource(R.string.f_term_1)) { term = "1y" }
                    Choice(term == "5y", stringResource(R.string.f_term_5)) { term = "5y" }
                    if (onServer == null) {
                        // asked while the worker is there: a name that another district has too would keep the form waiting later
                        Text(stringResource(R.string.f_new_here), style = MaterialTheme.typography.titleMedium)
                        Choice(newHere == "yes", stringResource(R.string.f_new_here_yes)) { newHere = "yes" }
                        Choice(newHere == "no", stringResource(R.string.f_new_here_no)) { newHere = "no" }
                        BigButton(stringResource(R.string.f_next), { step = SIGN }, enabled = form().complete && newHere.isNotEmpty())
                    } else {
                        BigButton(stringResource(R.string.f_form_finish), icon = Icons.Filled.Check, enabled = !busy && version > 0 && form().complete, onClick = { make(FormRecordBody()) })
                        clash?.let { c ->
                            val looked = c.code == "person_differs"
                            c.existingInitials?.let { Text(stringResource(R.string.f_form_whose, it, c.existingAge?.toString() ?: "–"), style = MaterialTheme.typography.titleMedium) }
                            c.existingWorkerId?.takeIf { c.code != "old_mobile" }?.let { worker ->
                                QuietButton(stringResource(if (looked) R.string.f_form_same_sure else R.string.f_form_same), enabled = !busy, onClick = { make(said.copy(workerId = worker, samePerson = true.takeIf { looked })) })
                            }
                            c.listed.forEach { p ->
                                Text(
                                    listOfNotNull(
                                        stringResource(R.string.f_form_listed, listOfNotNull(p.age?.let { stringResource(R.string.f_form_age, it.toString()) }, p.village, p.district).joinToString(", ").ifEmpty { "–" }),
                                        p.cardEnds?.let { stringResource(R.string.f_form_card_ends, it) }, p.phoneEnds?.let { stringResource(R.string.f_form_phone_ends, it) },
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                QuietButton(stringResource(R.string.f_form_same), enabled = !busy, onClick = { make(said.copy(workerId = p.workerId, samePerson = null)) })
                            }
                            if (c.code == "maybe_listed") {
                                if (c.more || said.cardEnds != null) {
                                    Text(stringResource(if (c.listed.isEmpty()) R.string.f_form_ends_none else R.string.f_form_more), style = MaterialTheme.typography.bodyLarge)
                                    InputField(ends, { ends = it.filter(Char::isDigit).take(4) }, stringResource(R.string.f_form_ends), keyboard = KeyboardType.Number, complete = ends.length == 4)
                                    QuietButton(stringResource(R.string.f_form_ends_go), enabled = !busy, onClick = { make(said.copy(cardEnds = ends.ifEmpty { null })) })
                                }
                                if (c.elsewhere) Text(stringResource(R.string.f_form_elsewhere_too), style = MaterialTheme.typography.bodyLarge)
                                QuietButton(stringResource(R.string.f_form_not_listed), enabled = !busy, onClick = { make(said.copy(workerId = null, samePerson = null, notListed = true, cardEnds = null)) })
                            } else if (c.code == "other_district") {
                                Text(stringResource(R.string.f_form_elsewhere_note), style = MaterialTheme.typography.bodyLarge)
                                QuietButton(stringResource(R.string.f_form_elsewhere_yes), enabled = !busy, onClick = onDone)
                                QuietButton(stringResource(R.string.f_form_elsewhere_no), enabled = !busy, onClick = {
                                    make(said.copy(workerId = null, samePerson = null, notListed = true, sharedPhone = true.takeIf { c.by == "mobile" } ?: said.sharedPhone))
                                })
                            } else if (c.code == "old_mobile") {
                                Text(stringResource(R.string.f_form_old_mobile, c.phoneEnds.orEmpty()), style = MaterialTheme.typography.titleMedium)
                                QuietButton(stringResource(R.string.f_form_old_mobile_gone), enabled = !busy, onClick = { make(said.copy(oldMobile = "gone")) })
                                QuietButton(stringResource(R.string.f_form_old_mobile_keep), enabled = !busy, onClick = { make(said.copy(oldMobile = "keep")) })
                            } else if (c.code == "said_before") {
                                Text(stringResource(if (c.looked) R.string.f_form_before_none else R.string.f_form_before), style = MaterialTheme.typography.bodyLarge)
                                InputField(earlier, { earlier = it.take(100) }, stringResource(R.string.f_form_before_box))
                                QuietButton(stringResource(R.string.f_form_before_go), enabled = !busy && earlier.isNotBlank(), onClick = { make(said.copy(workerId = null, samePerson = null, cardEnds = null, lookFor = earlier.trim())) })
                                QuietButton(stringResource(R.string.f_form_before_new), enabled = !busy, onClick = { make(said.copy(workerId = null, samePerson = null, notListed = true, cardEnds = null, lookFor = null)) })
                            } else QuietButton(stringResource(R.string.f_form_shared), enabled = !busy, onClick = {
                                // a record that was picked from the list stays picked; one that turned out to be somebody else does not
                                make(if (looked) said.copy(workerId = null, samePerson = null, sharedPhone = true) else said.copy(sharedPhone = true))
                            })
                        }
                    }
                } else {
                    Text(stringResource(R.string.f_step_sign), style = MaterialTheme.typography.titleMedium)
                    Text(listOf(name.trim(), if (noPhone) stringResource(R.string.f_no_phone) else phone, age).joinToString(" · "), style = MaterialTheme.typography.bodyLarge)
                    BigButton(stringResource(R.string.f_sign_and_send), icon = Icons.Filled.Lock, enabled = !busy, onClick = {
                        if (Locator.allowed(context)) sign() else location.launch(Locator.ASK)
                    })
                    QuietButton(stringResource(support.ankita.core.R.string.core_back), { step = DETAILS }, enabled = !busy)
                }
            }
        }
        error?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
    } }
}

private const val CONSENT = 0
private const val DETAILS = 1
private const val SIGN = 2
private const val REFUSED = 3

private suspend fun send(app: FieldApp, context: Context, id: String, noPhone: Boolean): Sent {
    try {
        app.flushOutbox()
    } catch (e: OfflineException) {
        // it waits: said below
    }
    app.outbox.find(id)?.let { left ->
        if (left.refused != null) return Sent.Unfinished(OutWords.reason(left))
        SyncWorker.kick(context)
        return Sent.Waiting(noPhone)
    }
    val answer = app.answerTo(id)
    val worker = answer?.workerId
    return if (worker != null) Sent.Done(worker, code = noPhone) else Sent.Unfinished(OutWords.reason(answer?.recordProblem) ?: R.string.f_why_office)
}

@Composable
private fun Finished(app: FieldApp, s: Sent, onDone: () -> Unit) {
    when (s) {
        is Sent.Waiting -> {
            StateChip(StateGlyph.HALF, stringResource(R.string.f_bundle_queued))
            if (s.code) Text(stringResource(R.string.f_bundle_queued_code), style = MaterialTheme.typography.bodyLarge)
        }
        is Sent.Unfinished -> {
            StateChip(StateGlyph.ALERT, stringResource(s.reason))
            Text(stringResource(R.string.f_form_unfinished), style = MaterialTheme.typography.bodyLarge)
        }
        is Sent.Done -> {
            StateChip(StateGlyph.FULL, stringResource(R.string.f_form_done))
            if (s.nothingNew) Text("⚠ " + stringResource(R.string.f_form_not_new), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(if (s.code) R.string.f_form_done_code else R.string.f_form_done_note), style = MaterialTheme.typography.bodyLarge)
            if (s.code) SignInCodeStep(s.workerId)
            s.others?.let { OthersOnMobile(it) }
        }
    }
    BigButton(stringResource(support.ankita.core.R.string.core_back), onDone)
}

/** The notice in the worker's own language, read out by the phone where it has a voice for it, and their answer to tap themselves. */
@Composable
private fun ConsentStep(notice: ConsentNotice, language: String, onLanguage: (String) -> Unit, onPlayed: () -> Unit, onYes: () -> Unit, onNo: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val speaker = remember { Speaker(context) }
    var reading by remember { mutableStateOf<Job?>(null) }
    var line by remember { mutableIntStateOf(-1) }
    var heard by rememberSaveable(language) { mutableStateOf(false) }
    var noVoice by remember(language) { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { speaker.shutdown() } }

    Text(stringResource(R.string.f_step_consent), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.f_consent_how), style = MaterialTheme.typography.bodyLarge)
    val text = notice.languages.firstOrNull { it.code == language }
    if (text == null) {
        notice.languages.forEach { l -> QuietButton(l.name, { onLanguage(l.code) }) }
        return
    }
    QuietButton(stringResource(R.string.f_consent_language, text.name), { reading?.cancel(); speaker.stop(); line = -1; onLanguage("") })
    if (!text.reviewed) StateChip(StateGlyph.ALERT, stringResource(R.string.f_consent_draft))
    ListenButton(speaking = line >= 0, onListen = {
        if (line >= 0) {
            reading?.cancel()
            speaker.stop()
            line = -1
        } else {
            reading = scope.launch {
                val voice = speaker.voiceFor(text.voices)
                if (voice == null) {
                    noVoice = true
                    return@launch
                }
                for ((i, words) in text.spoken.withIndex()) {
                    line = i
                    if (speaker.speak(words, voice) != Speaker.Outcome.SPOKEN) {
                        line = -1
                        return@launch
                    }
                }
                line = -1
                heard = true
                onPlayed()
            }
        }
    })
    if (noVoice) StateChip(StateGlyph.ALERT, stringResource(R.string.f_consent_no_voice))
    CompositionLocalProvider(LocalLayoutDirection provides if (text.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            text.rows.forEachIndexed { i, (words, heading) ->
                Text(words, style = if (heading) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge, fontWeight = if (i == line) FontWeight.Bold else null)
            }
            // the worker's own yes: only after the notice was played to the end, or the tech says that it was read out
            if (!heard) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { Tick(false, stringResource(R.string.f_consent_read)) { heard = it } }
            } else {
                Text(text.ask, style = MaterialTheme.typography.headlineSmall)
                BigButton(text.yes, onYes, icon = Icons.Filled.Check)
                QuietButton(text.no, onNo)
            }
        }
    }
}

/** The signed form as it goes to the server. Null when the phone does not know where it is. */
private suspend fun seal(app: FieldApp, context: Context, id: String, fields: List<Pair<String, String>>): String? {
    val fix = Locator.current(context) ?: Locator.last(context) ?: return null
    val envelope = JsonObject(
        mapOf(
            "id" to JsonPrimitive(id),
            "captured_at" to JsonPrimitive(Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()),
            "lat" to Canonical.coordinate(fix.lat),
            "lng" to Canonical.coordinate(fix.lng),
            "gps_accuracy_m" to Canonical.metres(fix.accuracyM),
            "manifest" to JsonObject(
                mapOf(
                    "scans" to JsonArray(emptyList()),
                    "voice_notes" to JsonArray(emptyList()),
                    "fields" to JsonArray(fields.map { (key, value) -> JsonObject(mapOf("field_key" to JsonPrimitive(key), "value" to JsonPrimitive(value), "source" to JsonPrimitive("typed"))) }),
                ),
            ),
        ),
    )
    return Json.encodeToString(JsonObject.serializer(), BundleSigning.seal(app.signer, envelope).body)
}

/** What was typed into a form that is stored on this phone. */
private fun fieldsOf(item: OutItem): Map<String, String> = runCatching {
    Json.parseToJsonElement(item.body).jsonObject.getValue("manifest").jsonObject.getValue("fields").jsonArray.associate {
        it.jsonObject.getValue("field_key").jsonPrimitive.content to it.jsonObject["value"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }
}.getOrDefault(emptyMap())
