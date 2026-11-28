package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.AccountDeletionRequest
import openchat.contracts.model.AccountDeletionView
import openchat.contracts.model.AccountStatusView
import openchat.contracts.model.DeletionConfirmationIssued
import openchat.contracts.model.UpdateAccountStatusRequest

/**
 * Account presence and deletion routes (D-A-371).
 *
 * Extracted from [OpenchatApiClient] so a test double can hold one account's
 * presence or deletion response open while the user switches accounts; the
 * production binding forwards the same HTTP client, so behavior is unchanged.
 */
interface AccountGateway {
    suspend fun accountStatus(
        baseUrl: String,
        token: String,
    ): ApiResult<AccountStatusView>

    suspend fun updateAccountStatus(
        baseUrl: String,
        token: String,
        request: UpdateAccountStatusRequest,
        idempotencyKey: String,
    ): ApiResult<AccountStatusView>

    suspend fun accountDeletion(
        baseUrl: String,
        token: String,
    ): ApiResult<AccountDeletionView>

    suspend fun requestDeletionConfirmation(
        baseUrl: String,
        token: String,
        idempotencyKey: String,
    ): ApiResult<DeletionConfirmationIssued>

    suspend fun requestAccountDeletion(
        baseUrl: String,
        token: String,
        request: AccountDeletionRequest,
        idempotencyKey: String,
    ): ApiResult<AccountDeletionView>

    suspend fun cancelAccountDeletion(
        baseUrl: String,
        token: String,
        idempotencyKey: String,
    ): ApiResult<AccountDeletionView>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpAccountGateway(
    private val api: OpenchatApiClient,
) : AccountGateway {
    override suspend fun accountStatus(
        baseUrl: String,
        token: String,
    ): ApiResult<AccountStatusView> = api.accountStatus(baseUrl, token)

    override suspend fun updateAccountStatus(
        baseUrl: String,
        token: String,
        request: UpdateAccountStatusRequest,
        idempotencyKey: String,
    ): ApiResult<AccountStatusView> =
        api.updateAccountStatus(baseUrl, token, request, idempotencyKey)

    override suspend fun accountDeletion(
        baseUrl: String,
        token: String,
    ): ApiResult<AccountDeletionView> = api.accountDeletion(baseUrl, token)

    override suspend fun requestDeletionConfirmation(
        baseUrl: String,
        token: String,
        idempotencyKey: String,
    ): ApiResult<DeletionConfirmationIssued> =
        api.requestDeletionConfirmation(baseUrl, token, idempotencyKey)

    override suspend fun requestAccountDeletion(
        baseUrl: String,
        token: String,
        request: AccountDeletionRequest,
        idempotencyKey: String,
    ): ApiResult<AccountDeletionView> =
        api.requestAccountDeletion(baseUrl, token, request, idempotencyKey)

    override suspend fun cancelAccountDeletion(
        baseUrl: String,
        token: String,
        idempotencyKey: String,
    ): ApiResult<AccountDeletionView> =
        api.cancelAccountDeletion(baseUrl, token, idempotencyKey)
}
