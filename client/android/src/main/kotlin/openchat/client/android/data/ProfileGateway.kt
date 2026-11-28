package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.UpdateAccountProfileRequest

/**
 * The self-profile route (D-A-365).
 *
 * Extracted from [OpenchatApiClient] so a test double can hold one account's
 * profile response open while the user switches accounts or starts a newer
 * refresh; production binds the same HTTP client as before.
 */
interface ProfileGateway {
    suspend fun profile(
        baseUrl: String,
        token: String,
    ): ApiResult<AccountProfileView>

    /**
     * D-A-372: persisting the profile is account state too. A save started
     * under one account must not land in the account signed in afterwards.
     */
    suspend fun updateProfile(
        baseUrl: String,
        token: String,
        request: UpdateAccountProfileRequest,
        idempotencyKey: String,
    ): ApiResult<AccountProfileView>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpProfileGateway(
    private val api: OpenchatApiClient,
) : ProfileGateway {
    override suspend fun profile(
        baseUrl: String,
        token: String,
    ): ApiResult<AccountProfileView> = api.profile(baseUrl, token)

    override suspend fun updateProfile(
        baseUrl: String,
        token: String,
        request: UpdateAccountProfileRequest,
        idempotencyKey: String,
    ): ApiResult<AccountProfileView> =
        api.updateProfile(baseUrl, token, request, idempotencyKey)
}
