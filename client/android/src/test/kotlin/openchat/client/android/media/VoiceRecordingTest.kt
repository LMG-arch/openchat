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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceRecordingTest {

    // ------------------------------------------------------------ recorder

    @Test
    fun `recording shows live duration and stops at the sixty second limit`() {
        val recorder = VoiceRecorderMachine()
        assertTrue(recorder.start(1_000))
        assertEquals(VoiceRecordingState.Recording(0), recorder.state)

        assertEquals(VoiceTick(5_000, false), recorder.tick(6_000))
        assertEquals(VoiceRecordingState.Recording(5_000), recorder.state)

        assertEquals(VoiceTick(59_999, false), recorder.tick(60_999))
        val last = recorder.tick(61_000)
        assertEquals(VoiceLimits.MAX_DURATION_MS, last.elapsedMs)
        assertTrue(last.limitReached)
        assertEquals(VoiceRecordingState.Ready(60_000), recorder.state)

        // A later physical stop cannot extend past the frozen limit.
        assertEquals(VoiceRecordingState.Ready(60_000), recorder.stop(70_000))
    }

    @Test
    fun `a tap shorter than one second is discarded rather than uploaded`() {
        val recorder = VoiceRecorderMachine()
        recorder.start(0)
        assertEquals(VoiceRecordingState.TooShort(400), recorder.stop(400))
    }

    @Test
    fun `stop at a usable length becomes a ready clip with measured duration`() {
        val recorder = VoiceRecorderMachine()
        recorder.start(10_000)
        assertEquals(VoiceRecordingState.Ready(12_500), recorder.stop(22_500))
    }

    @Test
    fun `cancel drops the take and returns to idle`() {
        val recorder = VoiceRecorderMachine()
        recorder.start(0)
        recorder.tick(3_000)
        assertEquals(VoiceRecordingState.Idle, recorder.cancel())
        assertEquals(VoiceRecordingState.Idle, recorder.stop(4_000))
    }

    @Test
    fun `recorder failures keep an explicit reason`() {
        val recorder = VoiceRecorderMachine()
        recorder.start(0)
        assertEquals(
            VoiceRecordingState.Failed(VoiceFailure.AUDIO_FOCUS_LOST),
            recorder.fail(VoiceFailure.AUDIO_FOCUS_LOST),
        )
        recorder.reset()
        assertEquals(VoiceRecordingState.Idle, recorder.state)
    }

    @Test
    fun `starting twice does not restart the clock`() {
        val recorder = VoiceRecorderMachine()
        assertTrue(recorder.start(1_000))
        assertFalse(recorder.start(9_000))
        assertEquals(VoiceTick(2_000, false), recorder.tick(3_000))
    }

    // -------------------------------------------------------- permissions

    @Test
    fun `microphone denial only disables recording and explains why`() {
        val denied = MicrophoneAccessPolicy.plan(MicrophoneAccess.DENIED)
        assertFalse(denied.enabled)
        assertNotNull(denied.notice)
        val granted = MicrophoneAccessPolicy.plan(MicrophoneAccess.GRANTED)
        assertTrue(granted.enabled)
        assertNull(granted.notice)
    }

    // ------------------------------------------------------------ payload

    @Test
    fun `voice request carries duration and leaves image fields null`() {
        val request = voiceUploadRequest(voice(2_000))
        assertEquals(MediaType.VOICE, request.mediaType)
        assertEquals(MediaFormat.MP4, request.format)
        assertEquals(2_000L, request.durationMs)
        assertNull(request.width)
        assertNull(request.height)
    }

    @Test
    fun `validation accepts registered containers and rejects bad ones`() {
        assertEquals(VoiceValidation.Ok, VoiceValidator.validate(voice(5_000)))
        assertEquals(
            VoiceValidation.Ok,
            VoiceValidator.validate(
                RecordedVoice("w", wav(), 5_000, MediaFormat.WAV),
            ),
        )
        assertTrue(
            VoiceValidator.validate(RecordedVoice("e", ByteArray(0), 5_000)) is
                VoiceValidation.Rejected,
        )
        assertTrue(VoiceValidator.validate(voice(500)) is VoiceValidation.Rejected)
        assertTrue(VoiceValidator.validate(voice(60_001)) is VoiceValidation.Rejected)
        assertTrue(
            VoiceValidator.validate(RecordedVoice("f", byteArrayOf(1, 2, 3), 2_000)) is
                VoiceValidation.Rejected,
        )
        assertTrue(
            VoiceValidator.validate(
                RecordedVoice("g", mp4(21 * 1024 * 1024), 2_000),
            ) is VoiceValidation.Rejected,
        )
    }

    // ------------------------------------------------------------ upload

    @Test
    fun `successful upload registers voice then posts content`() = runBlocking {
        val gateway = FakeGateway()
        val states = mutableListOf<UploadState>()
        val outcome = VoiceUploader(gateway, onState = { states += it }).upload(voice(3_000))
        assertTrue(outcome is VoiceUploadOutcome.Success)
        outcome as VoiceUploadOutcome.Success
        assertEquals("media-1", outcome.mediaId)
        assertEquals(3_000L, outcome.durationMs)
        assertEquals(listOf(MediaType.VOICE), gateway.requests.map { it.mediaType })
        assertEquals(3_000L, gateway.requests.single().durationMs)
        assertEquals(listOf("voice-1-request", "voice-1-content"), gateway.keys)
        assertEquals(
            listOf(
                UploadState.Uploading,
                UploadState.Uploaded("media-1"),
            ),
            states,
        )
    }

    @Test
    fun `already available asset skips the content upload`() = runBlocking {
        val gateway = FakeGateway(availableOnRequest = true)
        val outcome = VoiceUploader(gateway).upload(voice(2_000))
        assertTrue(outcome is VoiceUploadOutcome.Success)
        outcome as VoiceUploadOutcome.Success
        assertTrue(gateway.contentCalls == 0)
    }

    @Test
    fun `validation failure sends no request`() = runBlocking {
        val gateway = FakeGateway()
        val outcome = VoiceUploader(gateway).upload(voice(200))
        assertTrue(outcome is VoiceUploadOutcome.Failure)
        assertTrue(gateway.requests.isEmpty())
        assertTrue(gateway.contentCalls == 0)
    }

    @Test
    fun `server error code surfaces and retry reuses the same keys`() = runBlocking {
        val gateway = FakeGateway(failContentWith = ApiFailure.Server(500, "OCH-5000", "boom"))
        val uploader = VoiceUploader(gateway)
        val failed = uploader.upload(voice(2_000))
        assertTrue(failed is VoiceUploadOutcome.Failure)
        failed as VoiceUploadOutcome.Failure
        assertEquals("OCH-5000", failed.code)

        gateway.failContentWith = null
        val retried = uploader.upload(voice(2_000))
        assertTrue(retried is VoiceUploadOutcome.Success)
        assertEquals(
            listOf(
                "voice-1-request", "voice-1-content",
                "voice-1-request", "voice-1-content",
            ),
            gateway.keys,
        )
    }

    // ---------------------------------------------------------- playback

    @Test
    fun `only one clip plays at a time`() {
        val playback = VoicePlaybackController()
        val first = playback.play("a", 5_000)
        assertNull(first.stopPreviousMediaId)
        val second = playback.play("b", 7_000)
        assertEquals("a", second.stopPreviousMediaId)
        assertEquals(VoicePlaybackState.Playing("b", 0, 7_000), playback.state)
    }

    @Test
    fun `pause resume and finish expose clear states`() {
        val playback = VoicePlaybackController()
        playback.play("a", 5_000)
        assertEquals(VoicePlaybackState.Paused("a", 1_200, 5_000), playback.pause(1_200))
        val resumed = playback.resume(1_200)
        assertEquals(VoicePlaybackState.Playing("a", 1_200, 5_000), resumed.state)
        assertEquals(VoicePlaybackState.Finished("a"), playback.finished())
        assertEquals(VoicePlaybackState.Idle, playback.stop())
    }

    @Test
    fun `playback failure is visible`() {
        val playback = VoicePlaybackController()
        playback.play("a", 5_000)
        assertEquals(VoicePlaybackState.Failed("a", "解码失败"), playback.fail("a", "解码失败"))
    }

    @Test
    fun `duration label is always mm colon ss`() {
        assertEquals("0:00", formatVoiceDuration(0))
        assertEquals("0:01", formatVoiceDuration(1_400))
        assertEquals("0:59", formatVoiceDuration(59_999))
        assertEquals("1:00", formatVoiceDuration(60_000))
    }

    // ----------------------------------------------------------- helpers

    private fun voice(durationMs: Long) =
        RecordedVoice("voice-1", mp4(64), durationMs)

    private fun mp4(size: Int): ByteArray {
        val bytes = ByteArray(size.coerceAtLeast(12))
        val ftyp = "ftyp".toByteArray(Charsets.US_ASCII)
        ftyp.copyInto(bytes, 4)
        return bytes
    }

    private fun wav(): ByteArray {
        val bytes = ByteArray(44)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(bytes, 8)
        return bytes
    }

    private class FakeGateway(
        private val availableOnRequest: Boolean = false,
        var failContentWith: ApiFailure? = null,
    ) : MediaGateway {
        val requests = mutableListOf<MediaUploadRequest>()
        val keys = mutableListOf<String>()
        var contentCalls = 0

        override suspend fun requestUpload(
            request: MediaUploadRequest,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> {
            requests += request
            keys += idempotencyKey
            val status = if (availableOnRequest) MediaStatus.AVAILABLE else MediaStatus.PENDING
            return ApiResult.Success(asset(request, status))
        }

        override suspend fun uploadContent(
            mediaId: String,
            bytes: ByteArray,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> {
            contentCalls += 1
            keys += idempotencyKey
            failContentWith?.let { return ApiResult.Failure(it) }
            return ApiResult.Success(
                asset(
                    MediaUploadRequest(MediaType.VOICE, MediaFormat.MP4, bytes.size.toLong(), durationMs = 2_000),
                    MediaStatus.AVAILABLE,
                    byteSize = bytes.size.toLong(),
                ),
            )
        }

        private fun asset(
            request: MediaUploadRequest,
            status: MediaStatus,
            byteSize: Long = request.byteSize,
        ) = MediaAssetView(
            mediaId = "media-1",
            mediaType = request.mediaType,
            format = request.format,
            byteSize = byteSize,
            status = status,
            createdAt = "2026-11-20T00:00:00.000Z",
            updatedAt = "2026-11-20T00:00:00.000Z",
        )
    }
}
