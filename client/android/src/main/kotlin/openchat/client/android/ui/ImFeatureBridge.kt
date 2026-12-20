package openchat.client.android.ui

import android.graphics.BitmapFactory
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import openchat.client.android.AppContainer
import openchat.client.android.core.ApiResult
import openchat.client.android.media.AndroidImageIntake
import openchat.client.android.media.PickedImage
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaStatus
import openchat.contracts.model.MediaType
import openchat.contracts.model.MediaUploadRequest
import openchat.contracts.model.RelationRequestView
import openchat.contracts.model.SendMessageRequest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight UI-side bridge for PC-parity interactions (moment likes/comments,
 * inline media thumbnails, pending friend requests, message recall/delete/quote)
 * without altering existing AppViewModel test contracts.
 */
internal class ImFeatureBridge(private val container: AppContainer) {
    private val imageCache = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean =
            size > 96
    }
    private val fullImageCache = object : LinkedHashMap<String, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean =
            size > 12
    }
    private val inflightThumb = ConcurrentHashMap<String, CompletableDeferred<ImageBitmap?>>()
    private val inflightFull = ConcurrentHashMap<String, CompletableDeferred<ImageBitmap?>>()

    private fun activeCredentials(): Pair<String, String>? {
        val active = container.sessions.activeAccount ?: return null
        val token = container.sessions.currentSession()?.accessToken ?: return null
        val server = container.registry.servers().firstOrNull { it.serverId == active.key.serverId }
            ?: return null
        return server.baseUrl to token
    }

    suspend fun loadMediaBitmap(mediaId: String): ImageBitmap? = withContext(Dispatchers.IO) {
        val active = container.sessions.activeAccount ?: return@withContext null
        val (baseUrl, token) = activeCredentials() ?: return@withContext null
        val cacheKey = "${active.key.serverId}|${active.key.accountId}|$mediaId"
        synchronized(imageCache) { imageCache[cacheKey] }?.let { return@withContext it }

        val fresh = CompletableDeferred<ImageBitmap?>()
        val existing = inflightThumb.putIfAbsent(cacheKey, fresh)
        if (existing != null) return@withContext existing.await()
        try {
            val bmp = when (val res = container.api.downloadMediaContent(baseUrl, token, mediaId)) {
                is ApiResult.Success -> AndroidImageIntake.thumbnail(res.value)
                is ApiResult.Failure -> null
            }
            if (bmp != null) synchronized(imageCache) { imageCache[cacheKey] = bmp }
            fresh.complete(bmp)
            bmp
        } catch (t: Throwable) {
            fresh.complete(null)
            throw t
        } finally {
            inflightThumb.remove(cacheKey, fresh)
        }
    }

    suspend fun loadFullMediaBitmap(mediaId: String): ImageBitmap? = withContext(Dispatchers.IO) {
        val active = container.sessions.activeAccount ?: return@withContext null
        val (baseUrl, token) = activeCredentials() ?: return@withContext null
        val cacheKey = "${active.key.serverId}|${active.key.accountId}|$mediaId"
        synchronized(fullImageCache) { fullImageCache[cacheKey] }?.let { return@withContext it }

        val fresh = CompletableDeferred<ImageBitmap?>()
        val existing = inflightFull.putIfAbsent(cacheKey, fresh)
        if (existing != null) return@withContext existing.await()
        try {
            val bmp = when (val res = container.api.downloadMediaContent(baseUrl, token, mediaId)) {
                is ApiResult.Success -> decodeCappedBitmap(res.value, maxDim = 2048)
                is ApiResult.Failure -> null
            }
            if (bmp != null) synchronized(fullImageCache) { fullImageCache[cacheKey] = bmp }
            fresh.complete(bmp)
            bmp
        } catch (t: Throwable) {
            fresh.complete(null)
            throw t
        } finally {
            inflightFull.remove(cacheKey, fresh)
        }
    }

    private fun decodeCappedBitmap(bytes: ByteArray, maxDim: Int): ImageBitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxSide > 0 && maxSide / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }.getOrNull()

    suspend fun toggleLike(momentId: String, currentlyLiked: Boolean): String? = withContext(Dispatchers.IO) {
        val (baseUrl, token) = activeCredentials() ?: return@withContext "会话未激活"
        val key = "like-${UUID.randomUUID()}"
        val res = if (currentlyLiked) {
            container.api.unlikeMoment(baseUrl, token, momentId, key)
        } else {
            container.api.likeMoment(baseUrl, token, momentId, key)
        }
        when (res) {
            is ApiResult.Success -> null
            is ApiResult.Failure -> res.error.message
        }
    }

    suspend fun postComment(momentId: String, content: String): String? = withContext(Dispatchers.IO) {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return@withContext "评论不能为空"
        val (baseUrl, token) = activeCredentials() ?: return@withContext "会话未激活"
        when (val res = container.api.commentMoment(baseUrl, token, momentId, trimmed, "cmt-${UUID.randomUUID()}")) {
            is ApiResult.Success -> null
            is ApiResult.Failure -> res.error.message
        }
    }

    suspend fun deleteComment(commentId: String): String? = withContext(Dispatchers.IO) {
        val (baseUrl, token) = activeCredentials() ?: return@withContext "会话未激活"
        when (val res = container.api.deleteMomentComment(baseUrl, token, commentId, "dcmt-${UUID.randomUUID()}")) {
            is ApiResult.Success -> null
            is ApiResult.Failure -> res.error.message
        }
    }

    suspend fun loadRelationRequests(): List<RelationRequestView> = withContext(Dispatchers.IO) {
        val (baseUrl, token) = activeCredentials() ?: return@withContext emptyList()
        when (val res = container.api.relationRequests(baseUrl, token)) {
            is ApiResult.Success -> res.value.items
            is ApiResult.Failure -> emptyList()
        }
    }

    suspend fun recallMessage(messageId: String): String? = withContext(Dispatchers.IO) {
        val (baseUrl, token) = activeCredentials() ?: return@withContext "会话未激活"
        when (val res = container.api.recallMessage(baseUrl, token, messageId, "rec-${UUID.randomUUID()}")) {
            is ApiResult.Success -> null
            is ApiResult.Failure -> res.error.message
        }
    }

    suspend fun deleteMessageForSelf(messageId: String): String? = withContext(Dispatchers.IO) {
        val (baseUrl, token) = activeCredentials() ?: return@withContext "会话未激活"
        when (val res = container.api.deleteMessageForSelf(baseUrl, token, messageId, "del-${UUID.randomUUID()}")) {
            is ApiResult.Success -> null
            is ApiResult.Failure -> res.error.message
        }
    }

    suspend fun sendDirectText(toAccountId: String, content: String): String? = withContext(Dispatchers.IO) {
        val (baseUrl, token) = activeCredentials() ?: return@withContext "会话未激活"
        val req = SendMessageRequest(toAccountId = toAccountId, content = content)
        when (val res = container.api.sendDirectMessage(baseUrl, token, req, "dm-${UUID.randomUUID()}")) {
            is ApiResult.Success -> null
            is ApiResult.Failure -> res.error.message
        }
    }

    suspend fun sendQuotedDirectText(
        toAccountId: String,
        content: String,
        quotedMessageId: String,
    ): String? = withContext(Dispatchers.IO) {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return@withContext "消息不能为空"
        val (baseUrl, token) = activeCredentials() ?: return@withContext "会话未激活"
        val req = SendMessageRequest(
            toAccountId = toAccountId,
            content = trimmed,
            quotedMessageId = quotedMessageId,
        )
        when (val res = container.api.sendDirectMessage(baseUrl, token, req, "qdm-${UUID.randomUUID()}")) {
            is ApiResult.Success -> null
            is ApiResult.Failure -> res.error.message
        }
    }

    suspend fun uploadPickedImage(picked: PickedImage): Pair<String?, String?> = withContext(Dispatchers.IO) {
        val (baseUrl, token) = activeCredentials() ?: return@withContext (null to "会话未激活")
        val req = MediaUploadRequest(
            mediaType = MediaType.IMAGE,
            format = picked.format ?: MediaFormat.JPEG,
            byteSize = picked.bytes.size.toLong(),
            width = picked.width.toLong(),
            height = picked.height.toLong(),
        )
        val pending = when (
            val res = container.api.requestMediaUpload(baseUrl, token, req, "upl-req-${UUID.randomUUID()}")
        ) {
            is ApiResult.Success -> res.value
            is ApiResult.Failure -> return@withContext (null to res.error.message)
        }
        if (pending.status == MediaStatus.AVAILABLE) return@withContext (pending.mediaId to null)
        when (
            val done = container.api.uploadMediaContent(
                baseUrl, token, pending.mediaId, picked.bytes, "upl-bin-${UUID.randomUUID()}",
            )
        ) {
            is ApiResult.Success -> done.value.mediaId to null
            is ApiResult.Failure -> null to done.error.message
        }
    }
}

internal val LocalImBridge = staticCompositionLocalOf<ImFeatureBridge?> { null }
