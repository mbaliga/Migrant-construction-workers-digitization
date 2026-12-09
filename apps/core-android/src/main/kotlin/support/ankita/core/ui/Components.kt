package support.ankita.core.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import support.ankita.core.R

/** Ink-filled pill, full width, at least 56 dp tall, icon first. */
@Composable
fun BigButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, accent: Boolean = false) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = Tokens.Touch),
        shape = RoundedCornerShape(50),
        colors = if (accent) ButtonDefaults.buttonColors(containerColor = LocalExtraColors.current.accent, contentColor = Color.White) else ButtonDefaults.buttonColors(),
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
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.onSurfaceVariant),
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
    OutlinedButton(
        onClick = onListen,
        modifier = modifier.heightIn(min = Tokens.Touch).semantics { contentDescription = label },
        shape = RoundedCornerShape(50),
        border = BorderStroke(2.dp, LocalExtraColors.current.accent),
    ) {
        Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = LocalExtraColors.current.accent, modifier = Modifier.size(28.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

/** Capsule text field with a large label. */
@Composable
fun CapsuleField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboard: KeyboardType = KeyboardType.Text,
    secret: Boolean = false,
    error: String? = null,
    singleLine: Boolean = true,
    enabled: Boolean = true,
) {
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
            shape = RoundedCornerShape(24.dp),
            textStyle = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.fillMaxWidth().heightIn(min = Tokens.Touch),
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
    val c = LocalExtraColors.current
    val color = when (glyph) {
        StateGlyph.FULL -> c.radium
        StateGlyph.HALF -> c.accent
        StateGlyph.EMPTY -> MaterialTheme.colorScheme.onSurfaceVariant
        StateGlyph.ALERT -> c.warn
    }
    Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.12f), border = BorderStroke(1.dp, color), modifier = modifier) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(glyph.glyph, color = color, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.width(6.dp))
            Text(word, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** Where a value came from: radium + "On this phone", or cyan + "Cloud". Always with the word. */
@Composable
fun ProvenanceTag(onPhone: Boolean, modifier: Modifier = Modifier) {
    val c = LocalExtraColors.current
    val color = if (onPhone) c.radium else c.cyan
    val word = stringResource(if (onPhone) R.string.core_on_this_phone else R.string.core_cloud)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text("●", color = color)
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
    Surface(color = LocalExtraColors.current.warn.copy(alpha = 0.18f), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.core_emulation_banner, techDisplay, countdown),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onEnd, shape = RoundedCornerShape(50)) { Text(stringResource(R.string.core_emulation_end)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreenScaffoldTop(title: String, onBack: (() -> Unit)?, actions: @Composable () -> Unit = {}) {
    TopAppBar(
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.size(Tokens.Touch)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.core_back))
                }
            }
        },
        actions = { actions() },
    )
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
        Text("⚠", style = MaterialTheme.typography.headlineMedium, color = LocalExtraColors.current.warn)
        Text(message, style = MaterialTheme.typography.bodyLarge)
        if (onRetry != null) QuietButton(stringResource(R.string.core_retry), onRetry)
    }
}

/** Full-sheet confirmation (Hyle): large message, one accent answer, plain "Take me back". */
@Composable
fun FullSheetConfirm(message: String, confirm: String, onConfirm: () -> Unit, onBack: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message, style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.size(32.dp))
            BigButton(confirm, onConfirm, accent = true)
            Spacer(Modifier.size(12.dp))
            QuietButton(stringResource(R.string.core_take_me_back), onBack)
        }
    }
}
