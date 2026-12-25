package support.ankita.core.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import support.ankita.core.R

/** The main button: peacock, full width, at least 56 dp tall, icon first. */
@Composable
fun BigButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = Tokens.Touch),
        shape = Tokens.Corner,
        colors = ButtonDefaults.buttonColors(disabledContainerColor = Tokens.Line, disabledContentColor = Tokens.Soft),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(12.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun QuietButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = Tokens.Touch),
        shape = Tokens.Corner,
        border = BorderStroke(2.dp, if (enabled) Tokens.Peacock else Tokens.Line),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = Color.White, disabledContainerColor = Color.White),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** The Listen button every worker screen has (W17). */
@Composable
fun ListenButton(onListen: () -> Unit, speaking: Boolean, modifier: Modifier = Modifier) {
    val label = stringResource(if (speaking) R.string.core_stop else R.string.core_listen)
    val words = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier) {
        // with large text and a long word there is no room beside the name: the loudspeaker alone, which is better than a word over seven lines
        val room = with(LocalDensity.current) { (maxWidth - 28.dp - 8.dp - 28.dp).toPx() }
        val fits = measurer.measure(label, words, softWrap = false).size.width <= room
        Button(
            onClick = onListen,
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = label },
            shape = Tokens.Corner,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Tokens.Brick, contentColor = Color.White),
        ) {
            Icon(painterResource(if (speaking) R.drawable.ic_stop else R.drawable.ic_listen), contentDescription = null, modifier = Modifier.size(28.dp))
            if (fits) {
                Spacer(Modifier.width(8.dp))
                Text(label, style = words)
            }
        }
    }
}

/** Text field with a large label. [complete]: a number of known length has all its digits. */
@Composable
fun InputField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboard: KeyboardType = KeyboardType.Text,
    secret: Boolean = false,
    error: String? = null,
    singleLine: Boolean = true,
    enabled: Boolean = true,
    complete: Boolean = false,
) {
    // Nothing more is to come: the keyboard goes away, so that it does not lie over the button that comes next.
    val keys = LocalSoftwareKeyboardController.current
    var typing by remember { mutableStateOf(false) }
    LaunchedEffect(complete) { if (complete && typing) keys?.hide() }
    Column(modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            singleLine = singleLine,
            enabled = enabled,
            isError = error != null,
            keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            shape = Tokens.Corner,
            textStyle = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth().heightIn(min = Tokens.Touch).onFocusChanged { typing = it.isFocused },
        )
        if (error != null) {
            Text("⚠ $error", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 16.dp, top = 4.dp))
        }
    }
}

/** State as glyph + word, never colour alone: ● full, ◐ half, ○ empty, ⚠ alert. */
enum class StateGlyph(val glyph: String) { FULL("●"), HALF("◐"), EMPTY("○"), ALERT("⚠") }

@Composable
fun StateChip(glyph: StateGlyph, word: String, modifier: Modifier = Modifier) {
    val color = when (glyph) {
        StateGlyph.FULL, StateGlyph.HALF -> Tokens.Peacock
        StateGlyph.EMPTY -> Tokens.Soft
        StateGlyph.ALERT -> Tokens.Brick
    }
    Surface(shape = Tokens.Corner, color = Color.White, border = BorderStroke(1.5.dp, color), modifier = modifier) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(glyph.glyph, color = color, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.width(6.dp))
            Text(word, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** Where a value came from: ● "On this phone" or ○ "Cloud". Always with the word. */
@Composable
fun ProvenanceTag(onPhone: Boolean, modifier: Modifier = Modifier) {
    val word = stringResource(if (onPhone) R.string.core_on_this_phone else R.string.core_cloud)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(if (onPhone) "●" else "○", color = Tokens.Peacock)
        Spacer(Modifier.width(4.dp))
        Text(word, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Always-visible sync line: what is waiting and whether we are showing saved data. */
@Composable
fun SyncLine(stale: Boolean, queued: Int, modifier: Modifier = Modifier) {
    val text = when {
        stale && queued > 0 -> stringResource(R.string.core_offline_queued, queued)
        stale -> stringResource(R.string.core_offline_saved)
        queued > 0 -> stringResource(R.string.core_queued, queued)
        else -> stringResource(R.string.core_up_to_date)
    }
    StateChip(if (stale || queued > 0) StateGlyph.HALF else StateGlyph.FULL, text, modifier)
}

@Composable
fun EmulationBanner(techDisplay: String, countdown: String, onEnd: () -> Unit) {
    Surface(color = Tokens.Marigold, contentColor = Tokens.Ink, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.core_emulation_banner, techDisplay, countdown),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = onEnd, shape = Tokens.Corner) { Text(stringResource(R.string.core_emulation_end)) }
        }
    }
}

/**
 * The strip that stays at the top: the way back (or Ankita's mark and name) and the actions. The title is not in it, because in large text and a
 * long language it would take the room that the keyboard leaves, and the button could not be reached: see [ScreenTitle].
 */
@Composable
fun ScreenScaffoldTop(onBack: (() -> Unit)?, actions: @Composable () -> Unit = {}) {
    Surface(color = Tokens.Deep, contentColor = Color.White) {
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).heightIn(min = 64.dp).padding(start = if (onBack != null) 4.dp else 20.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.size(Tokens.Touch)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.core_back))
                }
            } else {
                Image(painterResource(R.drawable.ankita_mark), contentDescription = null, modifier = Modifier.size(32.dp))
                Text(stringResource(R.string.core_name), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 12.dp))
            }
            Spacer(Modifier.weight(1f))
            actions()
        }
    }
}

/** The first thing on the page. It moves away with the page. */
@Composable
fun ScreenTitle(title: String) {
    Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).semantics { heading() })
}

/** One of Ankita's drawings (site/tools/android_pictures.py). The words beside it always say the same, so it has no spoken text. */
@Composable
fun Picture(drawable: Int, modifier: Modifier = Modifier, size: Dp = 72.dp) {
    Image(painterResource(drawable), contentDescription = null, modifier = modifier.size(size))
}

@Composable
fun Loading(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
fun ErrorPanel(message: String, onRetry: (() -> Unit)?, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("⚠", style = MaterialTheme.typography.headlineMedium, color = Tokens.Brick)
        Text(message, style = MaterialTheme.typography.bodyLarge)
        if (onRetry != null) QuietButton(stringResource(R.string.core_retry), onRetry)
    }
}

/** Full-sheet confirmation: large message, one main answer, plain "Take me back". */
@Composable
fun FullSheetConfirm(message: String, confirm: String, onConfirm: () -> Unit, onBack: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message, style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.size(32.dp))
            BigButton(confirm, onConfirm)
            Spacer(Modifier.size(12.dp))
            QuietButton(stringResource(R.string.core_take_me_back), onBack)
        }
    }
}
