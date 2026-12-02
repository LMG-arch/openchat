package openchat.client.android.mode

import kotlinx.coroutines.flow.StateFlow

/**
 * Side effects a run mode needs from the platform. Keeping this behind a small interface
 * lets [openchat.client.android.ui.AppViewModel] stay JVM-testable: unit tests inject a
 * fake and never touch a real Android service.
 *
 * The production implementation lives in :app:android because it needs the phone-server
 * module (foreground service); the client library may only depend on :contracts.
 */
interface ModeRuntime {
    /** Requests a user-initiated foreground-service start; returns an error text or null. */
    fun startLocalServer(bindHost: String, port: Int): String?

    /**
     * Restarts an already-requested server on a new bind address (D-A-468). One atomic
     * restart command replaces a stop/start pair, which could race the service's
     * `stopSelf` and leave the new address never bound.
     */
    fun restartLocalServer(bindHost: String, port: Int): String?

    /** Requests the foreground service to stop; safe when it is not running. */
    fun stopLocalServer(): String?

    /**
     * Live truth about the bound listener (D-A-483), or null when this runtime cannot
     * observe it (tests, platforms without the phone server). The service is the only
     * writer, so the UI stops claiming an address after the notification STOP or a
     * service-side bind failure.
     */
    val localServerRunning: StateFlow<Boolean>?
        get() = null

    /**
     * Reason for the latest failed service start (D-A494), or null when the runtime cannot
     * observe failures (tests, platforms without the phone server). Needed because a
     * boolean live fact cannot tell "still starting" from "start already failed".
     */
    val localServerFailure: StateFlow<String?>?
        get() = null
}
