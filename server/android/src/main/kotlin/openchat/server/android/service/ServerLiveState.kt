package openchat.server.android.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide, read-only truth about whether the foreground server is listening right now
 * (D-A483). The service is the only writer: it flips this after the socket actually bound
 * or after teardown / failure. The UI must not derive the same claim from "the start intent
 * was accepted", because the notification STOP action and a service-side bind failure both
 * change the truth without going through the client view model.
 *
 * D-A494: a boolean cannot distinguish "still starting" from "start already failed". The
 * service therefore also publishes the failure reason; running and failure are cleared
 * together whenever a listener is confirmed or the service is explicitly stopped, so the
 * two flows can never describe different attempts.
 *
 * Lives in :server:android so :app:android can bridge it into the client's [ModeRuntime]
 * without making :client:android depend on the phone-server module.
 */
object ServerLiveState {
    private val _running = MutableStateFlow(false)
    private val _failure = MutableStateFlow<String?>(null)

    /** True only while this process has a bound listener (AC-24). */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Reason for the latest failed start attempt, or null when there is none. */
    val failure: StateFlow<String?> = _failure.asStateFlow()

    /** Called after the socket bound successfully; clears any earlier failure. */
    fun markRunning() {
        _failure.value = null
        _running.value = true
    }

    /** Called after an explicit stop or teardown; also clears any earlier failure. */
    fun markStopped() {
        _running.value = false
        _failure.value = null
    }

    /**
     * Called when the service refuses or fails a start attempt. No listener is live, and
     * the reason must reach the UI even though this path bypasses the client view model.
     */
    fun markFailed(reason: String) {
        _running.value = false
        _failure.value = reason
    }

    /**
     * Called when the service accepts a new start attempt (D-A495). A retry can fail with
     * the exact reason of the previous attempt; the state flow would dedupe that equal
     * value and the UI would stay on the transient "starting" label forever. Clearing
     * first makes every attempt's failure observable again. Running is untouched: only a
     * bound socket makes a listener live.
     */
    fun clearFailure() {
        _failure.value = null
    }
}
