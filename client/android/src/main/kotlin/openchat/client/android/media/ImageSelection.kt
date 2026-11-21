package openchat.client.android.media

import openchat.contracts.model.MediaFormat

/**
 * Gallery access is a client-side fact only. A denied permission degrades the
 * picker to the system photo picker; it never disables chat, history, profile
 * or any other core feature (AC-14).
 */
enum class GalleryAccess { GRANTED, DENIED }

/** Which picker implementation the screen should open. */
enum class GalleryRoute {
    /** Direct gallery access; the app holds the media read permission. */
    LEGACY_GALLERY,

    /** Permission missing: the system photo picker still returns user-picked URIs. */
    SYSTEM_PICKER,
}

/**
 * The outcome of asking for gallery access. [notice] is shown inline; an empty
 * notice means the happy path. There is deliberately no "blocked" variant:
 * denial must not carry any power to disable other screens.
 */
data class PickerPlan(
    val route: GalleryRoute,
    val notice: String? = null,
)

object GalleryAccessPolicy {
    fun plan(access: GalleryAccess): PickerPlan = when (access) {
        GalleryAccess.GRANTED -> PickerPlan(GalleryRoute.LEGACY_GALLERY)
        GalleryAccess.DENIED -> PickerPlan(
            route = GalleryRoute.SYSTEM_PICKER,
            notice = "未授予相册权限，已改用系统图片选择器；其他功能不受影响",
        )
    }
}

/** A picked image before upload. Bytes are already client-compressed. */
data class PickedImage(
    val id: String,
    val bytes: ByteArray,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val displayName: String? = null,
) {
    val format: MediaFormat? get() = mimeFormat(mimeType)

    fun sameContent(other: PickedImage): Boolean =
        mimeType.equals(other.mimeType, ignoreCase = true) && bytes.contentEquals(other.bytes)

    override fun equals(other: Any?): Boolean =
        other is PickedImage && id == other.id

    override fun hashCode(): Int = id.hashCode()
}

/** Maps a client MIME type onto the contract's registered image formats. */
fun mimeFormat(mimeType: String): MediaFormat? = when (mimeType.lowercase()) {
    "image/jpeg", "image/jpg" -> MediaFormat.JPEG
    "image/png" -> MediaFormat.PNG
    "image/webp" -> MediaFormat.WEBP
    else -> null
}

/** Why a picked image cannot enter the outbox. */
enum class SelectionRejection(val message: String) {
    UNSUPPORTED_TYPE("只支持 JPEG / PNG / WebP 图片"),
    INVALID_IMAGE("图片内容无效或尺寸未知"),
    TOO_LARGE("图片超过 20 MB 上限，请先压缩"),
    LIMIT_REACHED("一次最多选择 9 张图片"),
}

sealed interface SelectionAddResult {
    data class Added(val index: Int) : SelectionAddResult
    data object Duplicate : SelectionAddResult
    data class Rejected(val rejection: SelectionRejection) : SelectionAddResult
}

/** Result of applying one system picker callback to the outbox. */
data class PickApplication(
    val added: List<Int> = emptyList(),
    val duplicates: Int = 0,
    val rejections: List<SelectionRejection> = emptyList(),
    val permissionDenied: Boolean = false,
) {
    val changed: Boolean get() = added.isNotEmpty()
}

sealed interface ImagePickOutcome {
    data class Picked(val images: List<PickedImage>) : ImagePickOutcome
    data object PermissionDenied : ImagePickOutcome
    data object Cancelled : ImagePickOutcome
}

/**
 * Ordered outbox for the images of one send action. Order is the send order:
 * the first selected image becomes the first message. First version carries at
 * most one media reference per message, so each image is its own message.
 */
class OrderedImageSelection(private val limit: Int = MAX_IMAGES) {
    /**
     * Guards [items] against concurrent structural mutation (D-A-359). The
     * upload coroutine mutates on Dispatchers.IO while navigation / account
     * switches clear on the main thread, so every access goes through this
     * single lock. Reentrant calls (apply -> add) are safe.
     */
    private val lock = Any()
    private val items = mutableListOf<PickedImage>()

    val images: List<PickedImage> get() = synchronized(lock) { items.toList() }
    val size: Int get() = synchronized(lock) { items.size }
    val isEmpty: Boolean get() = synchronized(lock) { items.isEmpty() }
    val totalBytes: Long get() = synchronized(lock) { items.sumOf { it.bytes.size.toLong() } }

    fun orderOf(id: String): Int? = synchronized(lock) {
        items.indexOfFirst { it.id == id }.takeIf { it >= 0 }
    }

    fun add(image: PickedImage): SelectionAddResult = synchronized(lock) {
        if (image.format == null) {
            return@synchronized SelectionAddResult.Rejected(SelectionRejection.UNSUPPORTED_TYPE)
        }
        if (image.bytes.isEmpty() || image.width <= 0 || image.height <= 0) {
            return@synchronized SelectionAddResult.Rejected(SelectionRejection.INVALID_IMAGE)
        }
        if (image.bytes.size.toLong() > ImageCompression.SERVER_MAX_BYTES) {
            return@synchronized SelectionAddResult.Rejected(SelectionRejection.TOO_LARGE)
        }
        if (items.any { it.sameContent(image) }) {
            return@synchronized SelectionAddResult.Duplicate
        }
        if (items.size >= limit) {
            return@synchronized SelectionAddResult.Rejected(SelectionRejection.LIMIT_REACHED)
        }
        items += image
        SelectionAddResult.Added(items.lastIndex)
    }

    fun apply(outcome: ImagePickOutcome): PickApplication = synchronized(lock) {
        when (outcome) {
            ImagePickOutcome.Cancelled -> PickApplication()
            ImagePickOutcome.PermissionDenied -> PickApplication(permissionDenied = true)
            is ImagePickOutcome.Picked -> {
                var duplicates = 0
                val rejections = mutableListOf<SelectionRejection>()
                val added = mutableListOf<Int>()
                outcome.images.forEach { image ->
                    when (val result = add(image)) {
                        is SelectionAddResult.Added -> added += result.index
                        SelectionAddResult.Duplicate -> duplicates += 1
                        is SelectionAddResult.Rejected -> rejections += result.rejection
                    }
                }
                PickApplication(added, duplicates, rejections)
            }
        }
    }

    fun remove(id: String): Boolean = synchronized(lock) { items.removeAll { it.id == id } }

    /** Moves one step earlier in send order. No-op at the head. */
    fun moveUp(id: String): Boolean = move(id, -1)

    /** Moves one step later in send order. No-op at the tail. */
    fun moveDown(id: String): Boolean = move(id, 1)

    private fun move(id: String, delta: Int): Boolean = synchronized(lock) {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized false
        val target = index + delta
        if (target !in items.indices) return@synchronized false
        val item = items.removeAt(index)
        items.add(target, item)
        true
    }

    fun clear() = synchronized(lock) { items.clear() }

    companion object {
        const val MAX_IMAGES = 9
    }
}
