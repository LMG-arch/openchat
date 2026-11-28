package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest

/**
 * Human authentication routes (D-A-376).
 *
 * Extracted from [OpenchatApiClient] so a test double can hold one attempt
 * open while the user picks another server, signs out, or starts a second
 * attempt; production binds the same HTTP client, so behavior is unchanged.
 */
interface AuthGateway {
    suspend fun login(baseUrl: String, request: HumanLoginRequest): ApiResult<HumanLoginView>

    suspend fun register(
        baseUrl: String,
        request: HumanRegistrationRequest,
        idempotencyKey: String,
    ): ApiResult<AccountRegistrationView>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpAuthGateway(
    private val api: OpenchatApiClient,
) : AuthGateway {
    override suspend fun login(baseUrl: String, request: HumanLoginRequest): ApiResult<HumanLoginView> =
        api.login(baseUrl, request)

    override suspend fun register(
        baseUrl: String,
        request: HumanRegistrationRequest,
        idempotencyKey: String,
    ): ApiResult<AccountRegistrationView> =
        api.register(baseUrl, request, idempotencyKey)
}
