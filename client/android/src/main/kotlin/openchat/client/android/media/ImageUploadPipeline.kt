package openchat.client.android.media

import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaStatus
import openchat.contracts.model.MediaType
import openchat.contracts.model.MediaUploadRequest

/** The two registered media write routes, bound to one server + session. */
interface MediaGateway {
    suspend fun requestUpload(request: MediaUploadRequest, idempotencyKey: String): ApiResult<MediaAssetView>

    suspend fun uploadContent(
        mediaId: String,
        bytes: ByteArray,
        idempotencyKey: String,
    ): ApiResult<MediaAssetView>
}

/** An image that already passed compression and local validation. */
data class PreparedImage(
    val id: String,
    val bytes: ByteArray,
    val format: MediaFormat,
    val width: Int,
    val height: Int,
) {
    companion object {
        fun from(image: PickedImage, decision: ImageCompression.Decision): PreparedImage? {
            val plan = (decision as? ImageCompression.Decision.Ok)?.plan ?: return null
            return PreparedImage(
                id = image.id,
                bytes = image.bytes,
                format = plan.outputFormat,
                width = plan.targetWidth,
                height = plan.targetHeight,
            )
        }
    }
}

sealed interface UploadState {
    data object Queued : UploadState
    data object Uploading : UploadState
    data class Uploaded(val mediaId: String) : UploadState
    data class Failed(val code: String?, val message: String) : UploadState
}

sealed interface UploadOutcome {
    data class Success(val id: String, val mediaId: String, val order: Int) : UploadOutcome
    data class Failure(val id: String, val code: String?, val message: String) : UploadOutcome
}

/** One message to send after a successful upload, in selection order. */
data class MediaSendStep(val order: Int, val mediaId: String) {
    /**
     * The first version allows at most one media reference per message
     * (position = 0), so each image travels as its own media message and the
     * body stays empty — file paths are never written into message text.
     */
    fun toRequest(): ConversationSendMessageRequest = ConversationSendMessageRequest(mediaId = mediaId)
}

object MediaSendPlanner {
    /** Keeps success order; failed images contribute no message. */
    fun from(outcomes: List<UploadOutcome>): List<MediaSendStep> =
        outcomes.filterIsInstance<UploadOutcome.Success>()
            .sortedBy { it.order }
            .mapIndexed { index, success -> MediaSendStep(index, success.mediaId) }
}

/**
 * Strictly sequential uploader: image N+1 starts only after image N settles,
 * so the selection order is also the arrival order. Idempotency keys are
 * derived from the image id, therefore a retry can never create a second
 * resource for the same picture.
 */
class ImageUploadQueue(
    private val gateway: MediaGateway,
    private val keyFactory: (String, String) -> String = { id, phase -> "$id-$phase" },
    private val onState: (String, UploadState) -> Unit = { _, _ -> },
) {
    private val states = LinkedHashMap<String, UploadState>()

    fun stateOf(id: String): UploadState? = states[id]

    fun snapshot(): Map<String, UploadState> = LinkedHashMap(states)

    suspend fun uploadAll(images: List<PreparedImage>): List<UploadOutcome> {
        val results = ArrayList<UploadOutcome>(images.size)
        images.forEachIndexed { order, image ->
            if (states[image.id] is UploadState.Uploaded) {
                results += UploadOutcome.Success(image.id, (states[image.id] as UploadState.Uploaded).mediaId, order)
                return@forEachIndexed
            }
            states[image.id] = UploadState.Queued
            onState(image.id, UploadState.Queued)
            results += uploadOne(image, order)
        }
        return results
    }

    suspend fun retry(image: PreparedImage, order: Int): UploadOutcome = uploadOne(image, order)

    private suspend fun uploadOne(image: PreparedImage, order: Int): UploadOutcome {
        states[image.id] = UploadState.Uploading
        onState(image.id, UploadState.Uploading)

        val request = MediaUploadRequest(
            mediaType = MediaType.IMAGE,
            format = image.format,
            byteSize = image.bytes.size.toLong(),
            width = image.width.toLong(),
            height = image.height.toLong(),
        )
        val requested = gateway.requestUpload(request, keyFactory(image.id, "request"))
        val pending = when (requested) {
            is ApiResult.Failure -> return fail(image.id, requested.error)
            is ApiResult.Success -> requested.value
        }

        // A replayed request may already be available; upload then is a no-op.
        if (pending.status == MediaStatus.AVAILABLE) {
            return succeed(image.id, pending.mediaId, order)
        }

        val uploaded = gateway.uploadContent(
            mediaId = pending.mediaId,
            bytes = image.bytes,
            idempotencyKey = keyFactory(image.id, "content"),
        )
        return when (uploaded) {
            is ApiResult.Failure -> fail(image.id, uploaded.error)
            is ApiResult.Success -> {
                val asset = uploaded.value
                when {
                    asset.status != MediaStatus.AVAILABLE -> failure(
                        image.id,
                        null,
                        "媒体未进入 available（${asset.status}）",
                    )
                    asset.byteSize != image.bytes.size.toLong() -> failure(
                        image.id,
                        null,
                        "服务端实测字节数与本地不一致",
                    )
                    else -> succeed(image.id, asset.mediaId, order)
                }
            }
        }
    }

    private fun succeed(id: String, mediaId: String, order: Int): UploadOutcome {
        states[id] = UploadState.Uploaded(mediaId)
        onState(id, UploadState.Uploaded(mediaId))
        return UploadOutcome.Success(id, mediaId, order)
    }

    private fun fail(id: String, error: ApiFailure): UploadOutcome =
        failure(id, error.code(), error.message)

    private fun failure(id: String, code: String?, message: String): UploadOutcome {
        states[id] = UploadState.Failed(code, message)
        onState(id, UploadState.Failed(code, message))
        return UploadOutcome.Failure(id, code, message)
    }
}

/** Whitelisted error code carried by a failure, when the server sent one. */
fun ApiFailure.code(): String? = when (this) {
    is ApiFailure.Server -> code
    is ApiFailure.Unauthorized -> code
    is ApiFailure.Forbidden -> code
    is ApiFailure.VersionIncompatible -> code
    is ApiFailure.Network, is ApiFailure.Decode -> null
}
