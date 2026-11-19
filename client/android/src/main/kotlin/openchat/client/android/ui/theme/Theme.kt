package openchat.client.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Design tokens live here; business pages only read [MaterialTheme].
 * The versioned theme interface (AC-25, simple / dark / system follow) is
 * extended by T-P5-07 on top of this module.
 */
private val LightColors = lightColorScheme(
    primary = Color(0xFF2F5F8F),
    secondary = Color(0xFF4F6F52),
    background = Color(0xFFF7F8FA),
    surface = Color(0xFFFFFFFF),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9DC2EA),
    secondary = Color(0xFFA8C7AB),
    background = Color(0xFF121417),
    surface = Color(0xFF1B1E22),
)

@Composable
fun OpenchatTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
