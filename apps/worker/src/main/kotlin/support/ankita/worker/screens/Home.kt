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
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.Dates
import support.ankita.core.ui.ErrorPanel
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.Load
import support.ankita.core.ui.Loading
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
    ChipKind.UNLOCKS_ON -> ChipLabel(StateGlyph.EMPTY, stringResource(R.string.w_chip_unlocks, Dates.day(c.date)))
    ChipKind.CLAIM_IN_PROGRESS -> ChipLabel(StateGlyph.HALF, stringResource(R.string.w_chip_claim))
    ChipKind.RENEWAL_DUE -> ChipLabel(StateGlyph.ALERT, stringResource(R.string.w_chip_renewal))
    ChipKind.CLAIMED -> ChipLabel(StateGlyph.FULL, stringResource(R.string.w_chip_claimed))
    ChipKind.NOT_ELIGIBLE -> ChipLabel(StateGlyph.EMPTY, stringResource(R.string.w_chip_not_eligible))
    ChipKind.UNKNOWN -> ChipLabel(StateGlyph.EMPTY, stringResource(R.string.w_chip_unknown))
}

/** Icon-first: one picture per kind of benefit. */
fun benefitIcon(c: SchemeChip): ImageVector = when (c.benefitType) {
    "education", "scholarship" -> Icons.Filled.Star
    "death", "accident", "funeral" -> Icons.Filled.Favorite
    "maternity", "marriage" -> Icons.Filled.Face
    "medical", "health" -> Icons.Filled.Info
    else -> if (c.renewalDue) Icons.Filled.Warning else Icons.Filled.DateRange
}

/** W6: home, my schemes. Works offline from the last saved list (shown as such). */
@Composable
fun HomeScreen(onScheme: (String) -> Unit, onAsk: () -> Unit, onRenewal: () -> Unit) {
    val app = LocalWorkerApp.current
    val load = rememberLoad(app) { app.core.api.mySchemes() }
    val state = load.state
    val chips = (state as? Load.Ready<Fetched<List<SchemeChip>>>)?.value?.value?.let(SchemeChips::forHome).orEmpty()
    val labels = chips.map { chipLabel(it) }
    val listen = stringResource(R.string.w_listen_home, chips.size) + " " +
        chips.zip(labels).joinToString(" ") { (c, l) -> "${c.chip.name}: ${l.word}." }
    WScreen(stringResource(R.string.w_home_title), listen, onBack = null) {
        when (state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(state.error)), load.reload)
            is Load.Ready -> {
                SyncLine(stale = state.value.isStale, queued = 0)
                if (chips.isEmpty()) Text(stringResource(R.string.w_home_empty), style = MaterialTheme.typography.bodyLarge)
                chips.zip(labels).forEach { (c, label) ->
                    Card(Modifier.fillMaxWidth().clickable { onScheme(c.chip.schemeCode) }) {
                        Row(Modifier.padding(16.dp).heightIn(min = Tokens.BigTouch), verticalAlignment = Alignment.CenterVertically) {
                            Icon(benefitIcon(c.chip), contentDescription = null, modifier = Modifier.size(40.dp))
                            Column(Modifier.padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(c.chip.name, style = MaterialTheme.typography.titleMedium)
                                StateChip(label.glyph, label.word)
                            }
                        }
                    }
                }
                if (chips.any { it.kind == ChipKind.RENEWAL_DUE }) QuietButton(stringResource(R.string.w_see_renewal), onRenewal, icon = Icons.Filled.Warning)
                QuietButton(stringResource(support.ankita.core.R.string.core_retry), load.reload, icon = Icons.Filled.Refresh)
            }
        }
        BigButton(stringResource(R.string.w_ask), onAsk, icon = Icons.Filled.Call, accent = true)
    }
}

/** W7: one scheme, with the reason, amount (marked when unverified) and the death-benefit nominee. */
@Composable
fun SchemeDetailScreen(code: String, onBack: () -> Unit, onStartClaim: () -> Unit, onRenewal: () -> Unit) {
    val app = LocalWorkerApp.current
    val load = rememberLoad(code) { app.core.api.mySchemes().value.firstOrNull { it.schemeCode == code } }
    val chip = (load.state as? Load.Ready<SchemeChip?>)?.value
    val home = chip?.let { SchemeChips.forHome(listOf(it)).first() }
    val label = home?.let { chipLabel(it) }
    val amountInr = chip?.amountInr
    val amount = when {
        chip == null || amountInr == null -> null
        chip.amountIsPlaceholder || chip.needsVerification -> stringResource(R.string.w_amount_placeholder)
        else -> stringResource(R.string.w_amount, "%,d".format(amountInr))
    }
    val nomineeLines = chip?.nomineeDisplay?.map { stringResource(R.string.w_nominee_for, it.name, it.sharePercent.toBigDecimal().stripTrailingZeros().toPlainString()) }.orEmpty()
    val listen = listOfNotNull(label?.word, chip?.reason, amount).plus(nomineeLines).joinToString(". ")
    WScreen(chip?.name ?: "", listen, onBack = onBack, schemeCode = code) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> if (chip != null && home != null && label != null) {
                Icon(benefitIcon(chip), contentDescription = null, modifier = Modifier.size(56.dp))
                StateChip(label.glyph, label.word)
                if (chip.reason.isNotBlank()) Text(chip.reason, style = MaterialTheme.typography.bodyLarge)
                amount?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                nomineeLines.forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
                if (home.kind == ChipKind.ACTIVE) BigButton(stringResource(R.string.w_start_claim), onStartClaim, accent = true)
                if (home.kind == ChipKind.RENEWAL_DUE) BigButton(stringResource(R.string.w_see_renewal), onRenewal, accent = true)
            } else {
                ErrorPanel(stringResource(support.ankita.core.R.string.core_err_not_found), null)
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
                        app.core.api.mySchemes().value.firstOrNull { it.benefitType == "education" || it.schemeCode.contains("scholar") }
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
        BigButton(stringResource(R.string.w_ask_speak), icon = Icons.Filled.Call, accent = true, enabled = !listening, onClick = {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) ask()
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        })
        heard?.let { Text(stringResource(R.string.w_ask_heard, it), style = MaterialTheme.typography.bodyLarge) }
        message?.let { Text("⚠ $it", style = MaterialTheme.typography.bodyLarge) }
    }
}
