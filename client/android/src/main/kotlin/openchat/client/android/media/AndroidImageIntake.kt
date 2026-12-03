package openchat.client.android.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.io.InputStream
import openchat.contracts.model.MediaFormat
import kotlin.math.max

/**
 * Android-side executor for [ImageCompression]. All limits and the quality
 * ladder are decided by the pure object; this class only decodes, scales,
 * rotates and re-encodes. It is deliberately outside the unit-test surface
 * (android.graphics is not available on the JVM).
 */
object AndroidImageIntake {
    sealed interface Result {
        data class Picked(val image: PickedImage) : Result
        data class Rejected(val message: String) : Result
    }

    sealed interface BoundedRead {
        data class Ok(val bytes: ByteArray) : BoundedRead
        data object TooLarge : BoundedRead
    }

    /**
     * D-A-524: bounded stream read so an oversized gallery URI (e.g. hundreds
     * of MiB) is rejected as soon as it exceeds [maxBytes], instead of calling
     * unbounded `InputStream.readBytes()` and triggering an OOM before
     * [ImageCompression.decide] runs.
     */
    internal fun readBoundedBytes(input: InputStream, maxBytes: Long): BoundedRead {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return BoundedRead.TooLarge
            out.write(buffer, 0, read)
        }
        return BoundedRead.Ok(out.toByteArray())
    }

    fun prepare(context: Context, uri: Uri): Result {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val name = displayName(context, uri)
        val readOutcome = try {
            resolver.openInputStream(uri)?.use { readBoundedBytes(it, ImageCompression.SERVER_MAX_BYTES) }
        } catch (error: Exception) {
            null
        } ?: return Result.Rejected("无法读取所选图片")
        val original = when (readOutcome) {
            BoundedRead.TooLarge -> return Result.Rejected(SelectionRejection.TOO_LARGE.message)
            is BoundedRead.Ok -> readOutcome.bytes
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(original, 0, original.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return Result.Rejected(SelectionRejection.INVALID_IMAGE.message)
        }

        val decision = ImageCompression.decide(mime, bounds.outWidth, bounds.outHeight, original.size.toLong())
        val plan = when (decision) {
            is ImageCompression.Decision.Rejected -> return Result.Rejected(decision.message)
            is ImageCompression.Decision.Ok -> decision.plan
        }

        if (!plan.needsRecompress) {
            return Result.Picked(
                PickedImage(
                    id = Uri.parse(uri.toString()).toString() + "#" + original.size,
                    bytes = original,
                    mimeType = mime,
                    width = bounds.outWidth,
                    height = bounds.outHeight,
                    displayName = name,
                ),
            )
        }

        val decoded = decodeScaled(original, plan.targetWidth, plan.targetHeight)
            ?: return Result.Rejected(SelectionRejection.INVALID_IMAGE.message)
        val rotated = applyExifRotation(original, decoded)
        if (rotated !== decoded) decoded.recycle()
        val outWidth = rotated.width
        val outHeight = rotated.height
        val encoded = try {
            compress(rotated, plan.outputFormat, plan.quality)
        } finally {
            rotated.recycle()
        } ?: return Result.Rejected(SelectionRejection.INVALID_IMAGE.message)
        if (encoded.size.toLong() > ImageCompression.SERVER_MAX_BYTES) {
            return Result.Rejected(SelectionRejection.TOO_LARGE.message)
        }
        val outputMime = when (plan.outputFormat) {
            MediaFormat.PNG -> "image/png"
            else -> "image/jpeg"
        }
        return Result.Picked(
            PickedImage(
                id = uri.toString() + "#" + encoded.size,
                bytes = encoded,
                mimeType = outputMime,
                width = outWidth,
                height = outHeight,
                displayName = name,
            ),
        )
    }

    /** Small thumbnail for the preview strip; returns null when undecodable. */
    fun thumbnail(bytes: ByteArray, maxEdge: Int = 256): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return bitmap.asImageBitmap()
    }

    private fun displayName(context: Context, uri: Uri): String? =
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        } catch (error: Exception) {
            null
        }

    private fun decodeScaled(bytes: ByteArray, targetWidth: Int, targetHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetWidth && bounds.outHeight / (sample * 2) >= targetHeight) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        if (decoded.width == targetWidth && decoded.height == targetHeight) return decoded
        val scaled = Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun applyExifRotation(original: ByteArray, bitmap: Bitmap): Bitmap {
        val orientation = try {
            val stream = java.io.ByteArrayInputStream(original)
            val exif = ExifInterface(stream)
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (error: Exception) {
            return bitmap
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (error: Exception) {
            bitmap
        }
    }

    private fun compress(bitmap: Bitmap, format: MediaFormat, quality: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        // The planner only ever emits PNG or JPEG output formats.
        val compressFormat = when (format) {
            MediaFormat.PNG -> Bitmap.CompressFormat.PNG
            else -> Bitmap.CompressFormat.JPEG
        }
        val ok = bitmap.compress(compressFormat, quality.coerceIn(0, 100), out)
        return if (ok) out.toByteArray() else null
    }
}

/** Permission surface: the legacy path asks for storage, the modern one for photos. */
object GalleryPermission {
    fun requiredPermission(sdkInt: Int): String =
        if (sdkInt >= 33) {
            android.Manifest.permission.READ_MEDIA_IMAGES
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }

    fun access(granted: Boolean): GalleryAccess =
        if (granted) GalleryAccess.GRANTED else GalleryAccess.DENIED
}
