package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.MomentListPage
import openchat.contracts.model.Paged

/**
 * The personal-space read route (D-A-366, review handoff SUGGESTION-2).
 *
 * Extracted from [OpenchatApiClient] so a test double can hold one target
 * account's page open while the user switches accounts or starts a newer
 * load-more; production binds the same HTTP client as before.
 */
interface PersonalSpaceGateway {
    suspend fun personalSpace(
        baseUrl: String,
        token: String,
        accountId: String,
        cursor: String?,
        limit: Int,
    ): ApiResult<Paged<MomentListPage>>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpPersonalSpaceGateway(
    private val api: OpenchatApiClient,
) : PersonalSpaceGateway {
    override suspend fun personalSpace(
        baseUrl: String,
        token: String,
        accountId: String,
        cursor: String?,
        limit: Int,
    ): ApiResult<Paged<MomentListPage>> =
        api.personalSpace(
            baseUrl = baseUrl,
            accessToken = token,
            accountId = accountId,
            cursor = cursor,
            limit = limit,
        )
}
