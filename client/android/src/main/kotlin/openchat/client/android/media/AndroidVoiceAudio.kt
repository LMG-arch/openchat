package openchat.client.android.media

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File

/**
 * Android executor for [VoiceRecorderMachine] (T-P3-03). Every limit lives in
 * the pure machine; this class only drives MediaRecorder and hands back bytes.
 *
 * The container is MPEG_4 (`.m4a`) with AAC audio, which is one of the two
 * formats registered for media_type=voice in the contract.
 */
class AndroidVoiceRecorder(private val context: Context) : VoiceRecorderPort {
    private var recorder: MediaRecorder? = null
    private var target: File? = null

    override fun start(): String? {
        cancel()
        val file = try {
            File.createTempFile("voice-", ".m4a", context.cacheDir)
        } catch (error: Exception) {
            return error.message ?: "无法创建录音临时文件"
        }
        val created = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
        } catch (error: Exception) {
            file.delete()
            return error.message ?: "录音器启动失败"
        }
        return try {
            created.setAudioSource(MediaRecorder.AudioSource.MIC)
            created.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            created.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            created.setAudioEncodingBitRate(64_000)
            created.setAudioSamplingRate(44_100)
            created.setOutputFile(file.absolutePath)
            created.prepare()
            created.start()
            recorder = created
            target = file
            null
        } catch (error: Exception) {
            runCatching { created.release() }
            file.delete()
            error.message ?: "麦克风不可用或录音器启动失败"
        }
    }

    /** Null means the platform refused to finalize (for example a very short take). */
    override fun stop(): ByteArray? {
        val current = recorder ?: return null
        recorder = null
        val file = target
        target = null
        val finalized = try {
            current.stop()
            true
        } catch (error: RuntimeException) {
            false
        } finally {
            runCatching { current.release() }
        }
        if (!finalized) {
            file?.delete()
            return null
        }
        val bytes = try {
            file?.takeIf { it.exists() }?.readBytes()
        } catch (error: Exception) {
            null
        }
        file?.delete()
        return bytes
    }

    override fun cancel() {
        val current = recorder
        recorder = null
        if (current != null) {
            runCatching { current.stop() }
            runCatching { current.release() }
        }
        target?.delete()
        target = null
    }
}

/**
 * D-A-524: write playback bytes into a temp file and immediately delete the
 * temp file if writing fails (e.g. disk full) so empty files never accumulate
 * in `cacheDir`.
 */
internal fun writeTempClip(
    cacheDir: File,
    bytes: ByteArray,
    writer: (File, ByteArray) -> Unit = File::writeBytes,
): File {
    val source = File.createTempFile("voice-play-", ".m4a", cacheDir)
    try {
        writer(source, bytes)
        return source
    } catch (error: Exception) {
        source.delete()
        throw error
    }
}

/**
 * Android executor for [VoicePlaybackController]: MediaPlayer from a private
 * temporary file, because the contract delivers bytes, not a public URI.
 * Only one clip plays at a time; the controller tells the caller to stop the
 * previous one and this port has exactly one active player.
 */
class AndroidVoicePlayer(private val context: Context) : VoicePlayerPort {
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var file: File? = null
    private var progress: Runnable? = null
    private var onProgressRef: ((Long, Long) -> Unit)? = null

    override fun play(
        bytes: ByteArray,
        onProgress: (positionMs: Long, durationMs: Long) -> Unit,
        onCompleted: () -> Unit,
        onError: (String) -> Unit,
    ): Boolean {
        stop()
        val source = try {
            writeTempClip(context.cacheDir, bytes)
        } catch (error: Exception) {
            onError(error.message ?: "无法准备播放文件")
            return false
        }
        handler.post {
            releaseActivePlayer()
            var created: MediaPlayer? = null
            try {
                val mediaPlayer = MediaPlayer()
                created = mediaPlayer
                mediaPlayer.setDataSource(source.absolutePath)
                mediaPlayer.setOnCompletionListener {
                    releaseActivePlayer()
                    onCompleted()
                }
                mediaPlayer.setOnErrorListener { _, _, _ ->
                    releaseActivePlayer()
                    onError("录音播放失败")
                    true
                }
                mediaPlayer.prepare()
                mediaPlayer.start()
                player = mediaPlayer
                file = source
                onProgressRef = onProgress
                startProgress()
            } catch (error: Exception) {
                runCatching { created?.release() }
                source.delete()
                onError(error.message ?: "录音播放失败")
            }
        }
        return true
    }

    override fun pause() {
        handler.post {
            stopProgress()
            runCatching { player?.takeIf { it.isPlaying }?.pause() }
        }
    }

    override fun resume() {
        handler.post {
            runCatching {
                player?.start()
                startProgress()
            }
        }
    }

    override fun stop() {
        handler.post { releaseActivePlayer() }
    }

    /** D-A-524: single cleanup boundary for stop, completion and error paths. */
    private fun releaseActivePlayer() {
        stopProgress()
        onProgressRef = null
        player?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        player = null
        file?.delete()
        file = null
    }

    fun currentPositionMs(): Long = runCatching { player?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)

    private fun startProgress() {
        stopProgress()
        val tick = object : Runnable {
            override fun run() {
                val active = player ?: return
                val duration = runCatching { active.duration.toLong() }.getOrDefault(0L)
                if (duration > 0) {
                    onProgressRef?.invoke(active.currentPosition.toLong(), duration)
                }
                handler.postDelayed(this, 200)
            }
        }
        progress = tick
        handler.postDelayed(tick, 200)
    }

    private fun stopProgress() {
        progress?.let { handler.removeCallbacks(it) }
        progress = null
    }
}
