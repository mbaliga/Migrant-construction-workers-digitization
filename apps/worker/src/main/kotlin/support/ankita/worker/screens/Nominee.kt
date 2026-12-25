package support.ankita.worker.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.bocw.shared.enums.Relation
import org.bocw.shared.validation.Percent2
import support.ankita.api.http.Fetched
import support.ankita.api.model.DependantView
import support.ankita.api.model.NomineesResponse
import support.ankita.api.validation.FormRules
import support.ankita.api.validation.NomineeDraft
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.ErrorPanel
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.InputField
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

private data class NomineeData(val nominees: Fetched<NomineesResponse>, val dependants: List<DependantView>)

private class NomineeRow(name: String, relation: String?, share: String, age: String, guardian: String) {
    var name by mutableStateOf(name)
    var relation by mutableStateOf(relation)
    var share by mutableStateOf(share)
    var age by mutableStateOf(age)
    var guardian by mutableStateOf(guardian)
    fun draft() = NomineeDraft(name, relation, share, age.toIntOrNull(), guardian.ifBlank { null })
}

/**
 * W10: nominee view and update. Shares must total exactly 100: checked on the phone with the shared-model rules
 * (identical to the server), then sent as a replace-all PUT with the set version. A stale version is a 409 that the
 * server turns into an office review item; nothing is overwritten silently.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NomineeScreen(onBack: () -> Unit) {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val load = rememberLoad(app) {
        val id = app.workerId ?: error("not signed in")
        NomineeData(app.core.api.nominees(id), runCatching { app.core.api.dependants(id).value }.getOrDefault(emptyList()))
    }
    var editing by remember { mutableStateOf(false) }
    val rows = remember { mutableStateListOf<NomineeRow>() }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }
    var warnings by remember { mutableStateOf<List<String>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val data = (load.state as? Load.Ready<NomineeData>)?.value
    val current = data?.nominees?.value?.nominees.orEmpty()
    val relWords = current.map { relationWord(it.relation) }
    val listen = if (current.isEmpty()) stringResource(R.string.w_nominee_none)
    else current.zip(relWords).joinToString(". ") { (n, r) -> "${n.fullName}, $r, ${fmtShare(n.sharePercent)} %" }
    val codeText = mapOf(
        "nominee.shares_sum" to stringResource(R.string.w_err_shares_sum),
        "nominee.shares_missing" to stringResource(R.string.w_err_shares_sum),
        "nominee.share_range" to stringResource(R.string.w_err_shares_sum),
        "nominee.share_format" to stringResource(R.string.w_err_share_format),
        "nominee.name_required" to stringResource(R.string.w_err_name),
        "nominee.relation_required" to stringResource(R.string.w_err_relation),
        "nominee.guardian_required" to stringResource(R.string.w_err_guardian),
        "nominee.not_spouse" to stringResource(R.string.w_warn_spouse),
    )
    val generic = stringResource(support.ankita.core.R.string.core_err_validation)
    val saved = stringResource(R.string.w_saved)

    WScreen(stringResource(R.string.w_nominee_title), listen, onBack = onBack) {
        when (val s = load.state) {
            is Load.Loading -> Loading(Modifier.heightIn(min = 200.dp))
            is Load.Failed -> ErrorPanel(stringResource(ErrorText.of(s.error)), load.reload)
            is Load.Ready -> if (!editing) {
                SyncLine(stale = s.value.nominees.isStale, queued = 0)
                if (current.isEmpty()) Text(stringResource(R.string.w_nominee_none), style = MaterialTheme.typography.bodyLarge)
                current.zip(relWords).forEach { (n, r) ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(n.fullName, style = MaterialTheme.typography.titleMedium)
                            Text("$r · ${fmtShare(n.sharePercent)}%")
                            n.guardianName?.let { Text("${stringResource(R.string.w_guardian)}: $it") }
                        }
                    }
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                BigButton(stringResource(R.string.w_edit), icon = Icons.Filled.Edit, enabled = !s.value.nominees.isStale, onClick = {
                    rows.clear()
                    current.forEach { rows += NomineeRow(it.fullName, it.relation, fmtShare(it.sharePercent), it.age?.toString().orEmpty(), it.guardianName.orEmpty()) }
                    if (rows.isEmpty()) rows += NomineeRow("", null, "100", "", "")
                    errors = emptyList()
                    warnings = emptyList()
                    message = null
                    editing = true
                })
            } else {
                rows.forEachIndexed { i, row ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            InputField(row.name, { row.name = it }, stringResource(R.string.w_name))
                            Text(stringResource(R.string.w_relation), style = MaterialTheme.typography.bodyMedium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Relation.entries.forEach { rel ->
                                    FilterChip(
                                        selected = FormRules.relationOf(row.relation) == rel,
                                        onClick = { row.relation = rel.code },
                                        label = { Text(relationWord(rel.code)) },
                                    )
                                }
                            }
                            InputField(row.share, { row.share = it.take(6) }, stringResource(R.string.w_share), keyboard = KeyboardType.Decimal)
                            InputField(row.age, { row.age = it.filter(Char::isDigit).take(3) }, stringResource(R.string.w_age), keyboard = KeyboardType.Number)
                            InputField(row.guardian, { row.guardian = it }, stringResource(R.string.w_guardian))
                            if (rows.size > 1) QuietButton(stringResource(R.string.w_remove), { rows.removeAt(i) }, icon = Icons.Filled.Delete)
                        }
                    }
                }
                val total = rows.sumOf { (Percent2.parse(it.share)?.hundredths ?: 0).toLong() }
                StateChip(
                    if (total == 10000L) StateGlyph.FULL else StateGlyph.ALERT,
                    stringResource(R.string.w_shares_total, Percent2(total.toInt()).toString().removeSuffix(".00")),
                )
                QuietButton(stringResource(R.string.w_add_person), { rows += NomineeRow("", null, "", "", "") }, icon = Icons.Filled.Add)
                errors.forEach { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
                warnings.forEach { Text("◐ $it", style = MaterialTheme.typography.bodyMedium) }
                BigButton(stringResource(R.string.w_save), icon = Icons.Filled.Check, enabled = !busy, onClick = {
                    val drafts = rows.map { it.draft() }
                    val result = FormRules.nominees(drafts, s.value.dependants.map { it.relation })
                    errors = result.errors.map { codeText[it.code] ?: generic }.distinct()
                    warnings = result.warnings.map { codeText[it.code] ?: it.code }.distinct()
                    if (!result.ok) return@BigButton
                    val workerId = app.workerId ?: return@BigButton
                    busy = true
                    scope.launch {
                        try {
                            app.core.api.replaceNominees(workerId, s.value.nominees.value.version, FormRules.toRequests(drafts))
                            editing = false
                            message = saved
                            load.reload()
                        } catch (e: Exception) {
                            errors = listOf(context.getString(ErrorText.of(e)))
                            if ((e as? support.ankita.api.http.ApiException)?.isConflict == true) {
                                message = errors.first()
                                editing = false
                                load.reload()
                            }
                        } finally {
                            busy = false
                        }
                    }
                })
                QuietButton(stringResource(support.ankita.core.R.string.core_take_me_back), { editing = false })
            }
        }
    }
}

private fun fmtShare(d: Double): String = d.toBigDecimal().stripTrailingZeros().toPlainString()
