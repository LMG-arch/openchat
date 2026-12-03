package openchat.client.android.media

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/**
 * D-A-524: 媒体宿主资源生命周期与有界读取判据。
 */
class MediaHostResourceGuardTest {
    private fun sourceFile(name: String): String {
        val candidates = listOf(
            File("src/main/kotlin/openchat/client/android/media/$name"),
            File("client/android/src/main/kotlin/openchat/client/android/media/$name"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("unable to locate $name from ${File(".").absolutePath}")
        return stripComments(file.readText(Charsets.UTF_8))
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            if (i + 1 < source.length && source[i] == '/' && source[i + 1] == '/') {
                while (i < source.length && source[i] != '\n') i++
            } else if (i + 1 < source.length && source[i] == '/' && source[i + 1] == '*') {
                i += 2
                while (i + 1 < source.length && !(source[i] == '*' && source[i + 1] == '/')) i++
                i += 2
            } else {
                out.append(source[i])
                i++
            }
        }
        return out.toString()
    }

    @Test
    fun `AndroidImageIntake never calls unbounded readBytes and recycles intermediate bitmaps`() {
        val code = sourceFile("AndroidImageIntake.kt")
        code.contains("it.readBytes()").shouldBeFalse()
        code.contains("readBoundedBytes(").shouldBeTrue()
        code.contains(".recycle()").shouldBeTrue()
    }

    @Test
    fun `AndroidVoicePlayer releases MediaPlayer on prepare failure and clears progress callbacks on pause and stop`() {
        val code = sourceFile("AndroidVoiceAudio.kt")
        val playerSection = code.substringAfter("class AndroidVoicePlayer")
        playerSection shouldContain "created?.release()"
        playerSection shouldContain "onProgressRef = null"
        val pauseBody = playerSection.substringAfter("override fun pause()").substringBefore("override fun resume()")
        pauseBody shouldContain "stopProgress()"
        val completionBody = playerSection.substringAfter("setOnCompletionListener").substringBefore("setOnErrorListener")
        completionBody shouldContain "releaseActivePlayer()"
        val errorBody = playerSection.substringAfter("setOnErrorListener").substringBefore("mediaPlayer.prepare()")
        errorBody shouldContain "releaseActivePlayer()"
    }

    @Test
    fun `readBoundedBytes stops early without reading an oversized stream into memory`() {
        var bytesConsumed = 0
        val hugeStream = object : InputStream() {
            override fun read(): Int {
                bytesConsumed++
                return 0x41
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val chunk = minOf(len, 4096)
                b.fill(0x41, off, off + chunk)
                bytesConsumed += chunk
                return chunk
            }
        }
        val outcome = AndroidImageIntake.readBoundedBytes(hugeStream, maxBytes = 8 * 1024)
        outcome shouldBe AndroidImageIntake.BoundedRead.TooLarge
        // 超过 8 KiB 后必须立即中止，不得无限消费流
        bytesConsumed shouldBeLessThanOrEqual 16 * 1024
    }

    @Test
    fun `readBoundedBytes accepts a stream whose size equals maxBytes exactly`() {
        val payload = ByteArray(1024) { (it % 127).toByte() }
        val outcome = AndroidImageIntake.readBoundedBytes(ByteArrayInputStream(payload), maxBytes = 1024)
        (outcome as AndroidImageIntake.BoundedRead.Ok).bytes.contentEquals(payload).shouldBeTrue()
    }

    @Test
    fun `writeTempClip deletes the created temp file when writing fails`() {
        val dir = Files.createTempDirectory("och-da524-").toFile()
        try {
            shouldThrow<IOException> {
                writeTempClip(dir, byteArrayOf(1, 2, 3)) { _, _ -> throw IOException("disk full") }
            }
            dir.listFiles().orEmpty().size shouldBe 0
        } finally {
            dir.deleteRecursively()
        }
    }
}
