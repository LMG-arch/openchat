package openchat.core.media

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * 媒体实际类型复核器测试（T-P3-01 / FR-MED-001 / 规格 I.5 服务端必须复核）：
 * 以合成容器字节验证魔数判定与尺寸 / 时长解析的权威值（不采信客户端自报），
 * 伪造封装（声明与实际不符）与损坏 / 截断文件一律 OCH-1006。
 */
class MediaInspectorTest {

    // ---------- 合成容器字节构造（只构造解析器需要的结构，其余字段填零） ----------

    private fun jpegBytes(width: Int, height: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
        out.write("JFIF\u0000".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00))
        out.write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08))
        out.write(byteArrayOf((height shr 8).toByte(), height.toByte()))
        out.write(byteArrayOf((width shr 8).toByte(), width.toByte()))
        out.write(
            byteArrayOf(0x03, 0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01),
        )
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun pngBytes(width: Long, height: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf((width shr 24).toByte(), (width shr 16).toByte(), (width shr 8).toByte(), width.toByte()))
        out.write(byteArrayOf((height shr 24).toByte(), (height shr 16).toByte(), (height shr 8).toByte(), height.toByte()))
        out.write(byteArrayOf(0x08, 0x02, 0x00, 0x00, 0x00))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x00)) // CRC（解析器不校验）
        return out.toByteArray()
    }

    private fun webpBytes(canvasWidth: Long, canvasHeight: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x1E, 0x00, 0x00, 0x00)) // RIFF size 30
        out.write("WEBP".toByteArray(Charsets.US_ASCII))
        out.write("VP8X".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x0A, 0x00, 0x00, 0x00))
        // chunk 体 10 字节：flags 1B + reserved 3B + canvas width-1 3B + canvas height-1 3B
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x00))
        val w1 = canvasWidth - 1
        val h1 = canvasHeight - 1
        out.write(
            byteArrayOf(
                (w1 and 0xFF).toByte(), ((w1 shr 8) and 0xFF).toByte(), ((w1 shr 16) and 0xFF).toByte(),
                (h1 and 0xFF).toByte(), ((h1 shr 8) and 0xFF).toByte(), ((h1 shr 16) and 0xFF).toByte(),
            ),
        )
        return out.toByteArray()
    }

    /** 16bit PCM 单声道 8000Hz（byteRate 16000B/s），静音 payload。 */
    private fun wavBytes(dataLength: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val riffSize = 36 + dataLength
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (riffSize and 0xFF).toByte(), ((riffSize shr 8) and 0xFF).toByte(),
                ((riffSize shr 16) and 0xFF).toByte(), ((riffSize shr 24) and 0xFF).toByte(),
            ),
        )
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x10, 0x00, 0x00, 0x00))
        val byteRate = 16000
        out.write(
            byteArrayOf(
                0x01, 0x00, // PCM
                0x01, 0x00, // 单声道
                (8000 and 0xFF).toByte(), ((8000 shr 8) and 0xFF).toByte(), 0x00, 0x00,
                (byteRate and 0xFF).toByte(), ((byteRate shr 8) and 0xFF).toByte(), 0x00, 0x00,
                0x02, 0x00, 0x10, 0x00,
            ),
        )
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (dataLength and 0xFF).toByte(), ((dataLength shr 8) and 0xFF).toByte(),
                ((dataLength shr 16) and 0xFF).toByte(), ((dataLength shr 24) and 0xFF).toByte(),
            ),
        )
        out.write(ByteArray(dataLength))
        return out.toByteArray()
    }

    /** v0 mvhd：timescale 1000、duration = mvhdDuration，静音样本留空。 */
    private fun mp4Bytes(mvhdDuration: Long, timescale: Long = 1000L): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(
            byteArrayOf(0x00, 0x00, 0x00, 0x18),
        )
        out.write("ftyp".toByteArray(Charsets.US_ASCII))
        out.write("isom".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x00, 0x00, 0x02, 0x00))
        out.write("isom".toByteArray(Charsets.US_ASCII))
        out.write("mp42".toByteArray(Charsets.US_ASCII))
        val mvhdBodySize = 24
        val mvhdSize = 8 + mvhdBodySize
        val moovSize = 8 + mvhdSize
        out.write(
            byteArrayOf(
                (moovSize shr 24).toByte(), (moovSize shr 16).toByte(), (moovSize shr 8).toByte(), moovSize.toByte(),
            ),
        )
        out.write("moov".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (mvhdSize shr 24).toByte(), (mvhdSize shr 16).toByte(), (mvhdSize shr 8).toByte(), mvhdSize.toByte(),
            ),
        )
        out.write("mvhd".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                0x00, 0x00, 0x00, 0x00, // version 0 + flags
                0x00, 0x00, 0x00, 0x00, // creation
                0x00, 0x00, 0x00, 0x00, // modification
            ),
        )
        out.write(
            byteArrayOf(
                (timescale shr 24).toByte(), (timescale shr 16).toByte(), (timescale shr 8).toByte(), timescale.toByte(),
            ),
        )
        out.write(
            byteArrayOf(
                (mvhdDuration shr 24).toByte(), (mvhdDuration shr 16).toByte(),
                (mvhdDuration shr 8).toByte(), mvhdDuration.toByte(),
            ),
        )
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x00)) // rate 1.0（补足 body 到 24B）
        return out.toByteArray()
    }

    // ---------- image：尺寸为服务端权威值 ----------

    @Test
    fun `parses jpeg png webp dimensions and rejects forged or corrupted content`() {
        MediaInspector.verify(jpegBytes(320, 240), "jpeg").let {
            it.format shouldBe "jpeg"
            it.width shouldBe 320L
            it.height shouldBe 240L
            it.durationMs shouldBe null
        }
        MediaInspector.verify(pngBytes(1024L, 768L), "png").let {
            it.width shouldBe 1024L
            it.height shouldBe 768L
        }
        MediaInspector.verify(webpBytes(640L, 480L), "webp").let {
            it.width shouldBe 640L
            it.height shouldBe 480L
        }
        // 伪造封装：声明 png 实为 jpeg（魔数不符 OCH-1006，计划书 5.2 伪造类型被拒）
        shouldThrow<MediaTypeNotSupportedException> { MediaInspector.verify(jpegBytes(320, 240), "png") }
        // 截断 / 损坏：PNG 头被破坏
        val corrupted = pngBytes(10L, 10L).also { it[0] = 0x00 }
        shouldThrow<MediaTypeNotSupportedException> { MediaInspector.verify(corrupted, "png") }
        // 空内容
        shouldThrow<MediaTypeNotSupportedException> { MediaInspector.verify(ByteArray(0), "jpeg") }
    }

    // ---------- voice：时长为服务端权威值 ----------

    @Test
    fun `parses wav and mp4 durations and rejects forged containers`() {
        // 16000B/s，data 32000B → 恰好 2s
        MediaInspector.verify(wavBytes(32000), "wav").let {
            it.format shouldBe "wav"
            it.durationMs shouldBe 2000L
            it.width shouldBe null
            it.height shouldBe null
        }
        MediaInspector.verify(mp4Bytes(mvhdDuration = 3500L), "mp4").let {
            it.durationMs shouldBe 3500L
        }
        shouldThrow<MediaTypeNotSupportedException> { MediaInspector.verify(wavBytes(32000), "mp4") }
        // 损坏：fmt 块采样率字段被破坏（byteRate 0）
        val broken = wavBytes(32000).also {
            it[28] = 0x00; it[29] = 0x00; it[30] = 0x00; it[31] = 0x00
        }
        shouldThrow<MediaTypeNotSupportedException> { MediaInspector.verify(broken, "wav") }
        // 未登记封装格式
        shouldThrow<MediaTypeNotSupportedException> { MediaInspector.verify(ByteArray(4), "gif") }
    }
}
