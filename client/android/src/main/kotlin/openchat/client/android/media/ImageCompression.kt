package openchat.client.android.media

import openchat.contracts.model.MediaFormat
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Pure compression planning. The Android layer only executes the returned
 * plan (decode, scale, re-encode); all limits and the quality ladder live here
 * so they can be unit-tested on the JVM.
 *
 * Registered image formats are JPEG / PNG / WebP (media.schema.json). GIF and
 * anything unknown is rejected locally instead of being sent and refused by
 * the server. JPEG / WebP are re-encoded as JPEG; PNG keeps its lossless
 * container so transparency is not silently flattened.
 */
object ImageCompression {
    /** Long-edge cap; larger images are downscaled before upload. */
    const val MAX_LONG_EDGE = 2048

    /** Soft target: client-side budget before a re-encode is considered. */
    const val SOFT_TARGET_BYTES = 1_048_576L

    /** CFG-11 default hard limit; a larger source is refused before any request. */
    const val SERVER_MAX_BYTES = 20L * 1024 * 1024

    val QUALITY_STEPS = listOf(85, 70, 55, 40)

    private const val JPG_REFERENCE_QUALITY = 85

    data class Plan(
        val outputFormat: MediaFormat,
        val targetWidth: Int,
        val targetHeight: Int,
        /** JPEG/WebP quality; PNG uses 100 (lossless). */
        val quality: Int,
        val estimatedBytes: Long,
        /** False means the original bytes may be uploaded untouched. */
        val needsRecompress: Boolean,
    )

    sealed interface Decision {
        data class Ok(val plan: Plan) : Decision
        data class Rejected(val reason: Reason, val message: String) : Decision
    }

    enum class Reason { UNSUPPORTED_TYPE, INVALID_IMAGE, TOO_LARGE }

    fun decide(mimeType: String, width: Int, height: Int, sourceBytes: Long): Decision {
        val format = mimeFormat(mimeType)
            ?: return Decision.Rejected(Reason.UNSUPPORTED_TYPE, "只支持 JPEG / PNG / WebP 图片")
        if (width <= 0 || height <= 0 || sourceBytes <= 0) {
            return Decision.Rejected(Reason.INVALID_IMAGE, "图片内容无效或尺寸未知")
        }
        if (sourceBytes > SERVER_MAX_BYTES) {
            return Decision.Rejected(Reason.TOO_LARGE, "图片超过 20 MB 上限，请先压缩")
        }
        val outputFormat = if (format == MediaFormat.PNG) MediaFormat.PNG else MediaFormat.JPEG
        val longEdge = max(width, height)
        val scale = if (longEdge > MAX_LONG_EDGE) MAX_LONG_EDGE.toDouble() / longEdge else 1.0
        val targetWidth = max(1, (width * scale).roundToLong().toInt())
        val targetHeight = max(1, (height * scale).roundToLong().toInt())
        val areaRatio = (targetWidth.toDouble() * targetHeight) / (width.toDouble() * height)
        val mustScale = longEdge > MAX_LONG_EDGE

        if (!mustScale && sourceBytes <= SOFT_TARGET_BYTES) {
            return Decision.Ok(
                Plan(
                    outputFormat = outputFormat,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight,
                    quality = 100,
                    estimatedBytes = sourceBytes,
                    needsRecompress = false,
                ),
            )
        }

        if (outputFormat == MediaFormat.PNG) {
            // Lossless: only scaling can reduce bytes, quality is fixed.
            return Decision.Ok(
                Plan(
                    outputFormat = outputFormat,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight,
                    quality = 100,
                    estimatedBytes = max(1L, (sourceBytes * areaRatio).roundToLong()),
                    needsRecompress = true,
                ),
            )
        }

        val quality = QUALITY_STEPS.firstOrNull { step ->
            estimateJpeg(sourceBytes, areaRatio, step) <= SOFT_TARGET_BYTES
        } ?: QUALITY_STEPS.last()
        return Decision.Ok(
            Plan(
                outputFormat = outputFormat,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                quality = quality,
                estimatedBytes = estimateJpeg(sourceBytes, areaRatio, quality),
                needsRecompress = true,
            ),
        )
    }

    private fun estimateJpeg(sourceBytes: Long, areaRatio: Double, quality: Int): Long {
        val qualityFactor = when (quality) {
            85 -> 1.0
            70 -> 0.78
            55 -> 0.58
            40 -> 0.42
            else -> if (quality >= JPG_REFERENCE_QUALITY) 1.0 else 0.42
        }
        return max(1L, (sourceBytes * areaRatio * qualityFactor).roundToLong())
    }
}
