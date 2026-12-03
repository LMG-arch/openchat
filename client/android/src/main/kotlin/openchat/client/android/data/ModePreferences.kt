package openchat.client.android.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import openchat.client.android.mode.AppRunMode

/**
 * Device-level run-mode choice (T-P7-03 / spec 9.2).
 *
 * The choice belongs to the device, not to an account, so it is stored outside the
 * account-scoped namespace. Unknown or corrupt values fall back to [AppRunMode.CLIENT_ONLY],
 * the only mode that neither opens a port nor touches the user's data root.
 */
class ModePreferences(private val store: KeyValueStore) {
    private val _mode = MutableStateFlow(loadMode())
    val mode: StateFlow<AppRunMode> = _mode.asStateFlow()

    /**
     * D-A-523: serialize memory StateFlow and backing store updates under one
     * monitor so main-thread mode selection and IO-thread rollback cannot write
     * disk in the reverse order of the final in-memory state.
     */
    @Synchronized
    fun choose(mode: AppRunMode) {
        _mode.value = mode
        // Best effort: the device choice stays effective for this session even
        // if the commit fails; it must not crash the UI (D-A-350).
        store.putStringBestEffort(KEY_MODE, mode.name)
    }

    /** Last status line shown on the next launch ("查看上次状态", spec 9.2). */
    fun lastStatus(): String? = store.getString(KEY_LAST_STATUS)?.takeIf { it.isNotBlank() }

    fun recordStatus(status: String) {
        // The status line is informational; losing it is preferable to a crash.
        store.putStringBestEffort(KEY_LAST_STATUS, status.trim().take(MAX_STATUS_LENGTH))
    }

    private fun loadMode(): AppRunMode = AppRunMode.parse(store.getString(KEY_MODE))

    private companion object {
        const val KEY_MODE = "runtime.mode"
        const val KEY_LAST_STATUS = "runtime.last_status"
        const val MAX_STATUS_LENGTH = 200
    }
}
