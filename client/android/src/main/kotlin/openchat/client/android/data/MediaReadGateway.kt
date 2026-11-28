package openchat.client.android.data

import openchat.client.android.core.ApiResult
import openchat.contracts.model.MediaAssetView

/**
 * Read-only media routes used by voice playback (D-A-373).
 *
 * Extracted from [OpenchatApiClient] so a test double can hold one clip's
 * metadata or content open while the user starts another clip or switches
 * account; production binds the same HTTP client, so behavior is unchanged.
 */
interface MediaReadGateway {
    suspend fun getMedia(
        baseUrl: String,
        token: String,
        mediaId: String,
    ): ApiResult<MediaAssetView>

    suspend fun downloadMediaContent(
        baseUrl: String,
        token: String,
        mediaId: String,
    ): ApiResult<ByteArray>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpMediaReadGateway(
    private val api: OpenchatApiClient,
) : MediaReadGateway {
    override suspend fun getMedia(
        baseUrl: String,
        token: String,
        mediaId: String,
    ): ApiResult<MediaAssetView> = api.getMedia(baseUrl, token, mediaId)

    override suspend fun downloadMediaContent(
        baseUrl: String,
        token: String,
        mediaId: String,
    ): ApiResult<ByteArray> = api.downloadMediaContent(baseUrl, token, mediaId)
}
