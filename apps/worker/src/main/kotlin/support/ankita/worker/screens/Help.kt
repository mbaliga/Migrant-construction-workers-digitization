package support.ankita.worker.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import support.ankita.core.R.drawable as Pictures
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.QuietButton
import support.ankita.worker.R
import support.ankita.worker.ui.WScreen

/** The board's numbers and the helplines, as on ankita.support and in the iPhone app. Ankita's own are in res/values/config.xml. */
private object Numbers {
    val boardOffice = listOf("040 2344 7738", "040 2344 7739")
    const val BOARD_FREE = "1800 3070 8787"
    const val EMERGENCY = "112"
    const val WOMEN = "181"
    const val CHEATED = "1930"
}

/** W16: people to talk to. Works without signal: every button is a plain call, and the phone's dialler asks before it rings. A number we do not have yet is said, not invented. */
@Composable
fun HelpScreen() {
    val context = LocalContext.current
    val phone = stringResource(R.string.cfg_ngo_phone)
    val whatsapp = stringResource(R.string.cfg_ngo_whatsapp)
    val officer = stringResource(R.string.cfg_grievance_name)
    val officerPhone = stringResource(R.string.cfg_grievance_phone)
    val soon = stringResource(R.string.w_help_soon)
    val office = stringResource(R.string.w_help_office)
    val lines = listOf(
        R.string.app_name, if (phone.isEmpty()) R.string.w_help_soon else R.string.w_help_call, R.string.w_help_board, R.string.w_help_board_p, R.string.w_help_office, R.string.w_help_free,
        R.string.w_help_112, R.string.w_help_181, R.string.w_help_1930, R.string.w_help_cheat, R.string.w_help_complaint, if (officerPhone.isEmpty()) R.string.w_help_complaint_soon else R.string.w_help_call,
    ).map { stringResource(it) }
    fun call(number: String) = open(context, Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + number.replace(" ", ""))))
    WScreen(stringResource(R.string.w_help_title), lines.joinToString(". "), onBack = null) {
        PictureRow(Pictures.pic_accident, stringResource(R.string.w_help_112), Numbers.EMERGENCY) { call(Numbers.EMERGENCY) }
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge)
        if (phone.isEmpty()) Text(soon, style = MaterialTheme.typography.bodyLarge) else BigButton(stringResource(R.string.w_help_call), { call(phone) }, icon = Icons.Filled.Call)
        if (whatsapp.isNotEmpty()) {
            QuietButton(stringResource(R.string.w_help_whatsapp), { open(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$whatsapp"))) }, icon = Icons.AutoMirrored.Filled.Send)
        }
        HorizontalDivider()
        Text(stringResource(R.string.w_help_board), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.w_help_board_p), style = MaterialTheme.typography.bodyLarge)
        Numbers.boardOffice.forEach { n -> QuietButton("$office: \u2066$n\u2069", { call(n) }, icon = Icons.Filled.Call) }
        QuietButton(stringResource(R.string.w_help_free) + ": \u2066${Numbers.BOARD_FREE}\u2069", { call(Numbers.BOARD_FREE) }, icon = Icons.Filled.Call)
        HorizontalDivider()
        PictureRow(Pictures.pic_woman, stringResource(R.string.w_help_181), Numbers.WOMEN) { call(Numbers.WOMEN) }
        PictureRow(Pictures.pic_cheat, stringResource(R.string.w_help_1930), Numbers.CHEATED) { call(Numbers.CHEATED) }
        Text(stringResource(R.string.w_help_cheat), style = MaterialTheme.typography.titleMedium)
        HorizontalDivider()
        Text(stringResource(R.string.w_help_complaint), style = MaterialTheme.typography.titleLarge)
        if (officerPhone.isEmpty()) {
            Text(stringResource(R.string.w_help_complaint_soon), style = MaterialTheme.typography.bodyLarge)
        } else {
            Text(officer, style = MaterialTheme.typography.bodyLarge)
            QuietButton(stringResource(R.string.w_help_call), { call(officerPhone) }, icon = Icons.Filled.Call)
        }
        CheckingNotice()
        Text(stringResource(R.string.w_notgov), style = MaterialTheme.typography.bodyMedium)
    }
}

private fun open(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        // No dialler or WhatsApp on this phone: nothing to open.
    }
}
