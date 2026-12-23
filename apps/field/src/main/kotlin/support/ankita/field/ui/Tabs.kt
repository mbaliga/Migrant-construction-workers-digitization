package support.ankita.field.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector

data class Tab(val key: String, val label: String, val icon: ImageVector)

/** Bottom tabs with large labels; the selected key is owned by the caller (survives inner screen changes). */
@Composable
fun TabbedRooms(tabs: List<Tab>, selected: String, onSelect: (String) -> Unit, content: @Composable (String) -> Unit) {
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            NavigationBar {
                tabs.forEach { t ->
                    NavigationBarItem(
                        selected = t.key == selected,
                        onClick = { onSelect(t.key) },
                        icon = { Icon(t.icon, contentDescription = null) },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { padding ->
        // the screens in here make room for the keyboard themselves: what the tabs take up is not counted twice
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) { content(selected) }
    }
}
