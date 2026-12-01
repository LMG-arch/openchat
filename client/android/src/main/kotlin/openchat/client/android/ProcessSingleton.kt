package openchat.client.android

/**
 * Lazily creates exactly one instance for the whole process.
 *
 * D-A-481: the Compose root used to build [openchat.client.android.ui.AppViewModel]
 * with `remember`, so an Activity recreation (rotation, ui-mode change) silently
 * rebuilt it while the Application-scoped `SessionController` kept the active
 * account and live connection. The container now owns the UI state; this holder
 * makes that ownership explicit and keeps the "created once" rule testable
 * without Android classes.
 */
class ProcessSingleton<T>(private val create: () -> T) {
    private val lock = Any()

    @Volatile
    private var cached: T? = null

    fun get(): T {
        cached?.let { return it }
        return synchronized(lock) {
            cached ?: create().also { cached = it }
        }
    }
}
