package support.ankita.field.ui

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
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import support.ankita.core.ui.Picture
import support.ankita.core.ui.ScreenScaffoldTop
import support.ankita.core.ui.ScreenTitle
import support.ankita.field.FieldApp

val LocalFieldApp = staticCompositionLocalOf<FieldApp> { error("FieldApp not provided") }

/** True inside view-as-tech: every write control is disabled (the server also refuses writes). */
val LocalReadOnly = staticCompositionLocalOf { false }

@Composable
fun FScreen(title: String, onBack: (() -> Unit)? = null, actions: @Composable () -> Unit = {}, picture: Int? = null, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(topBar = { ScreenScaffoldTop(onBack, actions) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ScreenTitle(title)
            if (picture != null) Picture(picture, size = 112.dp)
            content()
        }
    }
}
