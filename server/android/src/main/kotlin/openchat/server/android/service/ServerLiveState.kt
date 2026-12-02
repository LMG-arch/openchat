package openchat.server.android.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide, read-only truth about whether the foreground server is listening right now
 * (D-A-483). The service is the only writer: it flips this after the socket actually bound
 * or after teardown / failure. The UI must not derive the same claim from "the start intent
 * was accepted", because the notification STOP action and a service-side bind failure both
 * change the truth without going through the client view model.
 *
 * Lives in :server:android so :app:android can bridge it into the client's [ModeRuntime]
 * without making :client:android depend on the phone-server module.
 */
object ServerLiveState {
    private val _running = MutableStateFlow(false)

    /** True only while this process has a bound listener (AC-24). */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Called after the socket bound successfully. */
    fun markRunning() {
        _running.value = true
    }

    /** Called after stop, teardown, or a failed start attempt. */
    fun markStopped() {
        _running.value = false
    }
}
