package openchat.client.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import openchat.client.android.ui.OpenchatRoot
import openchat.client.android.ui.theme.OpenchatTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as OpenchatApplication).container
        setContent {
            // The theme choice is device-level display preference; SYSTEM mode
            // resolves against the current OS setting inside OpenchatTheme.
            val selection by container.themePreferences.selection.collectAsStateWithLifecycle()
            OpenchatTheme(selection = selection) {
                OpenchatRoot(container)
            }
        }
    }
}
