package openchat.client.android.media

import kotlinx.coroutines.runBlocking
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaStatus
import openchat.contracts.model.MediaType
import openchat.contracts.model.MediaUploadRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ImageUploadPipelineTest {

    private class FakeGateway : MediaGateway {
        val requestCalls = mutableListOf<Pair<MediaUploadRequest, String>>()
        val contentCalls = mutableListOf<Triple<String, ByteArray, String>>()
        var requestHandler: (MediaUploadRequest) -> ApiResult<MediaAssetView> = { request ->
            ApiResult.Success(
                asset("media-${request.byteSize}", MediaStatus.PENDING, request.byteSize),
            )
        }
        var contentHandler: (String, ByteArray) -> ApiResult<MediaAssetView> = { mediaId, bytes ->
            ApiResult.Success(asset(mediaId, MediaStatus.AVAILABLE, bytes.size.toLong()))
        }

        override suspend fun requestUpload(
            request: MediaUploadRequest,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> {
            requestCalls += request to idempotencyKey
            return requestHandler(request)
        }

        override suspend fun uploadContent(
            mediaId: String,
            bytes: ByteArray,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> {
            contentCalls += Triple(mediaId, bytes, idempotencyKey)
            return contentHandler(mediaId, bytes)
        }
    }

    private fun prepared(id: String, size: Int = 8) = PreparedImage(
        id = id,
        bytes = ByteArray(size) { id.last().code.toByte() },
        format = MediaFormat.JPEG,
        width = 800,
        height = 600,
    )

    @Test
    fun `images upload strictly in selection order with stable keys`() = runBlocking {
        val gateway = FakeGateway()
        val states = mutableListOf<Pair<String, UploadState>>()
        val queue = ImageUploadQueue(gateway, onState = { id, state -> states += id to state })

        val outcomes = queue.uploadAll(listOf(prepared("a"), prepared("b")))

        assertEquals(listOf("a", "b"), gateway.requestCalls.map { it.second.substringBefore("-request") })
        assertEquals(listOf("a", "b"), gateway.contentCalls.map { it.third.substringBefore("-content") })
        assertEquals(listOf(0, 1), outcomes.map { (it as UploadOutcome.Success).order })
        assertTrue(outcomes.all { it is UploadOutcome.Success })
        assertTrue(queue.snapshot().values.all { it is UploadState.Uploaded })
        assertTrue(states.any { it.second is UploadState.Uploading })
        assertTrue(states.last().second is UploadState.Uploaded)
    }

    @Test
    fun `a failed image does not abort the following ones`() = runBlocking {
        val gateway = FakeGateway()
        gateway.requestHandler = { request ->
            if (request.byteSize == 4L) {
                ApiResult.Failure(ApiFailure.Server(415, "OCH-1006", "unsupported media", retryable = false))
            } else {
                ApiResult.Success(asset("ok", MediaStatus.PENDING, request.byteSize))
            }
        }
        val queue = ImageUploadQueue(gateway)
        val outcomes = queue.uploadAll(listOf(prepared("bad", 4), prepared("good", 8)))

        val failure = outcomes[0] as UploadOutcome.Failure
        assertEquals("OCH-1006", failure.code)
        assertTrue(outcomes[1] is UploadOutcome.Success)
        assertEquals(2, gateway.requestCalls.size)
        assertEquals(1, gateway.contentCalls.size)
    }

    @Test
    fun `content byte mismatch is a visible failure`() = runBlocking {
        val gateway = FakeGateway()
        gateway.contentHandler = { mediaId, bytes ->
            ApiResult.Success(asset(mediaId, MediaStatus.AVAILABLE, bytes.size.toLong() + 1))
        }
        val queue = ImageUploadQueue(gateway)
        val outcome = queue.uploadAll(listOf(prepared("a"))).single() as UploadOutcome.Failure
        assertTrue(outcome.message.contains("字节数"))
        assertEquals(null, outcome.code)
    }

    @Test
    fun `retry reuses idempotency keys so no duplicate resource can appear`() = runBlocking {
        val gateway = FakeGateway()
        var first = true
        gateway.requestHandler = { request ->
            if (first) {
                first = false
                ApiResult.Failure(ApiFailure.Network("offline"))
            } else {
                ApiResult.Success(asset("media-1", MediaStatus.PENDING, request.byteSize))
            }
        }
        val queue = ImageUploadQueue(gateway)
        val failed = queue.uploadAll(listOf(prepared("a"))).single()
        assertTrue(failed is UploadOutcome.Failure)

        val retried = queue.retry(prepared("a"), 0) as UploadOutcome.Success
        assertEquals("media-1", retried.mediaId)
        assertEquals(2, gateway.requestCalls.size)
        assertEquals(gateway.requestCalls[0].second, gateway.requestCalls[1].second)
    }

    @Test
    fun `an already available asset skips the content upload`() = runBlocking {
        val gateway = FakeGateway()
        gateway.requestHandler = { request ->
            ApiResult.Success(asset("already", MediaStatus.AVAILABLE, request.byteSize))
        }
        val queue = ImageUploadQueue(gateway)
        val outcome = queue.uploadAll(listOf(prepared("a"))).single()
        assertEquals("already", (outcome as UploadOutcome.Success).mediaId)
        assertTrue(gateway.contentCalls.isEmpty())
    }

    @Test
    fun `send plan keeps upload order and skips failures`() {
        val steps = MediaSendPlanner.from(
            listOf(
                UploadOutcome.Success("a", "m-a", 0),
                UploadOutcome.Failure("b", "OCH-5002", "too large"),
                UploadOutcome.Success("c", "m-c", 2),
            ),
        )
        assertEquals(listOf("m-a", "m-c"), steps.map { it.mediaId })
        assertEquals(listOf(0, 1), steps.map { it.order })
        steps.forEach { step ->
            val request = step.toRequest()
            assertEquals(step.mediaId, request.mediaId)
            assertEquals(null, request.content)
        }
    }

    private companion object {
        fun asset(mediaId: String, status: MediaStatus, bytes: Long): MediaAssetView = MediaAssetView(
            mediaId = mediaId,
            mediaType = MediaType.IMAGE,
            format = MediaFormat.JPEG,
            byteSize = bytes,
            status = status,
            sha256 = if (status == MediaStatus.AVAILABLE) "0".repeat(64) else null,
            width = 800,
            height = 600,
            createdAt = "2026-11-20T00:00:00Z",
            updatedAt = "2026-11-20T00:00:00Z",
        )
    }
}
