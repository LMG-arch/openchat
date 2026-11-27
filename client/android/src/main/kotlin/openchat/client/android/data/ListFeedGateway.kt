package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.ConversationListPage
import openchat.contracts.model.MomentListPage

/**
 * The conversation-list and moments-feed routes used by the two paged lists
 * (D-A-362).
 *
 * Extracted from [OpenchatApiClient] so the stale-response guard can be driven
 * by a test double that holds one account's page open while the user switches
 * accounts or starts a newer refresh; production binds the same HTTP client as
 * before.
 */
interface ConversationFeedGateway {
    suspend fun conversations(
        baseUrl: String,
        token: String,
        cursor: String?,
    ): ApiResult<Paged<ConversationListPage>>
}

interface MomentFeedGateway {
    suspend fun moments(
        baseUrl: String,
        token: String,
        cursor: String?,
    ): ApiResult<Paged<MomentListPage>>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpConversationFeedGateway(
    private val api: OpenchatApiClient,
) : ConversationFeedGateway {
    override suspend fun conversations(
        baseUrl: String,
        token: String,
        cursor: String?,
    ): ApiResult<Paged<ConversationListPage>> =
        api.conversations(baseUrl, token, cursor)
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpMomentFeedGateway(
    private val api: OpenchatApiClient,
) : MomentFeedGateway {
    override suspend fun moments(
        baseUrl: String,
        token: String,
        cursor: String?,
    ): ApiResult<Paged<MomentListPage>> =
        api.momentsFeed(baseUrl, token, cursor)
}
