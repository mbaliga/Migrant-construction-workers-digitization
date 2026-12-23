package support.ankita.field

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.fragment.app.FragmentActivity
import support.ankita.core.Settings
import support.ankita.core.ui.AnkitaTheme
import support.ankita.core.ui.BetaFrame
import support.ankita.core.ui.LocaleWrap
import support.ankita.core.ui.appBars

/** FragmentActivity (not plain ComponentActivity) because BiometricPrompt needs one. */
class MainActivity : FragmentActivity() {
    /** Employee code from an invite link https://ankita.support/join?e=<code>, consumed by the Join screen. */
    private val inviteEmployeeCode = mutableStateOf<String?>(null)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleWrap.wrap(newBase, Settings(newBase).language))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appBars(BuildConfig.BETA)
        readInvite(intent)
        val app = application as FieldApp
        setContent {
            AnkitaTheme {
                BetaFrame(BuildConfig.BETA) { FieldRoot(app = app, invite = inviteEmployeeCode, onLanguageChanged = { recreate() }) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readInvite(intent)
    }

    private fun readInvite(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.host == "ankita.support" && data.path?.startsWith("/join") == true) {
            val code = data.getQueryParameter("e")?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,32}")) }
            if (code != null) inviteEmployeeCode.value = code
        }
    }
}
