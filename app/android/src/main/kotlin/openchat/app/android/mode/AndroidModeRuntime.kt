package openchat.app.android.mode

import android.content.Context
import kotlinx.coroutines.flow.StateFlow
import openchat.client.android.mode.ModeRuntime
import openchat.server.android.lifecycle.ServerAddress
import openchat.server.android.service.OpenchatServerService
import openchat.server.android.service.ServerLiveState

/**
 * Production wiring: the foreground service is the only component allowed to open a
 * listening socket (T-P7-02), so mode selection merely sends it a user-initiated intent.
 *
 * Lives in :app:android (not :client:android) because the plan-3.3 dependency matrix
 * allows only the packaging module to see both the client UI and the phone server.
 */
class AndroidModeRuntime(context: Context) : ModeRuntime {
    private val appContext = context.applicationContext

    override fun startLocalServer(bindHost: String, port: Int): String? = runCatching {
        val intent = OpenchatServerService.startIntent(appContext, ServerAddress(bindHost, port))
        appContext.startForegroundService(intent)
        null
    }.getOrElse { it.message ?: it::class.java.simpleName }

    override fun restartLocalServer(bindHost: String, port: Int): String? = runCatching {
        val intent = OpenchatServerService.restartIntent(appContext, ServerAddress(bindHost, port))
        appContext.startForegroundService(intent)
        null
    }.getOrElse { it.message ?: it::class.java.simpleName }

    override fun stopLocalServer(): String? = runCatching {
        appContext.startService(OpenchatServerService.stopIntent(appContext))
        null
    }.getOrElse { it.message ?: it::class.java.simpleName }

    /** D-A-483: the service reports the bound-listener fact for the whole process. */
    override val localServerRunning: StateFlow<Boolean> = ServerLiveState.running

    /** D-A-494: the service also reports why a start attempt failed. */
    override val localServerFailure: StateFlow<String?> = ServerLiveState.failure
}
