package openchat.client.android.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ImageSelectionTest {

    private fun image(
        id: String,
        mime: String = "image/jpeg",
        bytes: ByteArray = ByteArray(16) { id.hashCode().toByte() },
        width: Int = 800,
        height: Int = 600,
    ) = PickedImage(id, bytes, mime, width, height)

    @Test
    fun `permission denial degrades to system picker and does not block other features`() {
        val plan = GalleryAccessPolicy.plan(GalleryAccess.DENIED)
        assertEquals(GalleryRoute.SYSTEM_PICKER, plan.route)
        assertTrue(plan.notice!!.isNotBlank())

        val selection = OrderedImageSelection()
        val applied = selection.apply(ImagePickOutcome.PermissionDenied)
        assertTrue(applied.permissionDenied)
        assertFalse(applied.changed)
        assertTrue(selection.isEmpty)
    }

    @Test
    fun `granted permission uses the direct gallery`() {
        val plan = GalleryAccessPolicy.plan(GalleryAccess.GRANTED)
        assertEquals(GalleryRoute.LEGACY_GALLERY, plan.route)
        assertNull(plan.notice)
    }

    @Test
    fun `selection keeps insertion order and exposes it`() {
        val selection = OrderedImageSelection()
        listOf(image("a"), image("b"), image("c")).forEach { selection.add(it) }
        assertEquals(listOf("a", "b", "c"), selection.images.map { it.id })
        assertEquals(1, selection.orderOf("b"))
    }

    @Test
    fun `move up and down reorder send order`() {
        val selection = OrderedImageSelection()
        listOf(image("a"), image("b"), image("c")).forEach { selection.add(it) }

        assertTrue(selection.moveDown("a"))
        assertEquals(listOf("b", "a", "c"), selection.images.map { it.id })
        assertTrue(selection.moveUp("c"))
        assertEquals(listOf("b", "c", "a"), selection.images.map { it.id })

        // Head/tail moves are no-ops, not errors.
        assertFalse(selection.moveUp("b"))
        assertFalse(selection.moveDown("a"))
    }

    @Test
    fun `remove keeps the remaining order`() {
        val selection = OrderedImageSelection()
        listOf(image("a"), image("b"), image("c")).forEach { selection.add(it) }
        assertTrue(selection.remove("b"))
        assertEquals(listOf("a", "c"), selection.images.map { it.id })
        assertFalse(selection.remove("missing"))
    }

    @Test
    fun `duplicate bytes are rejected without disturbing order`() {
        val first = image("a", bytes = byteArrayOf(1, 2, 3))
        val duplicate = image("b", bytes = byteArrayOf(1, 2, 3))
        val selection = OrderedImageSelection()
        assertTrue(selection.add(first) is SelectionAddResult.Added)
        assertEquals(SelectionAddResult.Duplicate, selection.add(duplicate))
        assertEquals(1, selection.size)
    }

    @Test
    fun `unregistered formats are rejected locally`() {
        val selection = OrderedImageSelection()
        val result = selection.add(image("gif", mime = "image/gif"))
        assertEquals(SelectionAddResult.Rejected(SelectionRejection.UNSUPPORTED_TYPE), result)
    }

    @Test
    fun `oversized and invalid images are rejected`() {
        val selection = OrderedImageSelection()
        val tooLarge = image(
            "big",
            bytes = ByteArray((ImageCompression.SERVER_MAX_BYTES + 1).toInt()),
        )
        assertEquals(
            SelectionAddResult.Rejected(SelectionRejection.TOO_LARGE),
            selection.add(tooLarge),
        )
        val zeroDims = image("zero", width = 0)
        assertEquals(
            SelectionAddResult.Rejected(SelectionRejection.INVALID_IMAGE),
            selection.add(zeroDims),
        )
        assertTrue(selection.isEmpty)
    }

    @Test
    fun `selection is capped at nine images`() {
        val selection = OrderedImageSelection()
        repeat(OrderedImageSelection.MAX_IMAGES) { index ->
            assertTrue(selection.add(image("i$index")) is SelectionAddResult.Added)
        }
        val tenth = selection.add(image("i9"))
        assertEquals(SelectionAddResult.Rejected(SelectionRejection.LIMIT_REACHED), tenth)
        assertEquals(OrderedImageSelection.MAX_IMAGES, selection.size)
    }

    @Test
    fun `pick application reports mixed outcomes`() {
        val selection = OrderedImageSelection()
        selection.add(image("a", bytes = byteArrayOf(1)))
        val result = selection.apply(
            ImagePickOutcome.Picked(
                listOf(
                    image("b", bytes = byteArrayOf(2)),
                    image("dup", bytes = byteArrayOf(1)),
                    image("gif", mime = "image/gif", bytes = byteArrayOf(3)),
                ),
            ),
        )
        assertEquals(listOf(1), result.added)
        assertEquals(1, result.duplicates)
        assertEquals(listOf(SelectionRejection.UNSUPPORTED_TYPE), result.rejections)
        assertEquals(listOf("a", "b"), selection.images.map { it.id })
    }
}
