package support.ankita.worker.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import support.ankita.core.speech.Speaker
import support.ankita.core.ui.ListenButton
import support.ankita.core.ui.Picture
import support.ankita.core.ui.ScreenScaffoldTop
import support.ankita.core.ui.ScreenTitle
import support.ankita.core.ui.Tokens
import support.ankita.worker.R
import support.ankita.worker.WorkerApp

val LocalWorkerApp = staticCompositionLocalOf<WorkerApp> { error("WorkerApp not provided") }

/**
 * Listen (W17): on-device speech first; when the phone has no voice for the language, the server's pre-rendered
 * clips for the scheme (`/v1/me/schemes/{code}/listen`); otherwise a short notice.
 */
class ListenController(private val app: WorkerApp, private val scope: CoroutineScope, private val onUnavailable: () -> Unit) {
    var speaking by mutableStateOf(false)
        private set
    private var job: Job? = null

    fun toggle(text: String, schemeCode: String?) {
        if (speaking) {
            stop()
            return
        }
        val lang = app.core.settings.language ?: "en"
        speaking = true
        job = scope.launch {
            try {
                val outcome = app.speaker.read(text, lang)
                if (outcome == Speaker.Outcome.LANGUAGE_UNAVAILABLE || outcome == Speaker.Outcome.ENGINE_UNAVAILABLE) {
                    val played = schemeCode != null && runCatching {
                        val urls = app.core.api.listen(schemeCode, lang).playableUrls()
                        app.clips.play(urls)
                        urls.isNotEmpty()
                    }.getOrDefault(false)
                    if (!played) onUnavailable()
                }
            } finally {
                speaking = false
            }
        }
    }

    fun stop() {
        job?.cancel()
        app.speaker.stop()
        app.clips.stop()
        speaking = false
    }
}

@Composable
fun rememberListen(): ListenController {
    val app = LocalWorkerApp.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val msg = context.getString(R.string.w_voice_unavailable)
    return remember(app) { ListenController(app, scope) { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() } }
}

/** Every worker screen: title, back, a big Listen button that reads [listenText], a drawing for those who cannot read, scrollable content. */
@Composable
fun WScreen(
    title: String,
    listenText: String,
    onBack: (() -> Unit)?,
    schemeCode: String? = null,
    picture: Int? = null,
    ground: Color = Color.White,
    content: @Composable ColumnScope.() -> Unit,
) {
    val listen = rememberListen()
    Scaffold(
        containerColor = ground,
        contentColor = Tokens.Ink,
        topBar = {
            ScreenScaffoldTop(onBack) {
                ListenButton(onListen = { listen.toggle("$title. $listenText", schemeCode) }, speaking = listen.speaking)
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ScreenTitle(title)
            if (picture != null) Picture(picture, size = 112.dp)
            content()
        }
    }
}
