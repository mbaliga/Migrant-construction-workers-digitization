package support.ankita.core.ui

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import support.ankita.core.R

/** Draws behind the status bar: light signs on the deep strip, dark ones where the beta notice sits on marigold. Never follows the phone's dark setting. */
fun ComponentActivity.appBars(beta: Boolean) = enableEdgeToEdge(
    statusBarStyle = if (beta) SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT) else SystemBarStyle.dark(Color.TRANSPARENT),
    navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Tokens.Deep.toArgb()),
)

/** Beta builds keep a notice above every screen: the beta server holds sample data only, so nobody's real details may be typed in. */
@Composable
fun BetaFrame(beta: Boolean, content: @Composable () -> Unit) {
    if (!beta) {
        content()
        return
    }
    Column(Modifier.fillMaxSize()) {
        Surface(color = Tokens.Marigold, contentColor = Tokens.Ink) {
            Text(
                stringResource(R.string.core_beta_notice),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
        Box(Modifier.fillMaxWidth().weight(1f).consumeWindowInsets(WindowInsets.statusBars)) { content() }
    }
}
