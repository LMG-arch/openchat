package openchat.client.android.media

import openchat.client.android.core.ApiResult
import openchat.client.android.data.OpenchatApiClient
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaUploadRequest

/**
 * Binds the two registered media write routes to one server and session.
 *
 * Extracted from the inline anonymous objects in [openchat.client.android.ui.AppViewModel]
 * (D-A-360) so upload batches can be driven by a test double; production behavior is
 * unchanged, the default factory still returns this class.
 */
class HttpMediaGateway(
    private val api: OpenchatApiClient,
    private val baseUrl: String,
    private val token: String,
) : MediaGateway {
    override suspend fun requestUpload(
        request: MediaUploadRequest,
        idempotencyKey: String,
    ): ApiResult<MediaAssetView> = api.requestMediaUpload(baseUrl, token, request, idempotencyKey)

    override suspend fun uploadContent(
        mediaId: String,
        bytes: ByteArray,
        idempotencyKey: String,
    ): ApiResult<MediaAssetView> = api.uploadMediaContent(baseUrl, token, mediaId, bytes, idempotencyKey)
}