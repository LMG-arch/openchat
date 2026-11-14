package openchat.core.media

/**
 * 媒体实际类型复核器（FR-MED-001 校验媒体实际类型 / 尺寸 / 时长；计划书 5.2 媒体批次判据
 * 「伪造类型与越权访问被拒」）。按魔数字节判定实际封装（不采信客户端声明的 Content-Type /
 * format 字段），并从字节内容解析图片尺寸与语音时长（规格 I.5：服务端必须复核）。
 *
 * 契约登记格式（MediaFormat / T-P3-01）：image 取 jpeg / png / webp，voice 取 wav / mp4
 * （Android MediaRecorder MPEG_4 输出即 mp4 容器）。纯函数，无 IO 依赖。
 */
object MediaInspector {

    /** 解析结果：实际封装格式与媒体事实（image → 尺寸；voice → 时长）。 */
    data class Facts(
        val format: String,
        val width: Long?,
        val height: Long?,
        val durationMs: Long?,
    )

    /**
     * 校验 [content] 的实际封装为 [declaredFormat] 并解析媒体事实。
     * 实际封装与声明不符、或无法从内容解析所需事实（损坏 / 截断文件）→
     * [MediaTypeNotSupportedException]（OCH-1006）。
     */
    fun verify(content: ByteArray, declaredFormat: String): Facts =
        when (declaredFormat) {
            "jpeg" -> imageFacts(declaredFormat, jpegDimensions(content))
            "png" -> imageFacts(declaredFormat, pngDimensions(content))
            "webp" -> imageFacts(declaredFormat, webpDimensions(content))
            "wav" -> {
                val duration = wavDurationMs(content)
                    ?: throw MediaTypeNotSupportedException("实际封装与声明不符或无法解析语音时长（OCH-1006）")
                Facts(declaredFormat, null, null, duration)
            }
            "mp4" -> {
                val duration = mp4DurationMs(content)
                    ?: throw MediaTypeNotSupportedException("实际封装与声明不符或无法解析语音时长（OCH-1006）")
                Facts(declaredFormat, null, null, duration)
            }
            else -> throw MediaTypeNotSupportedException("契约未登记的封装格式: $declaredFormat（OCH-1006）")
        }

    /** image 事实装配：尺寸必须可解析且为正（无法解析 = 损坏 / 伪造，OCH-1006）。 */
    private fun imageFacts(format: String, dims: Pair<Long, Long>?): Facts {
        val (width, height) = dims
            ?: throw MediaTypeNotSupportedException("实际封装与声明不符或无法解析图像尺寸（OCH-1006）: $format")
        if (width <= 0 || height <= 0) {
            throw MediaTypeNotSupportedException("图像尺寸非法（OCH-1006）: ${width}x$height")
        }
        return Facts(format, width, height, null)
    }

    // ---- JPEG：SOI(FF D8 FF) + 段扫描找 SOF（SOF0—SOF15 排除 DHT/JPG/DAC），精度 1 像素 ----

    private fun jpegDimensions(content: ByteArray): Pair<Long, Long>? {
        if (content.size < 4 || content[0] != 0xFF.toByte() || content[1] != 0xD8.toByte() ||
            content[2] != 0xFF.toByte()
        ) {
            return null
        }
        var offset = 2
        while (offset + 9 <= content.size) {
            if (content[offset] != 0xFF.toByte()) return null
            var marker = content[offset + 1].toInt() and 0xFF
            if (marker == 0xFF) { // 填充字节，跳过
                offset += 1
                continue
            }
            if (marker == 0xD8 || (marker in 0xD0..0xD7)) { // SOI / RSTn 无长度段
                offset += 2
                continue
            }
            if (offset + 4 > content.size) return null
            val length = ((content[offset + 2].toInt() and 0xFF) shl 8) or (content[offset + 3].toInt() and 0xFF)
            // SOF0—SOF15（C0—CF），排除 DHT(C4)、JPG(C8)、DAC(CC)
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                if (offset + 9 > content.size) return null
                val height = ((content[offset + 5].toInt() and 0xFF) shl 8) or (content[offset + 6].toInt() and 0xFF)
                val width = ((content[offset + 7].toInt() and 0xFF) shl 8) or (content[offset + 8].toInt() and 0xFF)
                return width.toLong() to height.toLong()
            }
            offset += 2 + length
        }
        return null
    }

    // ---- PNG：签名 + IHDR（宽高固定在 16—24 字节） ----

    private fun pngDimensions(content: ByteArray): Pair<Long, Long>? {
        val signature = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )
        if (content.size < 24 || !content.copyOfRange(0, 8).contentEquals(signature)) return null
        val width = readUInt32(content, 16) ?: return null
        val height = readUInt32(content, 20) ?: return null
        return width to height
    }

    // ---- WebP：RIFF....WEBP + VP8X（canvas size）/VP8/VP8L 三种位图块 ----

    private fun webpDimensions(content: ByteArray): Pair<Long, Long>? {
        if (content.size < 30 || String(content, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(content, 8, 4, Charsets.US_ASCII) != "WEBP"
        ) {
            return null
        }
        val chunk = String(content, 12, 4, Charsets.US_ASCII)
        return when (chunk) {
            "VP8X" -> {
                // canvas width-1 / height-1 各 3 字节小端（偏移 24 / 27）
                val w = (content[24].toLong() and 0xFF) or
                    ((content[25].toLong() and 0xFF) shl 8) or ((content[26].toLong() and 0xFF) shl 16)
                val h = (content[27].toLong() and 0xFF) or
                    ((content[28].toLong() and 0xFF) shl 8) or ((content[29].toLong() and 0xFF) shl 16)
                (w + 1) to (h + 1)
            }
            "VP8 " -> {
                // 关键帧起始码 9D 01 2A，宽高 14bit（偏移 26 / 28）
                if (content.size < 30 || content[23] != 0x9D.toByte() || content[24] != 0x01.toByte() ||
                    content[25] != 0x2A.toByte()
                ) {
                    null
                } else {
                    val w = readUInt16LE(content, 26) and 0x3FFF
                    val h = readUInt16LE(content, 28) and 0x3FFF
                    w.toLong() to h.toLong()
                }
            }
            "VP8L" -> {
                // 位流签名 0x2F，14bit 宽 / 14bit 高（偏移 21 起 4 字节）
                if (content.size < 25 || content[20] != 0x2F.toByte()) null else {
                    val bits = ((content[21].toLong() and 0xFF)) or ((content[22].toLong() and 0xFF) shl 8) or
                        ((content[23].toLong() and 0xFF) shl 16) or ((content[24].toLong() and 0xFF) shl 24)
                    val w = (bits and 0x3FFF) + 1
                    val h = ((bits shr 14) and 0x3FFF) + 1
                    w to h
                }
            }
            else -> null
        }
    }

    // ---- WAV：RIFF....WAVE + fmt 块（采样率 / 位宽 / 声道）+ data 块长度 → 毫秒 ----

    private fun wavDurationMs(content: ByteArray): Long? {
        if (content.size < 44 || String(content, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(content, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return null
        }
        var offset = 12
        var byteRate = 0L
        var dataLength = -1L
        while (offset + 8 <= content.size) {
            val chunkId = String(content, offset, 4, Charsets.US_ASCII)
            val chunkLen = readUInt32LE(content, offset + 4) ?: return null
            when (chunkId) {
                "fmt " -> {
                    if (offset + 16 + 8 > content.size) return null
                    byteRate = readUInt32LE(content, offset + 16) ?: return null
                }
                "data" -> dataLength = chunkLen
            }
            offset = (offset + 8 + chunkLen + (chunkLen % 2)).toInt() // RIFF 块按偶数对齐
            if (dataLength >= 0 && byteRate > 0) break
        }
        if (dataLength < 0 || byteRate <= 0) return null
        return (dataLength * 1000 / byteRate)
    }

    // ---- MP4：ISO BMFF box 扫描取 moov/mvhd（timescale + duration → 毫秒） ----

    private fun mp4DurationMs(content: ByteArray): Long? {
        return findBox(content, 0, content.size.toLong(), "moov")?.let { moovRange ->
            findBox(content, moovRange.first, moovRange.second, "mvhd")?.let { mvhdRange ->
                val start = mvhdRange.first.toInt()
                if (mvhdRange.second - mvhdRange.first < 24) return null
                val version = content[start].toInt() and 0xFF
                if (version == 1) {
                    if (mvhdRange.second - mvhdRange.first < 32) return null
                    val timescale = readUInt32(content, start + 20) ?: return null
                    val duration = readUInt64(content, start + 24) ?: return null
                    if (timescale <= 0) return null
                    duration * 1000 / timescale
                } else {
                    val timescale = readUInt32(content, start + 12) ?: return null
                    val duration = readUInt32(content, start + 16) ?: return null
                    if (timescale <= 0) return null
                    duration * 1000 / timescale
                }
            }
        }
    }

    /** 在 [start, end) 范围内迭代 ISO BMFF box，返回 [type] 的 [boxBodyStart, boxEnd)。 */
    private fun findBox(
        content: ByteArray,
        start: Long,
        end: Long,
        type: String,
    ): Pair<Long, Long>? {
        var offset = start
        while (offset + 8 <= end) {
            val size = readUInt32(content, offset.toInt()) ?: return null
            val boxType = String(content, offset.toInt() + 4, 4, Charsets.US_ASCII)
            val headerSize = 8
            if (size == 0L) { // box 延伸到文件末尾
                if (boxType == type) return (offset + headerSize) to end
                return null
            }
            if (size == 1L) { // 64 位 largesize
                val large = readUInt64(content, offset.toInt() + 8) ?: return null
                if (boxType == type) return (offset + 16) to (offset + large)
                offset += large
                continue
            }
            if (size < headerSize) return null
            if (boxType == type) return (offset + headerSize) to (offset + size)
            offset += size
        }
        return null
    }

    private fun readUInt32(content: ByteArray, offset: Int): Long? {
        if (offset < 0 || offset + 4 > content.size) return null
        return ((content[offset].toLong() and 0xFF) shl 24) or
            ((content[offset + 1].toLong() and 0xFF) shl 16) or
            ((content[offset + 2].toLong() and 0xFF) shl 8) or
            (content[offset + 3].toLong() and 0xFF)
    }

    private fun readUInt64(content: ByteArray, offset: Int): Long? {
        val high = readUInt32(content, offset) ?: return null
        val low = readUInt32(content, offset + 4) ?: return null
        return (high shl 32) or low
    }

    private fun readUInt16LE(content: ByteArray, offset: Int): Long {
        return ((content[offset].toLong() and 0xFF)) or ((content[offset + 1].toLong() and 0xFF) shl 8)
    }

    private fun readUInt32LE(content: ByteArray, offset: Int): Long? {
        if (offset < 0 || offset + 4 > content.size) return null
        return ((content[offset + 3].toLong() and 0xFF) shl 24) or
            ((content[offset + 2].toLong() and 0xFF) shl 16) or
            ((content[offset + 1].toLong() and 0xFF) shl 8) or
            (content[offset].toLong() and 0xFF)
    }
}
