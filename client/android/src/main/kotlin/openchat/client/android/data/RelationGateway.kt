package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.RelationList

/**
 * The relation-list route (D-A-363).
 *
 * Extracted from [OpenchatApiClient] so the stale-response guard can be driven
 * by a test double that holds one account's response open while the user
 * switches accounts or starts a newer refresh; production binds the same HTTP
 * client as before.
 */
interface RelationGateway {
    suspend fun relations(
        baseUrl: String,
        token: String,
    ): ApiResult<RelationList>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpRelationGateway(
    private val api: OpenchatApiClient,
) : RelationGateway {
    override suspend fun relations(
        baseUrl: String,
        token: String,
    ): ApiResult<RelationList> = api.relations(baseUrl, token)
}
