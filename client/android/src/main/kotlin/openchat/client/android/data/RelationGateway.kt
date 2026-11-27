package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.RelationList
import openchat.contracts.model.RelationRequestCreateRequest
import openchat.contracts.model.RelationRequestView

/**
 * The relation routes (D-A-363, D-A-364).
 *
 * Extracted from [OpenchatApiClient] so the stale-response guards can be driven
 * by a test double that holds one account's response open while the user
 * switches accounts or starts a newer request; production binds the same HTTP
 * client as before.
 */
interface RelationGateway {
    suspend fun relations(
        baseUrl: String,
        token: String,
    ): ApiResult<RelationList>

    /** Sends a relation request (D-A-364). */
    suspend fun sendRequest(
        baseUrl: String,
        token: String,
        request: RelationRequestCreateRequest,
        idempotencyKey: String,
    ): ApiResult<RelationRequestView>

    /** Accepts a pending relation request (D-A-364). */
    suspend fun acceptRequest(
        baseUrl: String,
        token: String,
        requestId: String,
        idempotencyKey: String,
    ): ApiResult<RelationRequestView>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpRelationGateway(
    private val api: OpenchatApiClient,
) : RelationGateway {
    override suspend fun relations(
        baseUrl: String,
        token: String,
    ): ApiResult<RelationList> = api.relations(baseUrl, token)

    override suspend fun sendRequest(
        baseUrl: String,
        token: String,
        request: RelationRequestCreateRequest,
        idempotencyKey: String,
    ): ApiResult<RelationRequestView> =
        api.createRelationRequest(baseUrl, token, request, idempotencyKey)

    override suspend fun acceptRequest(
        baseUrl: String,
        token: String,
        requestId: String,
        idempotencyKey: String,
    ): ApiResult<RelationRequestView> =
        api.acceptRelationRequest(baseUrl, token, requestId, idempotencyKey)
}
