package openchat.client.android.media

import openchat.contracts.model.MediaFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ImageCompressionTest {

    private fun ok(decision: ImageCompression.Decision): ImageCompression.Plan =
        (decision as ImageCompression.Decision.Ok).plan

    @Test
    fun `small jpeg within target is uploaded untouched`() {
        val plan = ok(ImageCompression.decide("image/jpeg", 800, 600, 120_000))
        assertEquals(MediaFormat.JPEG, plan.outputFormat)
        assertEquals(800, plan.targetWidth)
        assertEquals(600, plan.targetHeight)
        assertFalse(plan.needsRecompress)
        assertEquals(120_000, plan.estimatedBytes)
    }

    @Test
    fun `large dimensions are downscaled to the long-edge cap`() {
        val plan = ok(ImageCompression.decide("image/jpeg", 4000, 3000, 5_000_000))
        assertEquals(ImageCompression.MAX_LONG_EDGE, plan.targetWidth)
        assertEquals(1536, plan.targetHeight)
        assertTrue(plan.needsRecompress)
    }

    @Test
    fun `quality ladder steps down until the soft target fits`() {
        val plan = ok(ImageCompression.decide("image/jpeg", 2000, 2000, 1_500_000))
        assertEquals(55, plan.quality)
        assertTrue(plan.estimatedBytes <= ImageCompression.SOFT_TARGET_BYTES)
        assertTrue(plan.needsRecompress)
    }

    @Test
    fun `extremely large sources fall back to the lowest quality step`() {
        val limit = ImageCompression.SERVER_MAX_BYTES
        val plan = ok(ImageCompression.decide("image/jpeg", 1000, 1000, limit))
        assertEquals(ImageCompression.QUALITY_STEPS.last(), plan.quality)
    }

    @Test
    fun `png keeps its lossless container`() {
        val plan = ok(ImageCompression.decide("image/png", 3000, 2000, 4_000_000))
        assertEquals(MediaFormat.PNG, plan.outputFormat)
        assertEquals(100, plan.quality)
        assertEquals(ImageCompression.MAX_LONG_EDGE, plan.targetWidth)
    }

    @Test
    fun `webp is re-encoded as jpeg`() {
        val plan = ok(ImageCompression.decide("image/webp", 1000, 500, 2_000_000))
        assertEquals(MediaFormat.JPEG, plan.outputFormat)
    }

    @Test
    fun `unregistered types are rejected before any request`() {
        val decision = ImageCompression.decide("image/gif", 100, 100, 1000)
        assertEquals(
            ImageCompression.Decision.Rejected(
                ImageCompression.Reason.UNSUPPORTED_TYPE,
                "只支持 JPEG / PNG / WebP 图片",
            ),
            decision,
        )
    }

    @Test
    fun `invalid dimensions and empty bytes are rejected`() {
        assertEquals(
            ImageCompression.Reason.INVALID_IMAGE,
            (ImageCompression.decide("image/jpeg", 0, 100, 1000) as ImageCompression.Decision.Rejected).reason,
        )
        assertEquals(
            ImageCompression.Reason.INVALID_IMAGE,
            (ImageCompression.decide("image/jpeg", 100, 100, 0) as ImageCompression.Decision.Rejected).reason,
        )
    }

    @Test
    fun `sources above the server limit are rejected client side`() {
        val decision = ImageCompression.decide(
            "image/jpeg",
            100,
            100,
            ImageCompression.SERVER_MAX_BYTES + 1,
        )
        assertEquals(
            ImageCompression.Reason.TOO_LARGE,
            (decision as ImageCompression.Decision.Rejected).reason,
        )
    }
}
