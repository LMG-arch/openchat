package openchat.client.android.media

import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaStatus
import openchat.contracts.model.MediaType
import openchat.contracts.model.MediaUploadRequest
import kotlin.math.min

/**
 * Voice-message client pipeline (T-P3-03 / FR-AUD-001, FR-AUD-002).
 *
 * All limits and state transitions live in this pure Kotlin file so they can
 * be unit tested on the JVM. The Android layer only executes: MediaRecorder
 * captures AAC in an MPEG_4 container, MediaPlayer plays bytes.
 *
 * Registered contract facts (media.schema.json / MediaFormat):
 * media_type = voice, formats wav | mp4, duration_ms is mandatory; the server
 * rejects a voice longer than CFG-12 (60 s) with OCH-1007 instead of trimming.
 */
object VoiceLimits {
    /** FR-AUD-001 frozen value: one recording never exceeds 60 seconds. */
    const val MAX_DURATION_MS = 60_000L

    /** A tap shorter than this carries no speech; it is discarded, not uploaded. */
    const val MIN_DURATION_MS = 1_000L

    /** CFG-11 hard limit shared with images. */
    const val SERVER_MAX_BYTES = 20L * 1024 * 1024

    /** Formats registered for media_type=voice. */
    val REGISTERED_FORMATS = setOf(MediaFormat.WAV, MediaFormat.MP4)
}

/** Microphone permission is a client-side fact; denial never blocks other screens. */
enum class MicrophoneAccess { GRANTED, DENIED }

/**
 * Platform recorder port. The Android implementation writes AAC/MPEG_4 to a
 * private cache file; the pure state machine above decides when it starts and
 * stops. [start] returns a failure message instead of throwing.
 */
interface VoiceRecorderPort {
    fun start(): String?
    fun stop(): ByteArray?
    fun cancel()
}

/**
 * Platform playback port. Progress / completion / errors come back through
 * callbacks so the UI state machine stays observable without polling.
 */
interface VoicePlayerPort {
    fun play(
        bytes: ByteArray,
        onProgress: (positionMs: Long, durationMs: Long) -> Unit,
        onCompleted: () -> Unit,
        onError: (String) -> Unit,
    ): Boolean
    fun pause()
    fun resume()
    fun stop()
}

data class VoiceEntryPlan(val enabled: Boolean, val notice: String?)

object MicrophoneAccessPolicy {
    fun plan(access: MicrophoneAccess): VoiceEntryPlan = when (access) {
        MicrophoneAccess.GRANTED -> VoiceEntryPlan(enabled = true, notice = null)
        MicrophoneAccess.DENIED -> VoiceEntryPlan(
            enabled = false,
            notice = "未授予麦克风权限，无法录音；文字、图片与其他功能仍可正常使用",
        )
    }
}

/** Why recording stopped without a usable clip. Never silently swallowed. */
enum class VoiceFailure(val message: String) {
    PERMISSION_DENIED("没有麦克风权限"),
    AUDIO_FOCUS_LOST("麦克风被其他应用占用，录音已中断"),
    INTERRUPTED("录音被系统中断"),
    STORAGE_FULL("存储空间不足，录音已停止"),
    RECORDER_ERROR("录音器启动失败"),
}

/**
 * Recording state visible to the UI. [Recording] carries the live duration so
 * the limit is always displayed, not discovered after the fact.
 */
sealed interface VoiceRecordingState {
    data object Idle : VoiceRecordingState
    data class Recording(val elapsedMs: Long) : VoiceRecordingState
    data class Ready(val durationMs: Long) : VoiceRecordingState
    data class TooShort(val elapsedMs: Long) : VoiceRecordingState
    data class Failed(val failure: VoiceFailure) : VoiceRecordingState
}

data class VoiceTick(val elapsedMs: Long, val limitReached: Boolean)

/**
 * Pure recorder state machine. Time arrives from the caller (monotonic clock)
 * so tests never sleep. At the limit the machine stops itself: it returns
 * [VoiceTick.limitReached] and becomes [VoiceRecordingState.Ready] with the
 * frozen 60 s duration; the client then stops the physical capture.
 */
class VoiceRecorderMachine {
    var state: VoiceRecordingState = VoiceRecordingState.Idle
        private set

    private var startedAtMs: Long? = null

    fun start(nowMs: Long): Boolean {
        if (startedAtMs != null) return false
        startedAtMs = nowMs
        state = VoiceRecordingState.Recording(0)
        return true
    }

    fun tick(nowMs: Long): VoiceTick {
        val started = startedAtMs ?: return VoiceTick(0, false)
        val elapsed = (nowMs - started).coerceAtLeast(0)
        if (elapsed >= VoiceLimits.MAX_DURATION_MS) {
            startedAtMs = null
            state = VoiceRecordingState.Ready(VoiceLimits.MAX_DURATION_MS)
            return VoiceTick(VoiceLimits.MAX_DURATION_MS, limitReached = true)
        }
        state = VoiceRecordingState.Recording(elapsed)
        return VoiceTick(elapsed, limitReached = false)
    }

    fun stop(nowMs: Long): VoiceRecordingState {
        val started = startedAtMs ?: return state
        startedAtMs = null
        val elapsed = min((nowMs - started).coerceAtLeast(0), VoiceLimits.MAX_DURATION_MS)
        state = if (elapsed < VoiceLimits.MIN_DURATION_MS) {
            VoiceRecordingState.TooShort(elapsed)
        } else {
            VoiceRecordingState.Ready(elapsed)
        }
        return state
    }

    fun cancel(): VoiceRecordingState {
        startedAtMs = null
        state = VoiceRecordingState.Idle
        return state
    }

    fun fail(failure: VoiceFailure): VoiceRecordingState {
        startedAtMs = null
        state = VoiceRecordingState.Failed(failure)
        return state
    }

    /** Acknowledge a terminal state so the controls return to idle. */
    fun reset() {
        startedAtMs = null
        state = VoiceRecordingState.Idle
    }
}

/** A captured clip before upload. Bytes never reach message text. */
data class RecordedVoice(
    val id: String,
    val bytes: ByteArray,
    val durationMs: Long,
    val format: MediaFormat = MediaFormat.MP4,
) {
    override fun equals(other: Any?): Boolean = other is RecordedVoice && id == other.id
    override fun hashCode(): Int = id.hashCode()
}

sealed interface VoiceValidation {
    data object Ok : VoiceValidation
    data class Rejected(val message: String) : VoiceValidation
}

object VoiceValidator {
    /**
     * Pre-upload checks mirroring the server: empty / too short / too long /
     * unregistered format / over CFG-11 are refused locally so a doomed
     * request is never sent. The server re-measures the real container.
     */
    fun validate(voice: RecordedVoice): VoiceValidation {
        if (voice.bytes.isEmpty()) return rejected("录音内容为空")
        if (voice.durationMs < VoiceLimits.MIN_DURATION_MS) return rejected("录音过短")
        if (voice.durationMs > VoiceLimits.MAX_DURATION_MS) {
            return rejected("录音超过 60 秒上限")
        }
        if (voice.format !in VoiceLimits.REGISTERED_FORMATS) {
            return rejected("契约未登记的语音封装格式")
        }
        if (voice.bytes.size.toLong() > VoiceLimits.SERVER_MAX_BYTES) {
            return rejected("录音超过 20 MB 上限")
        }
        if (!looksLikeRegisteredContainer(voice.format, voice.bytes)) {
            return rejected("录音内容与封装格式不符")
        }
        return VoiceValidation.Ok
    }

    private fun rejected(message: String): VoiceValidation.Rejected =
        VoiceValidation.Rejected(message)

    /** WAV: RIFF....WAVE; MP4: box size + "ftyp" at offset 4. */
    fun looksLikeRegisteredContainer(format: MediaFormat, bytes: ByteArray): Boolean = when (format) {
        MediaFormat.WAV -> bytes.size >= 12 &&
            String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"
        MediaFormat.MP4 -> bytes.size >= 12 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp"
        else -> false
    }
}

/** Builds the registered voice upload request; width / height stay null. */
fun voiceUploadRequest(voice: RecordedVoice): MediaUploadRequest =
    MediaUploadRequest(
        mediaType = MediaType.VOICE,
        format = voice.format,
        byteSize = voice.bytes.size.toLong(),
        durationMs = voice.durationMs,
    )

sealed interface VoiceUploadOutcome {
    data class Success(val mediaId: String, val durationMs: Long) : VoiceUploadOutcome
    data class Failure(val code: String?, val message: String) : VoiceUploadOutcome
}

/**
 * Two registered media write routes, same idempotency discipline as images:
 * a retry reuses the same keys so a lost response can never create a second
 * asset, and an already available asset skips the content upload.
 */
class VoiceUploader(
    private val gateway: MediaGateway,
    private val keyFactory: (String, String) -> String = { id, phase -> "$id-$phase" },
    private val onState: (UploadState) -> Unit = {},
) {
    suspend fun upload(voice: RecordedVoice): VoiceUploadOutcome {
        when (val validation = VoiceValidator.validate(voice)) {
            is VoiceValidation.Rejected -> {
                onState(UploadState.Failed(null, validation.message))
                return VoiceUploadOutcome.Failure(null, validation.message)
            }
            VoiceValidation.Ok -> Unit
        }
        onState(UploadState.Uploading)
        val requested = gateway.requestUpload(
            voiceUploadRequest(voice),
            keyFactory(voice.id, "request"),
        )
        val pending = when (requested) {
            is ApiResult.Failure -> return fail(requested.error)
            is ApiResult.Success -> requested.value
        }
        if (pending.status == MediaStatus.AVAILABLE) {
            return succeed(pending, voice)
        }
        val uploaded = gateway.uploadContent(
            mediaId = pending.mediaId,
            bytes = voice.bytes,
            idempotencyKey = keyFactory(voice.id, "content"),
        )
        return when (uploaded) {
            is ApiResult.Failure -> fail(uploaded.error)
            is ApiResult.Success -> succeed(uploaded.value, voice)
        }
    }

    private fun succeed(asset: MediaAssetView, voice: RecordedVoice): VoiceUploadOutcome {
        if (asset.status != MediaStatus.AVAILABLE) {
            return fail(null, "媒体未进入 available（${asset.status}）")
        }
        if (asset.byteSize != voice.bytes.size.toLong()) {
            return fail(null, "服务端实测字节数与本地不一致")
        }
        onState(UploadState.Uploaded(asset.mediaId))
        return VoiceUploadOutcome.Success(asset.mediaId, voice.durationMs)
    }

    private fun fail(error: ApiFailure): VoiceUploadOutcome =
        fail(error.code(), error.message)

    private fun fail(code: String?, message: String): VoiceUploadOutcome {
        onState(UploadState.Failed(code, message))
        return VoiceUploadOutcome.Failure(code, message)
    }
}

/** A message to send once the voice asset is available. */
data class VoiceSendStep(val mediaId: String) {
    fun toRequest(): openchat.contracts.model.ConversationSendMessageRequest =
        openchat.contracts.model.ConversationSendMessageRequest(mediaId = mediaId)
}

/**
 * Playback state. Only one clip may play at a time (FR-AUD-003); starting a
 * different clip reports the previous media id so the caller can stop it.
 */
sealed interface VoicePlaybackState {
    data object Idle : VoicePlaybackState
    data class Playing(val mediaId: String, val positionMs: Long, val durationMs: Long) :
        VoicePlaybackState
    data class Paused(val mediaId: String, val positionMs: Long, val durationMs: Long) :
        VoicePlaybackState
    data class Finished(val mediaId: String) : VoicePlaybackState
    data class Failed(val mediaId: String, val message: String) : VoicePlaybackState
}

data class PlaybackTransition(
    val state: VoicePlaybackState,
    /** Non-null when the caller must stop this previously playing clip. */
    val stopPreviousMediaId: String? = null,
)

class VoicePlaybackController {
    var state: VoicePlaybackState = VoicePlaybackState.Idle
        private set

    fun play(mediaId: String, durationMs: Long, positionMs: Long = 0): PlaybackTransition {
        val previous = activeMediaId()
        state = VoicePlaybackState.Playing(mediaId, positionMs, durationMs)
        return PlaybackTransition(state, stopPreviousMediaId = previous?.takeIf { it != mediaId })
    }

    fun pause(positionMs: Long): VoicePlaybackState {
        val current = state as? VoicePlaybackState.Playing ?: return state
        state = VoicePlaybackState.Paused(current.mediaId, positionMs, current.durationMs)
        return state
    }

    fun resume(positionMs: Long): PlaybackTransition {
        val current = state as? VoicePlaybackState.Paused ?: return PlaybackTransition(state)
        state = VoicePlaybackState.Playing(current.mediaId, positionMs, current.durationMs)
        return PlaybackTransition(state)
    }

    fun finished(): VoicePlaybackState {
        val mediaId = activeMediaId() ?: return state
        state = VoicePlaybackState.Finished(mediaId)
        return state
    }

    fun fail(mediaId: String, message: String): VoicePlaybackState {
        // A failure belongs to the clip that produced it (D-A-373). A late
        // failure from a clip the user has since replaced must not turn the
        // clip now playing into a failed one.
        val activeId = activeMediaId()
        val owned = activeId == mediaId ||
            (state as? VoicePlaybackState.Finished)?.mediaId == mediaId
        if (!owned) return state
        state = VoicePlaybackState.Failed(mediaId, message)
        return state
    }

    fun stop(): VoicePlaybackState {
        state = VoicePlaybackState.Idle
        return state
    }

    private fun activeMediaId(): String? = when (val current = state) {
        is VoicePlaybackState.Playing -> current.mediaId
        is VoicePlaybackState.Paused -> current.mediaId
        else -> null
    }
}

/** Human-readable duration for controls: 1 → "0:01", 65 000 → "1:05". */
fun formatVoiceDuration(durationMs: Long): String {
    val totalSeconds = (durationMs.coerceAtLeast(0) / 1000)
    return "${totalSeconds / 60}:${(totalSeconds % 60).toString().padStart(2, '0')}"
}
