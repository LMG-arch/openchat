package openchat.client.android.core

/**
 * The six page states required by appendix G:
 * loading, content, empty, failure, offline/remote-unreachable, permission denied.
 *
 * Every screen renders exactly this type through [openchat.client.android.ui.PageStateHost],
 * so an unknown resource, an incompatible version or an unreachable server can never
 * degrade into a blank page.
 */
sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>

    data class Content<T>(val value: T) : UiState<T>

    /** Request succeeded but there is no data to show (empty list, no credential, ...). */
    data object Empty : UiState<Nothing>

    /** Any application-level failure: validation, conflict, version gate, unknown resource. */
    data class Failure(val message: String, val code: String? = null) : UiState<Nothing>

    /** Network unavailable or the server cannot be reached. */
    data class Offline(val message: String) : UiState<Nothing>

    /** Authenticated but not allowed (HTTP 401 / 403 with a whitelisted error code). */
    data object PermissionDenied : UiState<Nothing>
}

/** UI-side classification shared by every screen. */
fun ApiFailure.toUiState(): UiState<Nothing> = when (this) {
    is ApiFailure.Network -> UiState.Offline(message)
    is ApiFailure.Unauthorized -> UiState.PermissionDenied
    is ApiFailure.Forbidden -> UiState.PermissionDenied
    is ApiFailure.VersionIncompatible -> UiState.Failure(message, code)
    is ApiFailure.Server -> UiState.Failure(message, code)
    is ApiFailure.Decode -> UiState.Failure(message)
}
