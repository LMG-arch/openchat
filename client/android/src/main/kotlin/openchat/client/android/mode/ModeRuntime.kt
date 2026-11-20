package openchat.client.android.mode

import android.content.Context
import openchat.server.android.lifecycle.ServerAddress
import openchat.server.android.service.OpenchatServerService

/**
 * Side effects a run mode needs from the platform. Keeping this behind a small interface
 * lets [openchat.client.android.ui.AppViewModel] stay JVM-testable: unit tests inject a
 * fake and never touch a real Android service.
 */
interface ModeRuntime {
    /** Requests a user-initiated foreground-service start; returns an error text or null. */
    fun startLocalServer(bindHost: String, port: Int): String?

    /** Requests the foreground service to stop; safe when it is not running. */
    fun stopLocalServer(): String?
}

/**
 * Production wiring: the foreground service is the only component allowed to open a
 * listening socket (T-P7-02), so mode selection merely sends it a user-initiated intent.
 */
class AndroidModeRuntime(context: Context) : ModeRuntime {
    private val appContext = context.applicationContext

    override fun startLocalServer(bindHost: String, port: Int): String? = runCatching {
        val intent = OpenchatServerService.startIntent(appContext, ServerAddress(bindHost, port))
        appContext.startForegroundService(intent)
        null
    }.getOrElse { it.message ?: it::class.java.simpleName }

    override fun stopLocalServer(): String? = runCatching {
        appContext.startService(OpenchatServerService.stopIntent(appContext))
        null
    }.getOrElse { it.message ?: it::class.java.simpleName }
}
