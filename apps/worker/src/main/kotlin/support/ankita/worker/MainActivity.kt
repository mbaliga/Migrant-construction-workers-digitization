package support.ankita.worker

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import support.ankita.core.Settings
import support.ankita.core.ui.AnkitaTheme
import support.ankita.core.ui.BetaFrame
import support.ankita.core.ui.LocaleWrap
import support.ankita.core.ui.appBars

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleWrap.wrap(newBase, Settings(newBase).language))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appBars(BuildConfig.BETA)
        val app = application as WorkerApp
        setContent {
            AnkitaTheme {
                BetaFrame(BuildConfig.BETA) { WorkerRoot(app = app, onLanguageChanged = { recreate() }) }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        (application as WorkerApp).speaker.stop()
    }
}
