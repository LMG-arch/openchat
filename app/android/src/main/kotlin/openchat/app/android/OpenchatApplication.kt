package openchat.client.android

import android.app.Application
import openchat.server.android.runtime.AndroidServerBootstrap

class OpenchatApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // Single-APK mode support (T-P7-03): register the one registered route module and
        // keep the phone-server identity stable across restarts. Nothing listens until the
        // user starts the foreground service.
        AndroidServerBootstrap.install(this)
    }
}
