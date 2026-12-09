package support.ankita.worker.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import support.ankita.core.ui.BigButton
import support.ankita.core.ui.QuietButton
import support.ankita.worker.R
import support.ankita.worker.ui.WScreen

/** W16: call or WhatsApp the NGO, and the grievance officer (DPDP). Fully offline: plain intents, no API. */
@Composable
fun HelpScreen() {
    val context = LocalContext.current
    val ngoPhone = stringResource(R.string.cfg_ngo_phone)
    val ngoWhatsapp = stringResource(R.string.cfg_ngo_whatsapp)
    val gName = stringResource(R.string.cfg_grievance_name)
    val gPhone = stringResource(R.string.cfg_grievance_phone)
    val gEmail = stringResource(R.string.cfg_grievance_email)
    WScreen(stringResource(R.string.w_help_title), stringResource(R.string.w_help_listen), onBack = null) {
        BigButton(stringResource(R.string.w_help_call), { open(context, Intent(Intent.ACTION_DIAL, Uri.parse("tel:$ngoPhone"))) }, icon = Icons.Filled.Call, accent = true)
        BigButton(stringResource(R.string.w_help_whatsapp), { open(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$ngoWhatsapp"))) }, icon = Icons.AutoMirrored.Filled.Send)
        Text(stringResource(R.string.w_help_grievance), style = MaterialTheme.typography.titleMedium)
        Text(gName, style = MaterialTheme.typography.bodyLarge)
        QuietButton(stringResource(R.string.w_help_grievance_call), { open(context, Intent(Intent.ACTION_DIAL, Uri.parse("tel:$gPhone"))) }, icon = Icons.Filled.Call)
        QuietButton(stringResource(R.string.w_help_grievance_email), { open(context, Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$gEmail"))) }, icon = Icons.Filled.Email)
    }
}

private fun open(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        // No dialler / WhatsApp / mail app: nothing to open.
    }
}
