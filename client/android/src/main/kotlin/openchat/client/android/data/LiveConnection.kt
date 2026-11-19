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
    private var job: Job? = null

    override val isOpen: Boolean get() = job?.isActive == true

    override fun open() {
        if (job != null) return
        job = scope.launch {
            while (isActive) {
                onResult(api.sync(baseUrl, accessToken))
                delay(intervalMillis)
            }
        }
    }

    override fun close() {
        job?.cancel()
        job = null
    }
}
