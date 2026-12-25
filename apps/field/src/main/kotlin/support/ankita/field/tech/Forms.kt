package support.ankita.field.tech

import androidx.annotation.StringRes
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import support.ankita.api.sync.OutItem
import support.ankita.core.ui.Dates
import support.ankita.core.ui.ErrorText
import support.ankita.core.ui.Load
import support.ankita.core.ui.QuietButton
import support.ankita.core.ui.StateChip
import support.ankita.core.ui.StateGlyph
import support.ankita.core.ui.rememberLoad
import support.ankita.field.R
import support.ankita.field.ui.FScreen
import support.ankita.field.ui.LocalFieldApp

/** The server's codes in words, for things it did not take or could not finish. */
object OutWords {
    @StringRes
    fun reason(code: String?): Int? = when (code) {
        null -> null
        "duplicate_phone" -> R.string.f_why_phone
        "maybe_listed" -> R.string.f_why_listed
        "other_district" -> R.string.f_why_elsewhere
        "said_before" -> R.string.f_why_before
        "old_mobile" -> R.string.f_why_old_mobile
        "consent_missing" -> R.string.f_why_consent
        "validation_failed" -> R.string.f_why_value
        "person_differs" -> R.string.f_why_differs
        "consent_withdrawn" -> R.string.f_why_withdrawn
        "version_conflict" -> R.string.f_why_changed
        "invalid_signature", "payload_hash_invalid", "device_not_owned", "device_mismatch", "device_revoked", "tech_mismatch" -> R.string.f_why_phone_key
        "shift_already_open" -> R.string.f_why_open
        "no_open_shift" -> R.string.f_why_no_open
        "site_not_assigned", "site_mismatch", "no_region_assigned" -> R.string.f_why_site
        "timestamp_before_check_in", "replay_detected" -> R.string.f_why_time
        else -> R.string.f_why_other
    }

    @StringRes
    fun reason(item: OutItem): Int = reason(item.refused) ?: R.string.f_why_other
}

/** Check-ins, check-outs and corrections the server did not take. They hold nothing up; the tech reads them and takes them off the list. */
@Composable
fun Refused(items: List<OutItem>, onSeen: (String) -> Unit) {
    if (items.isEmpty()) return
    HorizontalDivider()
    Text(stringResource(R.string.f_refused_title), style = MaterialTheme.typography.titleMedium)
    items.forEach { item ->
        val what = when (item.kind) {
            OutItem.CHECK_IN -> stringResource(R.string.f_check_in)
            OutItem.CHECK_OUT -> stringResource(R.string.f_check_out)
            else -> item.label.orEmpty()
        }
        StateChip(StateGlyph.ALERT, what + ", " + Dates.dateTime(item.createdAt))
        Text(stringResource(OutWords.reason(item)), style = MaterialTheme.typography.bodyLarge)
        QuietButton(stringResource(R.string.f_refused_seen), { onSeen(item.id) })
    }
}

/** Forms of this tech that are nobody's record yet: waiting for signal, refused, or on the server with something to put right. */
@Composable
fun FormsScreen(onBack: () -> Unit, onCorrect: (FormSource) -> Unit, onOpen: (String) -> Unit) {
    val app = LocalFieldApp.current
    var mine by remember { mutableStateOf(app.outbox.all().filter { it.kind == OutItem.FORM }) }
    var sure by remember { mutableStateOf<String?>(null) }
    val load = rememberLoad(app) { app.core.api.openBundles().items to app.core.api.formsToSend() }
    FScreen(stringResource(R.string.f_forms_title), onBack = onBack) {
        mine.forEach { item ->
            Text(item.label ?: Dates.dateTime(item.createdAt), style = MaterialTheme.typography.titleMedium)
            Text(Dates.dateTime(item.createdAt), style = MaterialTheme.typography.bodyMedium)
            if (item.refused == null) {
                StateChip(StateGlyph.HALF, stringResource(R.string.f_bundle_queued))
            } else {
                StateChip(StateGlyph.ALERT, stringResource(OutWords.reason(item)))
                QuietButton(stringResource(R.string.f_form_again), { onCorrect(FormSource.OnPhone(item.id)) })
                QuietButton(stringResource(if (sure == item.id) R.string.f_form_remove_sure else R.string.f_form_remove), {
                    if (sure == item.id) {
                        app.outbox.remove(item.id)
                        mine = app.outbox.all().filter { it.kind == OutItem.FORM }
                    } else {
                        sure = item.id
                    }
                })
            }
            HorizontalDivider()
        }
        when (val s = load.state) {
            Load.Loading -> Text("…")
            is Load.Failed -> Text("⚠ " + stringResource(ErrorText.of(s.error)), color = MaterialTheme.colorScheme.error)
            is Load.Ready -> {
                val (open, toSend) = s.value
                if (open.isEmpty() && toSend.items.isEmpty() && mine.isEmpty()) Text(stringResource(R.string.f_forms_none), style = MaterialTheme.typography.bodyLarge)
                open.forEach { b ->
                    Text(stringResource(R.string.f_form_of, Dates.dateTime(b.capturedAt)), style = MaterialTheme.typography.titleMedium)
                    StateChip(StateGlyph.ALERT, stringResource(OutWords.reason(b.recordProblem) ?: R.string.f_why_office))
                    QuietButton(stringResource(R.string.f_form_open), { onCorrect(FormSource.OnServer(b.id, b.recordProblem)) })
                    HorizontalDivider()
                }
                if (toSend.items.isNotEmpty()) {
                    Text(stringResource(R.string.f_to_send), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.f_to_send_note), style = MaterialTheme.typography.bodyLarge)
                }
                toSend.items.forEach { w -> QuietButton(listOfNotNull(w.displayName, w.district).joinToString(" · "), { onOpen(w.workerId) }) }
                if (toSend.hasMore) Text(stringResource(R.string.f_to_send_more), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
