package openchat.app.android

import android.app.Application
import openchat.app.android.mode.AndroidModeRuntime
import openchat.client.android.AppContainer
import openchat.client.android.OpenchatHost
import openchat.server.android.runtime.AndroidServerBootstrap

class OpenchatApplication : Application(), OpenchatHost {
    override lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this, AndroidModeRuntime(this))
        // Single-APK mode support (T-P7-03): register the one registered route module and
        // keep the phone-server identity stable across restarts. Nothing listens until the
        // user starts the foreground service.
        AndroidServerBootstrap.install(this)
    }
}
