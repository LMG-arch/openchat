package openchat.core.media

import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaType
import openchat.contracts.model.MessageMediaRefView
import openchat.contracts.model.RateLimitInfo
import openchat.contracts.model.Source
import openchat.core.infra.WritePipeline

/**
 * 媒体资产行（附录 F MediaAsset / M024）：媒体 ID、所有者账号、类型、存储位置、尺寸、
 * 时长、状态、校验值。storage_key 为数据根目录内相对键（originals/<media_id>），绝对路径
 * 不入库不出服务端（FR-MED-005 / FG-11 边界）。
 */
data class MediaAsset(
    val mediaId: String,
    val ownerAccountId: String,
    val mediaType: String,
    val format: String,
    val storageKey: String,
    val sizeBytes: Long,
    val width: Long?,
    val height: Long?,
    val durationMs: Long?,
    val sha256: String?,
    val status: String,
    val source: Source,
    val credentialId: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

/** 媒体域字段错误（OCH-1007 语义：声明与守卫不一致、数值超限等）。 */
class MediaFieldException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1007
}

/**
 * 媒体过大（OCH-5002，CFG-11）：不写入部分数据，不产生脏残留（规格 I.5）。
 * [limitBytes] 携带登记限额（CFG-11），经 [rateLimit] 回填触发响应的 meta.rate_limit
 * 与资源保护事件载荷（手册 2.10，T-P5-03）。
 */
class MediaTooLargeException(
    message: String,
    val limitBytes: Long? = null,
) : RuntimeException(message), WritePipeline.ErrorCodeCarrier {
    override val errorCode: OchErrorCode = OchErrorCode.OCH_5002
    override val rateLimit: RateLimitInfo? =
        limitBytes?.let { RateLimitInfo(limit = it, remaining = 0) }
}

/** 媒体类型不支持 / 伪造类型（OCH-1006）：实际封装与声明不符或无法从内容复核。 */
class MediaTypeNotSupportedException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1006
}

/**
 * 存储上限（OCH-5004，CFG-32 单账号存储总量）：提示清理或扩容，不删历史数据腾空间。
 * [limitBytes] 携带登记限额（CFG-32），经 [rateLimit] 回填触发响应的 meta.rate_limit
 * 与资源保护事件载荷（手册 2.10，T-P5-03）。
 */
class MediaStorageLimitException(
    message: String,
    val limitBytes: Long? = null,
) : RuntimeException(message), WritePipeline.ErrorCodeCarrier {
    override val errorCode: OchErrorCode = OchErrorCode.OCH_5004
    override val rateLimit: RateLimitInfo? =
        limitBytes?.let { RateLimitInfo(limit = it, remaining = 0) }
}

/**
 * 媒体资源不可访问（OCH-3001 非本账号资源）：非所有者、不存在与已删除同形拒绝，
 * 不暴露资源存在性（错误码字典 OCH-3001「不暴露资源存在性时与 404 同形」）。
 */
class MediaAccessDeniedException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/** 幂等冲突复用登记码载体（OCH-4001）：同一 media_id 已 available 后再上传不同字节。 */
class MediaContentConflictException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4001
}

/**
 * 媒体仍被引用（OCH-4008，CHG-011 / 附录 F 引用计数）：所有者删除仍被消息引用的媒体
 * 被拒绝——引用行（M026 message_media_ref）在即不可撤销；撤回消息不解除引用。
 */
class MediaStillReferencedException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4008
}

/** 消息媒体引用行（M026 message_media_ref + 引用的媒体行，视图合成的读侧事实）。 */
data class MessageMediaRef(
    val asset: MediaAsset,
    val position: Long,
)

/** 媒体行 → 消息引用段视图（MessageView.media / message.created 载荷 media 段，CHG-011）。 */
fun MediaAsset.toRefView(): MessageMediaRefView = MessageMediaRefView(
    mediaId = mediaId,
    mediaType = MediaType.valueOf(mediaType.uppercase()),
    format = MediaFormat.valueOf(format.uppercase()),
    byteSize = sizeBytes,
    position = 0L,
    sha256 = sha256,
    width = width,
    height = height,
    durationMs = durationMs,
)
