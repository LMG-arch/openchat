package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.ServerMetadata

/**
 * Server metadata probe used when adding a server (D-A-374).
 *
 * Extracted from [OpenchatApiClient] so a test double can hold one probe open
 * while the user submits another server; production binds the same HTTP
 * client, so behavior is unchanged.
 */
interface ServerCheckGateway {
    suspend fun checkServer(baseUrl: String): ApiResult<ServerMetadata>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpServerCheckGateway(
    private val api: OpenchatApiClient,
) : ServerCheckGateway {
    override suspend fun checkServer(baseUrl: String): ApiResult<ServerMetadata> =
        api.checkServer(baseUrl)
}
