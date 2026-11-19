package openchat.client.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import openchat.client.android.ui.OpenchatRoot
import openchat.client.android.ui.theme.OpenchatTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as OpenchatApplication).container
        setContent {
            OpenchatTheme {
                OpenchatRoot(container)
            }
        }
    }
}
