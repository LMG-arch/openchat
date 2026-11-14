package openchat.core.media

import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source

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

/** 媒体过大（OCH-5002，CFG-11）：不写入部分数据，不产生脏残留（规格 I.5）。 */
class MediaTooLargeException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_5002
}

/** 媒体类型不支持 / 伪造类型（OCH-1006）：实际封装与声明不符或无法从内容复核。 */
class MediaTypeNotSupportedException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1006
}

/** 存储上限（OCH-5004，CFG-32 单账号存储总量）：提示清理或扩容，不删历史数据腾空间。 */
class MediaStorageLimitException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_5004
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
