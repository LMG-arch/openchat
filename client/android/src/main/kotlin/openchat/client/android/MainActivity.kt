package openchat.client.android

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import openchat.client.android.ui.OpenchatRoot
import openchat.client.android.ui.theme.LocalThemeDefinition
import openchat.client.android.ui.theme.OpenchatTheme
import openchat.client.android.ui.theme.ThemeAppearance

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as OpenchatHost).container
        setContent {
            // The theme choice is device-level display preference; SYSTEM mode
            // resolves against the current OS setting inside OpenchatTheme.
            val selection by container.themePreferences.selection.collectAsStateWithLifecycle()
            OpenchatTheme(selection = selection) {
                val isDark = LocalThemeDefinition.current.appearance == ThemeAppearance.DARK
                LaunchedEffect(isDark) {
                    val barStyle = if (isDark) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    }
                    enableEdgeToEdge(
                        statusBarStyle = barStyle,
                        navigationBarStyle = barStyle,
                    )
                }
                OpenchatRoot(container)
            }
        }
    }
}
