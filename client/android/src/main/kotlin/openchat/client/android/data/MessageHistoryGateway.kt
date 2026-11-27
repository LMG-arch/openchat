package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.MessageHistoryPage
import openchat.contracts.model.ReadPosition

/**
 * The two message-history routes used by the chat page (D-A-361).
 *
 * Extracted from [OpenchatApiClient] so the stale-response guard can be driven
 * by a test double that holds one conversation's page open while another
 * conversation is opened; production binds the same HTTP client as before.
 */
interface MessageHistoryGateway {
    suspend fun page(
        baseUrl: String,
        token: String,
        conversationId: String,
        cursor: String?,
    ): ApiResult<Paged<MessageHistoryPage>>

    suspend fun markRead(
        baseUrl: String,
        token: String,
        conversationId: String,
        lastReadSeq: Long,
        idempotencyKey: String,
    ): ApiResult<ReadPosition>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpMessageHistoryGateway(
    private val api: OpenchatApiClient,
) : MessageHistoryGateway {
    override suspend fun page(
        baseUrl: String,
        token: String,
        conversationId: String,
        cursor: String?,
    ): ApiResult<Paged<MessageHistoryPage>> =
        api.messages(baseUrl, token, conversationId, cursor)

    override suspend fun markRead(
        baseUrl: String,
        token: String,
        conversationId: String,
        lastReadSeq: Long,
        idempotencyKey: String,
    ): ApiResult<ReadPosition> =
        api.markRead(baseUrl, token, conversationId, lastReadSeq, idempotencyKey)
}
