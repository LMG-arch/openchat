package openchat.client.android.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import openchat.client.android.core.ApiResult

/** One live channel for exactly one account. */
interface LiveConnection {
    val key: ServerAccountKey
    val isOpen: Boolean
    fun open()
    fun close()
}

/**
 * Real polling channel over the registered `GET /api/app/v1/sync` route.
 * The transport used by T-P2-11 can replace it, but the lifecycle contract
 * (one open connection for the active account only) is the same.
 */
class SyncPollingConnection(
    override val key: ServerAccountKey,
    private val baseUrl: String,
    private val accessToken: String,
    private val api: OpenchatApiClient,
    private val scope: CoroutineScope,
    private val intervalMillis: Long = 5_000,
    private val onResult: (ApiResult<JsonElement>) -> Unit = {},
) : LiveConnection {
    /*
     * D-A-517: `open` / `close` / `isOpen` are called from the login thread
     * (Dispatchers.IO) and from the main thread (sign-out / account switch).
     * The job reference needs one monitor so those callers cannot interleave
     * into two polling loops, and so a reader can never observe a stale
     * `isOpen`. The monitor is on this connection only; nothing called while
     * holding it calls back into SessionController, so no lock cycle exists.
     */
    private val lock = Any()
    private var job: Job? = null

    override val isOpen: Boolean
        get() = synchronized(lock) { job?.isActive == true }

    override fun open() {
        synchronized(lock) {
            // Only a still-running job suppresses a new one. The previous
            // `job != null` guard leaked a dead reference when the polling
            // coroutine ended (e.g. the result callback threw): `isOpen` then
            // reported false while every later open() was silently ignored,
            // leaving the account without a live channel for good.
            if (job?.isActive == true) return
            job = scope.launch {
                while (isActive) {
                    onResult(api.sync(baseUrl, accessToken))
                    delay(intervalMillis)
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            job?.cancel()
            job = null
        }
    }
}
