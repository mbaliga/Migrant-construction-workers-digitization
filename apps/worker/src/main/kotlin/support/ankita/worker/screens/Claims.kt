package support.ankita.worker.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Card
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
import support.ankita.api.http.Fetched
import support.ankita.api.model.ClaimCreateRequest
import support.ankita.api.model.ClaimPage
import support.ankita.api.model.ClaimView
import support.ankita.api.model.SchemeChip
import support.ankita.api.schemes.ChipKind
import support.ankita.api.schemes.SchemeChips
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.Dates
import support.ankita.core.ui.ErrorPanel
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.FullSheetConfirm
import support.ankita.core.ui.Load
import support.ankita.core.ui.Loading
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.core.ui.SyncLine
import support.ankita.core.ui.rememberLoad
import support.ankita.worker.R
import support.ankita.worker.ui.LocalWorkerApp
import support.ankita.worker.ui.WScreen

@Composable
fun claimStatusWord(status: String): String = stringResource(
    when (status) {
        "draft" -> R.string.w_claim_status_draft
        "filed" -> R.string.w_claim_status_filed
        "under_review" -> R.string.w_claim_status_under_review
        "paid" -> R.string.w_claim_status_paid
        "rejected" -> R.string.w_claim_status_rejected
        else -> R.string.w_chip_unknown
    },
)

fun claimGlyph(status: String): StateGlyph = when (status) {
    "paid" -> StateGlyph.FULL
    "rejected" -> StateGlyph.ALERT
    "draft" -> StateGlyph.EMPTY
    else -> StateGlyph.HALF
}

/** W12: my claims. */
@Composable
fun ClaimsScreen(onClaim: (String) -> Unit, onStart: () -> Unit) {
    val app = LocalWorkerApp.current
    val load = rememberLoad(app) { app.core.api.claims(app.workerId) }
    val page = (load.state as? Load.Ready<Fetched<ClaimPage>>)?.value
    val claims = page?.value?.items.orEmpty()
    val words = claims.map { claimStatusWord(it.status) }
    val listen = if (claims.isEmpty()) stringResource(R.string.w_claims_none) else claims.zip(words).joinToString(". ") { (c, w) -> "${c.schemeCode}: $w" }
    WScreen(stringResource(R.string.w_claims_title), listen, onBack = null) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> {
                SyncLine(stale = s.value.isStale, queued = 0)
                if (claims.isEmpty()) Text(stringResource(R.string.w_claims_none), style = MaterialTheme.typography.bodyLarge)
                claims.zip(words).forEach { (c, w) ->
                    Card(Modifier.fillMaxWidth().clickable { onClaim(c.id) }) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(c.schemeCode, style = MaterialTheme.typography.titleMedium)
                            StateChip(claimGlyph(c.status), w)
                        }
                    }
                }
            }
        }
        BigButton(stringResource(R.string.w_start_claim), onStart, icon = Icons.Filled.Add, accent = true)
    }
}

/** W12 detail. Follow-ups are staff-only, so the worker sees status, dates and the board reference. */
@Composable
fun ClaimDetailScreen(id: String, onBack: () -> Unit) {
    val app = LocalWorkerApp.current
    val load = rememberLoad(id) { app.core.api.claim(id) }
    val c = (load.state as? Load.Ready<ClaimView>)?.value
    val word = c?.let { claimStatusWord(it.status) }
    val lines = c?.let {
        listOfNotNull(
            word,
            it.filedOn?.let { d -> stringResource(R.string.w_claim_filed_on, Dates.day(d)) },
            it.boardRefNo?.let { r -> stringResource(R.string.w_claim_ref, r) },
        )
    }.orEmpty()
    WScreen(c?.schemeCode ?: stringResource(R.string.w_claim_title), lines.joinToString(". "), onBack = onBack) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> {
                StateChip(claimGlyph(s.value.status), word.orEmpty())
                lines.drop(1).forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}

/** W13: start a claim for an active scheme; the server re-checks eligibility (422 scheme_not_active). */
@Composable
fun ClaimStartScreen(code: String?, onBack: () -> Unit, onStarted: (String) -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val load = rememberLoad(app) { SchemeChips.forHome(app.core.api.mySchemes().value).filter { it.kind == ChipKind.ACTIVE }.map { it.chip } }
    var picked by remember { mutableStateOf<SchemeChip?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val active = (load.state as? Load.Ready<List<SchemeChip>>)?.value.orEmpty()
    val chosen = picked ?: active.firstOrNull { it.schemeCode == code }.takeIf { code != null && picked == null && message == null }
    if (chosen != null) {
        FullSheetConfirm(stringResource(R.string.w_claim_start_confirm, chosen.name), stringResource(R.string.w_start_claim), onConfirm = {
            scope.launch {
                try {
                    val claim = app.core.api.createClaim(ClaimCreateRequest(workerId = app.workerId ?: return@launch, schemeCode = chosen.schemeCode))
                    onStarted(claim.id)
                } catch (e: Exception) {
                    message = context.getString(ErrorText.of(e))
                    picked = null
                }
            }
        }, onBack = {
            picked = null
            if (code != null) onBack()
        })
        return
    }
    val names = active.joinToString(", ") { it.name }
    WScreen(stringResource(R.string.w_claim_start_title), stringResource(R.string.w_claim_start_pick) + " " + names, onBack = onBack) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> {
                if (active.isEmpty()) Text(stringResource(R.string.w_claim_start_none), style = MaterialTheme.typography.bodyLarge)
                else Text(stringResource(R.string.w_claim_start_pick), style = MaterialTheme.typography.titleMedium)
                active.forEach { chip -> QuietButton(chip.name, { picked = chip }) }
            }
        }
        message?.let { Text("⚠ $it", style = MaterialTheme.typography.bodyLarge) }
    }
}
