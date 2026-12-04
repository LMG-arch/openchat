package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.SendMessageResult

/**
 * The send-message route used by the chat composer (D-A-368).
 *
 * Extracted from [OpenchatApiClient] so a test double can hold one
 * conversation's send open while the user opens another conversation or
 * switches account; production binds the same HTTP client as before.
 */
interface MessageSendGateway {
    suspend fun sendMessage(
        baseUrl: String,
        token: String,
        conversationId: String,
        request: ConversationSendMessageRequest,
        idempotencyKey: String,
    ): ApiResult<SendMessageResult>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpMessageSendGateway(
    private val api: OpenchatApiClient,
) : MessageSendGateway {
    override suspend fun sendMessage(
        baseUrl: String,
        token: String,
        conversationId: String,
        request: ConversationSendMessageRequest,
        idempotencyKey: String,
    ): ApiResult<SendMessageResult> =
        api.sendMessage(baseUrl, token, conversationId, request, idempotencyKey)
}
