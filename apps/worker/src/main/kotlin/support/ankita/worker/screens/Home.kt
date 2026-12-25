package support.ankita.worker.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import support.ankita.api.http.Fetched
import support.ankita.api.model.SchemeChip
import support.ankita.api.schemes.ChipKind
import support.ankita.api.schemes.HomeChip
import support.ankita.api.schemes.SchemeChips
import support.ankita.api.voice.VoiceIntent
import support.ankita.api.voice.VoiceIntents
import support.ankita.core.R.drawable as Pictures
import support.ankita.core.Settings
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.Dates
import support.ankita.core.ui.ErrorPanel
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.Load
import support.ankita.core.ui.Loading
import support.ankita.core.ui.Picture
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.core.ui.SyncLine
import support.ankita.core.ui.Tokens
import support.ankita.core.ui.rememberLoad
import support.ankita.worker.R
import support.ankita.worker.Routes
import support.ankita.worker.ui.LocalWorkerApp
import support.ankita.worker.ui.WScreen

data class ChipLabel(val glyph: StateGlyph, val word: String)

@Composable
fun chipLabel(c: HomeChip): ChipLabel = when (c.kind) {
    ChipKind.ACTIVE -> ChipLabel(StateGlyph.FULL, stringResource(R.string.w_chip_active))
    ChipKind.FAMILY -> ChipLabel(StateGlyph.FULL, stringResource(R.string.w_st_family))
    ChipKind.UNLOCKS_ON -> ChipLabel(StateGlyph.EMPTY, stringResource(R.string.w_chip_unlocks, Dates.day(c.date)))
    ChipKind.CLAIM_IN_PROGRESS -> ChipLabel(StateGlyph.HALF, stringResource(R.string.w_chip_claim))
    ChipKind.RENEWAL_DUE -> ChipLabel(StateGlyph.ALERT, stringResource(R.string.w_chip_renewal))
    ChipKind.CLAIMED -> ChipLabel(StateGlyph.FULL, stringResource(R.string.w_chip_claimed))
    ChipKind.NOT_ELIGIBLE -> ChipLabel(StateGlyph.EMPTY, stringResource(R.string.w_chip_not_eligible))
    ChipKind.UNKNOWN -> ChipLabel(StateGlyph.EMPTY, stringResource(R.string.w_chip_unknown))
}

/** One picture for each benefit, by the server's scheme code: the same ones the website uses. */
fun benefitPicture(schemeCode: String): Int = when (schemeCode) {
    "DEATH_NATURAL" -> Pictures.pic_death
    "DEATH_ACCIDENTAL" -> Pictures.pic_accident
    "FUNERAL_EXPENSES" -> Pictures.pic_funeral
    "EDU_SCHOLARSHIP" -> Pictures.pic_training
    "MATERNITY" -> Pictures.pic_birth
    "MARRIAGE_ASSISTANCE" -> Pictures.pic_marriage
    "PENSION" -> Pictures.pic_pension
    "HOSPITAL" -> Pictures.pic_hospital
    "DISABILITY" -> Pictures.pic_disability
    "DISABILITY_AIDS" -> Pictures.pic_aids
    "SKILL_TRAINING" -> Pictures.pic_training
    else -> Pictures.pic_benefits
}

/** The benefit's name in the worker's language. The server knows some of these languages only by its English names. */
@Composable
fun benefitName(schemeCode: String, server: String? = null): String = when (schemeCode) {
    "DEATH_NATURAL" -> R.string.w_b_death_natural
    "DEATH_ACCIDENTAL" -> R.string.w_b_death_accidental
    "FUNERAL_EXPENSES" -> R.string.w_b_funeral
    "EDU_SCHOLARSHIP" -> R.string.w_b_school
    "MATERNITY" -> R.string.w_b_birth
    "MARRIAGE_ASSISTANCE" -> R.string.w_b_marriage
    "PENSION" -> R.string.w_b_pension
    "HOSPITAL" -> R.string.w_b_hospital
    "DISABILITY" -> R.string.w_b_disability
    "DISABILITY_AIDS" -> R.string.w_b_aids
    "SKILL_TRAINING" -> R.string.w_b_training
    else -> null
}?.let { stringResource(it) } ?: server ?: stringResource(R.string.w_tab_home)

/** Who it is for or when, in the website's words: "you can ask" is only half of it for money that comes after an accident. */
@Composable
fun benefitCondition(schemeCode: String): String? = when (schemeCode) {
    "MATERNITY" -> R.string.w_b_birth_p
    "MARRIAGE_ASSISTANCE" -> R.string.w_b_marriage_p
    "HOSPITAL" -> R.string.w_b_hospital_p
    "DISABILITY" -> R.string.w_b_disability_p
    "DISABILITY_AIDS" -> R.string.w_b_aids_p
    "SKILL_TRAINING" -> R.string.w_b_training_p
    else -> null
}?.let { stringResource(it) }

/** Why, in the worker's language when the server's code is known, otherwise the server's own sentence. */
@Composable
private fun reason(c: SchemeChip): String = when (c.reasonCode) {
    "active" -> R.string.w_r_active
    "active_unlocked" -> R.string.w_r_active_unlocked
    "unlock_wait" -> R.string.w_r_unlock_wait
    "unlock_member" -> R.string.w_r_unlock_member
    "unlock_age" -> R.string.w_r_unlock_age
    "pending_approval" -> R.string.w_r_pending_approval
    "no_registration" -> R.string.w_r_no_registration
    "lapsed" -> R.string.w_r_lapsed
    "age_exceeded" -> R.string.w_r_age_exceeded
    "age_unknown" -> R.string.w_r_age_unknown
    "details_missing" -> R.string.w_r_details_missing
    "card_date_missing" -> R.string.w_r_card_date_missing
    "paused" -> R.string.w_r_paused
    "no_nominee" -> R.string.w_r_no_nominee
    "no_dependant" -> R.string.w_r_no_dependant
    "condition_not_met" -> R.string.w_r_condition_not_met
    "no_rule" -> R.string.w_r_no_rule
    "claimed" -> R.string.w_r_claimed
    else -> null
}?.let { stringResource(it) } ?: c.reason

/** "We are still checking these words": wherever money or a right is described, until a native speaker has read the language. */
@Composable
fun CheckingNotice() {
    if ((LocalWorkerApp.current.core.settings.language ?: "en") !in Settings.REVIEWED) StateChip(StateGlyph.ALERT, stringResource(R.string.w_checking))
}

/** W6: home, my schemes. Works offline from the last saved list (shown as such). */
@Composable
fun HomeScreen(onScheme: (String) -> Unit, onAsk: () -> Unit, onRenewal: () -> Unit) {
    val app = LocalWorkerApp.current
    val load = rememberLoad(app) { app.core.api.mySchemes() }
    val state = load.state
    val chips = (state as? Load.Ready<Fetched<List<SchemeChip>>>)?.value?.value?.let(SchemeChips::forHome).orEmpty()
    val labels = chips.map { chipLabel(it) }
    val names = chips.map { benefitName(it.chip.schemeCode, it.chip.name) }
    val conditions = chips.map { c -> benefitCondition(c.chip.schemeCode).takeIf { c.kind == ChipKind.ACTIVE } }
    val listen = names.indices.joinToString(" ") { i -> "${names[i]}: ${labels[i].word}. ${conditions[i].orEmpty()}" }
    WScreen(stringResource(R.string.w_home_title), listen, onBack = null) {
        when (state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(state.error)), load.reload)
            is Load.Ready -> {
                SyncLine(stale = state.value.isStale, queued = 0)
                if (chips.isEmpty()) Text(stringResource(R.string.w_home_empty), style = MaterialTheme.typography.bodyLarge)
                chips.forEachIndexed { i, c ->
                    val label = labels[i]
                    Card(Modifier.fillMaxWidth().clickable { onScheme(c.chip.schemeCode) }) {
                        Row(Modifier.padding(16.dp).heightIn(min = Tokens.BigTouch), verticalAlignment = Alignment.CenterVertically) {
                            Picture(benefitPicture(c.chip.schemeCode))
                            Column(Modifier.padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(names[i], style = MaterialTheme.typography.titleMedium)
                                StateChip(label.glyph, label.word)
                                conditions[i]?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                            }
                        }
                    }
                }
                if (chips.any { it.kind == ChipKind.RENEWAL_DUE }) QuietButton(stringResource(R.string.w_see_renewal), onRenewal, icon = Icons.Filled.Warning)
                CheckingNotice()
                QuietButton(stringResource(support.ankita.core.R.string.core_retry), load.reload, icon = Icons.Filled.Refresh)
            }
        }
        BigButton(stringResource(R.string.w_ask), onAsk, icon = Icons.Filled.Call)
    }
}

/** W7: one scheme, with the reason, amount (marked when unverified) and the death-benefit nominee. */
@Composable
fun SchemeDetailScreen(code: String, onBack: () -> Unit, onStartClaim: () -> Unit, onRenewal: () -> Unit, onNominee: () -> Unit) {
    val app = LocalWorkerApp.current
    val load = rememberLoad(code) { app.core.api.mySchemes().value.firstOrNull { it.schemeCode == code } }
    val chip = (load.state as? Load.Ready<SchemeChip?>)?.value
    val home = chip?.let { SchemeChips.forHome(listOf(it)).first() }
    val label = home?.let { chipLabel(it) }
    val amountInr = chip?.amountInr
    val amount = when {
        chip == null || amountInr == null || chip.benefitType == "in-kind" -> null       // a thing or a course, not money
        chip.amountIsPlaceholder || chip.needsVerification -> stringResource(R.string.w_amount_placeholder)
        else -> stringResource(R.string.w_amount, "%,d".format(amountInr))
    }
    val nomineeLines = chip?.nomineeDisplay?.map { stringResource(R.string.w_nominee_for, it.name, it.sharePercent.toBigDecimal().stripTrailingZeros().toPlainString()) }.orEmpty()
    // "you can ask for this" is not true of the family's money
    val why = chip?.takeIf { !(it.state == "active" && SchemeChips.isForFamily(it.schemeCode)) }?.let { reason(it) }?.takeIf { it.isNotBlank() }
    val condition = benefitCondition(code)
    val listen = listOfNotNull(label?.word, condition, why, amount).plus(nomineeLines).joinToString(". ")
    WScreen(benefitName(code, chip?.name), listen, onBack = onBack, schemeCode = code) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> if (chip != null && home != null && label != null) {
                Picture(benefitPicture(chip.schemeCode), size = 112.dp)
                StateChip(label.glyph, label.word)
                condition?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                why?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                CheckingNotice()
                amount?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                nomineeLines.forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
                if (SchemeChips.canAsk(chip)) BigButton(stringResource(R.string.w_start_claim), onStartClaim)
                if (home.kind == ChipKind.FAMILY) BigButton(stringResource(R.string.w_nominee_title), onNominee, icon = Icons.Filled.Person)
                if (home.kind == ChipKind.RENEWAL_DUE) BigButton(stringResource(R.string.w_see_renewal), onRenewal)
            } else {
                ErrorPanel(stringResource(support.ankita.core.R.string.core_err_not_found), null)
            }
        }
    }
}

/** A picture and a line; the whole row is the button. */
@Composable
fun PictureRow(picture: Int, text: String, number: String? = null, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)) {
        Row(Modifier.padding(16.dp).heightIn(min = Tokens.BigTouch), verticalAlignment = Alignment.CenterVertically) {
            Picture(picture)
            Column(Modifier.padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text, style = MaterialTheme.typography.titleMedium)
                number?.let { Text(it, style = MaterialTheme.typography.headlineSmall, color = Tokens.Brick) }
            }
        }
    }
}

/** W18: spoken question, understood on the phone; routes to the screen that answers it. */
@Composable
fun AskScreen(onBack: () -> Unit, onNavigate: (String) -> Unit) {
    val app = LocalWorkerApp.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var heard by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var listening by remember { mutableStateOf(false) }
    val notUnderstood = stringResource(R.string.w_ask_not_understood)
    val noMic = stringResource(R.string.w_ask_no_mic)

    fun ask() {
        listening = true
        message = null
        scope.launch {
            try {
                val lang = app.core.settings.language ?: "en"
                val text = app.listener.listenOnce(lang)
                heard = text
                val intent = if (text == null) VoiceIntent.UNKNOWN else VoiceIntents.match(text)
                val route = when (intent) {
                    VoiceIntent.SCHOLARSHIP -> runCatching {
                        app.core.api.mySchemes().value.firstOrNull { it.schemeCode.contains("scholar", ignoreCase = true) }
                    }.getOrNull()?.let { Routes.scheme(it.schemeCode) } ?: Routes.HOME
                    VoiceIntent.MY_SCHEMES -> Routes.HOME
                    VoiceIntent.CLAIM_STATUS -> Routes.CLAIMS
                    VoiceIntent.RENEWAL -> Routes.RENEWAL
                    VoiceIntent.NOMINEE -> Routes.NOMINEE
                    VoiceIntent.CALL_NGO -> Routes.HELP
                    VoiceIntent.UNKNOWN -> null
                }
                if (route != null) onNavigate(route) else message = notUnderstood
            } finally {
                listening = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) ask() else message = noMic
    }
    WScreen(stringResource(R.string.w_ask_title), stringResource(R.string.w_ask_hint), onBack = onBack) {
        Text(stringResource(R.string.w_ask_hint), style = MaterialTheme.typography.bodyLarge)
        BigButton(stringResource(R.string.w_ask_speak), icon = Icons.Filled.Call, enabled = !listening, onClick = {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) ask()
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        })
        // the same questions to touch, for a phone that cannot hear this language and for those who would rather not speak
        PictureRow(Pictures.pic_benefits, stringResource(R.string.w_q_benefits)) { onNavigate(Routes.HOME) }
        PictureRow(Pictures.pic_form, stringResource(R.string.w_q_claim)) { onNavigate(Routes.CLAIMS) }
        PictureRow(Pictures.pic_renew, stringResource(R.string.w_q_renew)) { onNavigate(Routes.RENEWAL) }
        PictureRow(Pictures.pic_nominee, stringResource(R.string.w_q_nominee)) { onNavigate(Routes.NOMINEE) }
        PictureRow(Pictures.pic_help, stringResource(R.string.w_q_help)) { onNavigate(Routes.HELP) }
        heard?.let { Text(stringResource(R.string.w_ask_heard, it), style = MaterialTheme.typography.bodyLarge) }
        message?.let { Text("⚠ $it", style = MaterialTheme.typography.bodyLarge) }
    }
}
