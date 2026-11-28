package openchat.client.android.data

import kotlinx.serialization.json.JsonElement
import openchat.client.android.core.ApiResult
import openchat.contracts.model.MomentAudienceSpec
import openchat.contracts.model.MomentDraftSaveRequest
import openchat.contracts.model.MomentDraftView
import openchat.contracts.model.MomentPublishRequest
import openchat.contracts.model.MomentView

/**
 * Moment detail and mutation routes (D-A-367, review handoff SUGGESTION-1).
 *
 * Extracted from [OpenchatApiClient] so a test double can hold one account's
 * detail / audience / publish / delete response open while the user opens a
 * newer detail or switches accounts; production binds the same HTTP client as
 * before, so behavior is unchanged.
 */
interface MomentGateway {
    /**
     * D-A-370: the server-side composer draft is account state too, so the
     * read and save paths go through the same seam as the other moment calls.
     */
    suspend fun momentDraft(
        baseUrl: String,
        token: String,
    ): ApiResult<MomentDraftView?>

    suspend fun saveMomentDraft(
        baseUrl: String,
        token: String,
        request: MomentDraftSaveRequest,
        idempotencyKey: String,
    ): ApiResult<MomentDraftView>

    suspend fun momentDetail(
        baseUrl: String,
        token: String,
        momentId: String,
    ): ApiResult<MomentView>

    suspend fun updateMomentAudience(
        baseUrl: String,
        token: String,
        momentId: String,
        spec: MomentAudienceSpec,
        idempotencyKey: String,
    ): ApiResult<MomentView>

    suspend fun publishMoment(
        baseUrl: String,
        token: String,
        request: MomentPublishRequest,
        idempotencyKey: String,
    ): ApiResult<MomentView>

    suspend fun deleteMoment(
        baseUrl: String,
        token: String,
        momentId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpMomentGateway(
    private val api: OpenchatApiClient,
) : MomentGateway {
    override suspend fun momentDraft(
        baseUrl: String,
        token: String,
    ): ApiResult<MomentDraftView?> = api.momentDraft(baseUrl, token)

    override suspend fun saveMomentDraft(
        baseUrl: String,
        token: String,
        request: MomentDraftSaveRequest,
        idempotencyKey: String,
    ): ApiResult<MomentDraftView> = api.saveMomentDraft(baseUrl, token, request, idempotencyKey)

    override suspend fun momentDetail(
        baseUrl: String,
        token: String,
        momentId: String,
    ): ApiResult<MomentView> = api.momentDetail(baseUrl, token, momentId)

    override suspend fun updateMomentAudience(
        baseUrl: String,
        token: String,
        momentId: String,
        spec: MomentAudienceSpec,
        idempotencyKey: String,
    ): ApiResult<MomentView> =
        api.updateMomentAudience(baseUrl, token, momentId, spec, idempotencyKey)

    override suspend fun publishMoment(
        baseUrl: String,
        token: String,
        request: MomentPublishRequest,
        idempotencyKey: String,
    ): ApiResult<MomentView> =
        api.publishMoment(baseUrl, token, request, idempotencyKey)

    override suspend fun deleteMoment(
        baseUrl: String,
        token: String,
        momentId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        api.deleteMoment(baseUrl, token, momentId, idempotencyKey)
}
