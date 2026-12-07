package openchat.core.media

import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection

/**
 * 媒体上传限制（CFG-11 / CFG-12 / CFG-32，启动期装配注入，core 不读 jvm 配置）。
 */
data class MediaServiceLimits(
    val maxFileBytes: Long,
    val maxVoiceSeconds: Long,
    val storageBytesPerAccount: Long,
)

/**
 * 媒体领域服务（FR-MED-001 / 004 / 005 / FR-ACC-003 / T-P3-01）。
 *
 * 判据锚点：
 * - FR-MED-001：实际类型 / 大小 / 尺寸 / 数量 / 所有权校验——实际封装由 [MediaInspector]
 *   从字节内容魔数复核（不采信客户端自报，规格 I.5），实测 byte_size 必须等于申请声明值
 *   （OCH-1007），尺寸 / 时长以服务端解析值为权威；
 * - FR-MED-004：两步上传——先 [requestUpload] 申请（声明类型 / 大小 / 尺寸 / 时长，插
 *   pending 行），再 [completeUpload] 受理内容（同字节重传幂等：与已固化校验值一致直接
 *   返回成功；不同字节 OCH-4001 幂等冲突）；
 * - FR-MED-005：受控读取——[readContent] / [metadataFor] 每次请求实时鉴权：所有者或
 *   引用派生授权（会话参与者经 M026 引用行读取他人媒体，T-P3-05 / AC-04）；无权 / 不存在 /
 *   已删除同形 OCH-3001 不暴露资源存在性；无独立授权表（D-A-061 派生模型，授权 = 引用行）；
 * - 访问授权撤销：[delete] 将 available 行置 deleted（行保留审计，文件移除）并发
 *   media.access_revoked；仍被消息引用的媒体拒绝撤销（OCH-4008，附录 F 引用计数）；
 *   pending 行无已授予内容，撤销即整行移除（无事件无文件）；
 * - FR-ACC-003：受控存储——文件只落 `OCH_DATA_DIR/media/` 下（storage_key 相对键
 *   originals/<media_id>），绝对路径不入库不出服务端。
 *
 * 写方法必须在调用方写事务内执行（标准写管线或测试事务）：媒体行、文件写入与事件
 * 同事务原子生效；事务回滚时已写文件由本方法异常路径清理，不留孤儿文件。受理事务
 * 提交失败（本方法返回之后）留下的残留文件无 DB 行，重传同一 media_id 时按相同
 * storage_key 原子覆盖替换（REPLACE_EXISTING），自愈不留脏数据。
 */
class MediaService(
    private val db: SqliteDatabase,
    private val mediaDir: Path,
    val limits: MediaServiceLimits,
    /**
     * 语音转写任务服务（T-P3-04）：voice 媒体 available 同事务入队（附录 E 状态机起点；
     * CFG-13 未配置时装配侧传 null，语音照常收发不入队）。null 允许既有调用面
     * （单测 / 不启用转写的装配）零改动。
     */
    private val transcription: TranscriptionService? = null,
) {

    /**
     * 动态受众派生授权钩子（T-P4-03 / H18 可见性继承）：装配期由 Main 在 [MomentService]
     * 构建后回接（构造期 MomentService 依赖本服务，正向构造循环，经回接解除）——
     * 签名 (viewerAccountId, mediaId) -> 该媒体被请求者可见的 active 动态引用。
     * 判定逻辑唯一事实源在 MomentService.canViewMedia（最新快照 + 关系实时，无缓存）。
     */
    private var momentVisibility: ((viewerAccountId: String, mediaId: String) -> Boolean)? = null

    /** 装配期回接动态受众派生判定（服务器装配必调；单测面不涉动态媒体无需调用）。 */
    fun attachMomentVisibility(authorizer: (viewerAccountId: String, mediaId: String) -> Boolean) {
        momentVisibility = authorizer
    }

    /**
     * 上传申请（FR-MED-004 第一步）：声明 media_type / format / byte_size 与
     * image 尺寸或 voice 时长（契约 MediaUploadRequest anyOf 已锁成对在场，域层复核
     * 数值合法性与配对一致性）。逐项守卫：声明大小超 CFG-11（OCH-5002）→ voice 时长超
     * CFG-12（OCH-1007）→ 类型 / 封装配对非法（OCH-1006）→ 单账号存储总量超 CFG-32
     * （OCH-5004，按未删除行 size_bytes 汇总）。申请成功插 pending 行（校验值 NULL）。
     */
    fun requestUpload(
        connection: Connection,
        ownerAccountId: String,
        mediaType: String,
        format: String,
        byteSize: Long,
        width: Long?,
        height: Long?,
        durationMs: Long?,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
    ): MediaAsset {
        if (byteSize < 1) {
            throw MediaFieldException("byte_size 必须为正: $byteSize（OCH-1007）")
        }
        if (byteSize > limits.maxFileBytes) {
            throw MediaTooLargeException(
                "声明大小 $byteSize 超过单文件上限 ${limits.maxFileBytes}（CFG-11）",
                limitBytes = limits.maxFileBytes,
            )
        }
        val formatsForType = mapOf("image" to setOf("jpeg", "png", "webp"), "voice" to setOf("wav", "mp4"))
        if (formatsForType[mediaType]?.contains(format) != true) {
            throw MediaTypeNotSupportedException("media_type=$mediaType 与 format=$format 配对不在契约登记清单（OCH-1006）")
        }
        if (mediaType == "image") {
            if (width == null || height == null || durationMs != null) {
                throw MediaFieldException("image 必须声明 width 与 height 且不得携带 duration_ms（OCH-1007）")
            }
            if (width < 1 || height < 1) {
                throw MediaFieldException("image 尺寸必须为正: ${width}x$height（OCH-1007）")
            }
        } else {
            if (durationMs == null || width != null || height != null) {
                throw MediaFieldException("voice 必须声明 duration_ms 且不得携带 width / height（OCH-1007）")
            }
            if (durationMs < 1) {
                throw MediaFieldException("voice 时长必须为正: $durationMs（OCH-1007）")
            }
            if (durationMs > limits.maxVoiceSeconds * 1000) {
                throw MediaFieldException(
                    "voice 时长 $durationMs 超过上限 ${limits.maxVoiceSeconds * 1000}ms（CFG-12，OCH-1007）",
                )
            }
        }
        val usedBytes = storageBytesFor(ownerAccountId)
        if (usedBytes + byteSize > limits.storageBytesPerAccount) {
            throw MediaStorageLimitException(
                "账号存储总量 ${limits.storageBytesPerAccount}B 不足（已用 $usedBytes，本次申请 $byteSize，CFG-32）",
                limitBytes = limits.storageBytesPerAccount,
            )
        }
        val mediaId = UuidV7.generate()
        connection.prepareStatement(
            "INSERT INTO media_asset (media_id, owner_account_id, media_type, format, storage_key, " +
                "size_bytes, width, height, duration_ms, sha256, status, source, credential_id, " +
                "created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 'pending', ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, mediaId)
            statement.setString(2, ownerAccountId)
            statement.setString(3, mediaType)
            statement.setString(4, format)
            statement.setString(5, STORAGE_PREFIX + mediaId)
            statement.setLong(6, byteSize)
            setNullableLong(statement, 7, width)
            setNullableLong(statement, 8, height)
            setNullableLong(statement, 9, durationMs)
            statement.setString(10, source.wire())
            statement.setString(11, credentialId)
            statement.setString(12, now)
            statement.setString(13, now)
            statement.executeUpdate()
        }
        return byId(mediaId)
    }

    /**
     * 内容受理（FR-MED-004 第二步 / FR-MED-001 实际校验）：实测大小必须等于申请声明
     * （OCH-1007）；实际封装由 [MediaInspector] 魔数复核（OCH-1006）；尺寸 / 时长以
     * 服务端解析值为权威覆盖声明值；SHA-256 固化；同字节重传幂等（与已固化校验值一致
     * 直接返回成功），不同字节 OCH-4001。
     * 文件写入 → 行更新（pending→available）→ media.upload_completed 事件同事务；
     * 事务内异常删除已写文件后原样重抛（回滚不留孤儿文件，规格 I.5 不产生脏残留）。
     */
    fun completeUpload(
        connection: Connection,
        mediaId: String,
        requesterAccountId: String,
        content: ByteArray,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): MediaAsset {
        val asset = requireOwnedAsset(mediaId, requesterAccountId)
        if (asset.status == "available") {
            // FR-MED-004 可恢复重传：同字节幂等成功，异字节幂等冲突（错误码字典 OCH-4001）
            if (sha256Hex(content) == asset.sha256) return asset
            throw MediaContentConflictException(
                "media_id=$mediaId 已受理且字节内容与已固化校验值不一致（OCH-4001）",
            )
        }
        if (content.size.toLong() != asset.sizeBytes) {
            throw MediaFieldException(
                "实测大小 ${content.size} 与申请声明 ${asset.sizeBytes} 不一致（OCH-1007）",
            )
        }
        if (content.size > limits.maxFileBytes) {
            throw MediaTooLargeException(
                "实测大小 ${content.size} 超过单文件上限 ${limits.maxFileBytes}（CFG-11）",
                limitBytes = limits.maxFileBytes,
            )
        }
        val facts = MediaInspector.verify(content, asset.format)
        if (asset.mediaType == "voice" && facts.durationMs != null && facts.durationMs > limits.maxVoiceSeconds * 1000) {
            throw MediaFieldException(
                "服务端解析时长 ${facts.durationMs}ms 超过上限 ${limits.maxVoiceSeconds * 1000}ms（CFG-12，OCH-1007）",
            )
        }
        val digest = sha256Hex(content)
        val target = MediaStorageKey.resolveWithin(mediaDir, asset.storageKey)
        try {
            Files.createDirectories(target.parent)
            Files.write(target, content)
            connection.prepareStatement(
                "UPDATE media_asset SET width = ?, height = ?, duration_ms = ?, sha256 = ?, " +
                    "status = 'available', source = ?, credential_id = ?, updated_at = ?, " +
                    "row_version = row_version + 1 WHERE media_id = ?",
            ).use { statement ->
                setNullableLong(statement, 1, facts.width)
                setNullableLong(statement, 2, facts.height)
                setNullableLong(statement, 3, facts.durationMs)
                statement.setString(4, digest)
                statement.setString(5, source.wire())
                statement.setString(6, credentialId)
                statement.setString(7, now)
                statement.setString(8, mediaId)
                if (statement.executeUpdate() != 1) {
                    throw MediaAccessDeniedException("媒体资产行已不存在: $mediaId")
                }
            }
        } catch (exception: Exception) {
            // 受理失败：删除本次写入的文件再抛出（事务回滚后不残留无主文件）
            Files.deleteIfExists(target)
            throw exception
        }
        EventService(db).append(
            connection = connection,
            type = EventType.MEDIA_UPLOAD_COMPLETED,
            actorAccountId = requesterAccountId,
            source = source,
            resourceType = "media",
            resourceId = mediaId,
            recipientAccountIds = listOf(requesterAccountId),
            traceId = traceId,
            payload = "{\"media_id\":\"$mediaId\",\"media_type\":\"${asset.mediaType}\"," +
                "\"format\":\"${asset.format}\",\"byte_size\":${content.size},\"sha256\":\"$digest\"}",
            now = now,
        )
        // 语音转写任务入队（T-P3-04 / FR-AUD-004）：与 available 同事务（附录 E 起点）；
        // 未配置 CFG-13 时为空操作。转写处理本身不在本事务内（不得因转写失败阻断
        // 消息送达，规格附录 I CFG-13），由 TranscriptionService 后台轮次独立推进。
        if (asset.mediaType == "voice") {
            transcription?.enqueue(connection, mediaId, now)
        }
        return byId(mediaId)
    }

    /** 按 ID 读取媒体行；不存在返回 null（[byId] 的可空形态，跨服务共享行读取）。 */
    fun byIdOrNull(mediaId: String): MediaAsset? = rowById(db, mediaId)

    /** 按 ID 读取媒体行；不存在抛 [MediaAccessDeniedException]（不暴露存在性）。 */
    fun byId(mediaId: String): MediaAsset =
        byIdOrNull(mediaId) ?: throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")

    /**
     * 元数据读取（GET /media/{media_id}）：所有者或引用派生授权实时判定（FR-MED-005 /
     * T-P3-05——接收方经消息引用行读取他人媒体，AC-04）；pending / available 可查（客户端
     * 轮询上传状态），deleted 同形拒绝（不暴露存在性）。
     */
    fun metadataFor(mediaId: String, requesterAccountId: String): MediaAsset {
        val asset = requireReadableAsset(mediaId, requesterAccountId)
        if (asset.status == "deleted") {
            throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
        }
        return asset
    }

    /**
     * 受控读取（FR-MED-005）：所有者或引用派生授权实时判定 + 仅 available 可读。
     * 非所有者且无引用、不存在、已删除同形 OCH-3001（不暴露资源存在性）；返回内容字节，
     * 调用方（路由层）以原始字节 + 校验值响应头下发。
     */
    fun readContent(mediaId: String, requesterAccountId: String): MediaContent {
        val asset = requireReadableAsset(mediaId, requesterAccountId)
        if (asset.status != "available") {
            throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
        }
        val target = MediaStorageKey.resolveWithin(mediaDir, asset.storageKey)
        if (!Files.isRegularFile(target)) {
            // 受控存储完整性破坏属平台错误（OCH-7005 同级），不降级为业务错误
            throw IllegalStateException("受控存储文件缺失: ${asset.storageKey}（平台错误，检查数据根目录完整性）")
        }
        return MediaContent(asset, Files.readAllBytes(target))
    }

    /**
     * 访问授权撤销（FR-MED-005 撤销面 / 附录 D media.access_revoked）：
     * pending（申请未受理）与 available（内容已受理）统一置 deleted——pending 撤销的是
     * 上传授权（无文件无校验值，M024 状态一致性 CHECK 允许 deleted 携带 NULL 校验值）；
     * available 同时移除受控存储文件；media.access_revoked 每个资源只发一次。重复撤销
     * 幂等返回既有行不再发事件。返回撤销后行（读取路径此后同形拒绝 OCH-3001）。
     * 仍被消息引用的媒体拒绝撤销（OCH-4008，附录 F「不得删仍被引用的文件」）——引用行
     * 在即不可撤销，撤回消息不解除引用（M026）。
     */
    fun delete(
        connection: Connection,
        mediaId: String,
        requesterAccountId: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): MediaAsset {
        val asset = requireOwnedAsset(mediaId, requesterAccountId)
        if (isReferenced(connection, mediaId)) {
            throw MediaStillReferencedException("媒体仍被消息引用，不可删除（OCH-4008，附录 F 引用计数）: $mediaId")
        }
        if (asset.status == "deleted") {
            return asset // 幂等撤销，不再发事件
        }
        connection.prepareStatement(
            "UPDATE media_asset SET status = 'deleted', source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE media_id = ?",
        ).use { statement ->
            statement.setString(1, source.wire())
            statement.setString(2, credentialId)
            statement.setString(3, now)
            statement.setString(4, mediaId)
            statement.executeUpdate()
        }
        if (asset.status == "available") {
            Files.deleteIfExists(MediaStorageKey.resolveWithin(mediaDir, asset.storageKey))
        }
        EventService(db).append(
            connection = connection,
            type = EventType.MEDIA_ACCESS_REVOKED,
            actorAccountId = requesterAccountId,
            source = source,
            resourceType = "media",
            resourceId = mediaId,
            recipientAccountIds = listOf(requesterAccountId),
            traceId = traceId,
            payload = "{\"media_id\":\"$mediaId\",\"media_type\":\"${asset.mediaType}\"}",
            now = now,
        )
        return byId(mediaId)
    }

    /** 单账号未删除媒体总字节数（CFG-32 存储上限判定依据）。 */
    fun storageBytesFor(ownerAccountId: String): Long {
        db.connection.prepareStatement(
            "SELECT COALESCE(SUM(size_bytes), 0) FROM media_asset WHERE owner_account_id = ? AND status != 'deleted'",
        ).use { statement ->
            statement.setString(1, ownerAccountId)
            statement.executeQuery().use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    /**
     * 所有权守卫：不存在 / 非所有者 / 已删除同形拒绝（OCH-3001，不暴露资源存在性，
     * 错误码字典 OCH-3001）。deleted 行对读取路径同形拒绝；对撤销路径由 [delete]
     * 按 byId 复查后走幂等分支，故此处不做状态区分。
     */
    private fun requireOwnedAsset(mediaId: String, requesterAccountId: String): MediaAsset {
        val asset = byId(mediaId)
        if (asset.ownerAccountId != requesterAccountId) {
            throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
        }
        return asset
    }

    /**
     * 受控读取授权守卫（T-P3-05 引用派生模型 + T-P4-03 动态受众派生）：所有者放行；
     * 否则按 M026 引用行派生判定（请求者参与引用该媒体的消息所在会话即可读，AC-04），
     * 再按动态受众派生判定（媒体被请求者可见的 active 动态引用即放行，H18 继承）。
     * 非所有者且无引用 / 不存在同形拒绝（OCH-3001，不暴露存在性）。每次请求实时判定，
     * 无缓存（引用行即授权事实源，附录 F）。媒体确被动态引用而派生钩子未接线属装配
     * 错误，抛 IllegalStateException 显式失败不静默拒绝。
     */
    private fun requireReadableAsset(mediaId: String, requesterAccountId: String): MediaAsset {
        val asset = byId(mediaId)
        if (asset.ownerAccountId == requesterAccountId) {
            return asset
        }
        if (readableByReference(db, mediaId, requesterAccountId)) {
            return asset
        }
        if (readableAsFriendAvatar(db, mediaId, requesterAccountId)) {
            return asset
        }
        val hook = momentVisibility
        val momentDerived = when {
            hook != null -> hook(requesterAccountId, mediaId)
            // 媒体确被动态引用而派生钩子未接线属装配错误：显式失败不静默降级为拒绝
            hasMomentReference(mediaId) ->
                throw IllegalStateException("动态受众派生授权未接线（装配错误）: $mediaId")
            else -> false
        }
        if (!momentDerived) {
            throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
        }
        return asset
    }

    /** 媒体是否被任一动态引用（moment_media 行存在判定；派生钩子未接线时的装配错误识别）。 */
    private fun hasMomentReference(mediaId: String): Boolean =
        db.connection.prepareStatement(
            "SELECT 1 FROM moment_media WHERE media_id = ? LIMIT 1",
        ).use { statement ->
            statement.setString(1, mediaId)
            statement.executeQuery().use { rs -> rs.next() }
        }

    /** 事务内引用行存在判定（[delete] 删除守卫，OCH-4008）。 */
    private fun isReferenced(connection: Connection, mediaId: String): Boolean {
        connection.prepareStatement(
            "SELECT 1 FROM message_media_ref WHERE media_id = ? LIMIT 1",
        ).use { statement ->
            statement.setString(1, mediaId)
            statement.executeQuery().use { rs -> return rs.next() }
        }
    }

    private fun mapRow(rs: java.sql.ResultSet): MediaAsset = MediaServiceRowMapper.map(rs)

    companion object {
        /** 原文件相对键前缀（10.16.3 media/originals 原文件区）。 */
        const val STORAGE_PREFIX = "originals/"

        /**
         * 引用派生授权判定（共享静态：[requireReadableAsset] 与 [TranscriptionService.forMedia]
         * 同口径——会话参与者经 M026 引用行可读 / 可查转写段）。撤回 / 仅自己删除标记不参与
         * 判定：撤回为独立标记不覆盖引用（附录 F），仅自己删除只影响消息列表视图。
         */
        fun readableByReference(db: SqliteDatabase, mediaId: String, accountId: String): Boolean {
            db.connection.prepareStatement(
                "SELECT 1 FROM message_media_ref r " +
                    "JOIN message m ON m.message_id = r.message_id " +
                    "JOIN conversation c ON c.conversation_id = m.conversation_id " +
                    "WHERE r.media_id = ? AND " +
                    openchat.core.conversation.GroupMembershipQuery.memberPredicate("c") + " LIMIT 1",
            ).use { statement ->
                statement.setString(1, mediaId)
                var i = 2
                repeat(openchat.core.conversation.GroupMembershipQuery.MEMBER_PREDICATE_PARAMS) {
                    statement.setString(i++, accountId)
                }
                statement.executeQuery().use { rs -> return rs.next() }
            }
        }

        /**
         * 好友个人主页媒体派生读取判定（CHG-033 / CHG-034）：仅当该媒体是某账号当前公开资料
         * `account_profile.avatar_media_id` 或 `cover_media_id`，且双方已建立好友关系（`relation.status='established'`）
         * 且双向无屏蔽（`relation_block`）时放行；解除好友、拉黑或更换头像/封面后立即失效，陌生人仍同形 OCH-3001 拒绝。
         */
        fun readableAsFriendAvatar(db: SqliteDatabase, mediaId: String, accountId: String): Boolean {
            db.connection.prepareStatement(
                "SELECT 1 FROM account_profile ap " +
                    "JOIN relation r ON r.status = 'established' AND (" +
                    "(r.account_a_id = ? AND r.account_b_id = ap.account_id) OR " +
                    "(r.account_b_id = ? AND r.account_a_id = ap.account_id)) " +
                    "WHERE (ap.avatar_media_id = ? OR ap.cover_media_id = ?) " +
                    "AND NOT EXISTS (SELECT 1 FROM relation_block b WHERE " +
                    "(b.blocker_account_id = ? AND b.blocked_account_id = ap.account_id) OR " +
                    "(b.blocker_account_id = ap.account_id AND b.blocked_account_id = ?)) " +
                    "LIMIT 1",
            ).use { statement ->
                statement.setString(1, accountId)
                statement.setString(2, accountId)
                statement.setString(3, mediaId)
                statement.setString(4, mediaId)
                statement.setString(5, accountId)
                statement.setString(6, accountId)
                statement.executeQuery().use { rs -> return rs.next() }
            }
        }

        /**
         * 单条消息的媒体引用行（首版每消息至多一条，position 升序取首条；媒体行与引用行
         * 同连接读取——调用方在写事务或读连接内）。无引用返回 null。
         */
        fun refForMessage(db: SqliteDatabase, messageId: String): MessageMediaRef? {
            db.connection.prepareStatement(
                "SELECT m.media_id, m.owner_account_id, m.media_type, m.format, m.storage_key, " +
                    "m.size_bytes, m.width, m.height, m.duration_ms, m.sha256, m.status, m.source, " +
                    "m.credential_id, m.created_at, m.updated_at, m.row_version, r.position " +
                    "FROM message_media_ref r JOIN media_asset m ON m.media_id = r.media_id " +
                    "WHERE r.message_id = ? ORDER BY r.position ASC LIMIT 1",
            ).use { statement ->
                statement.setString(1, messageId)
                statement.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    return MessageMediaRef(MediaServiceRowMapper.map(rs), rs.getLong("position"))
                }
            }
        }

        /** 按 ID 读取媒体行（共享单连接，供转写等跨服务行读取）；不存在返回 null。 */
        fun rowById(db: SqliteDatabase, mediaId: String): MediaAsset? {
            db.connection.prepareStatement(
                "SELECT media_id, owner_account_id, media_type, format, storage_key, size_bytes, " +
                    "width, height, duration_ms, sha256, status, source, credential_id, " +
                    "created_at, updated_at, row_version FROM media_asset WHERE media_id = ?",
            ).use { statement ->
                statement.setString(1, mediaId)
                statement.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    return MediaServiceRowMapper.map(rs)
                }
            }
        }

        fun sha256Hex(content: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }

        private fun setNullableLong(statement: java.sql.PreparedStatement, index: Int, value: Long?) {
            if (value == null) statement.setNull(index, java.sql.Types.BIGINT) else statement.setLong(index, value)
        }
    }
}

/** 行映射共享（实例、静态读取路径与消息域引用段合成同列集，避免三处漂移）。 */
internal object MediaServiceRowMapper {
    fun map(rs: java.sql.ResultSet): MediaAsset = MediaAsset(
        mediaId = rs.getString("media_id"),
        ownerAccountId = rs.getString("owner_account_id"),
        mediaType = rs.getString("media_type"),
        format = rs.getString("format"),
        storageKey = rs.getString("storage_key"),
        sizeBytes = rs.getLong("size_bytes"),
        width = rs.getObject("width")?.let { rs.getLong("width") },
        height = rs.getObject("height")?.let { rs.getLong("height") },
        durationMs = rs.getObject("duration_ms")?.let { rs.getLong("duration_ms") },
        sha256 = rs.getString("sha256"),
        status = rs.getString("status"),
        source = Source.valueOf(sourceEnumName(rs.getString("source"))),
        credentialId = rs.getString("credential_id"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    private fun sourceEnumName(wire: String): String = when (wire) {
        "app" -> "APP"
        "agent" -> "AGENT"
        "web" -> "WEB"
        "admin" -> "ADMIN"
        else -> throw MediaFieldException("source 枚举非法: $wire")
    }
}

/** 受控读取结果：媒体行 + 内容字节（路由层逐字节下发并附校验值响应头）。 */
data class MediaContent(
    val asset: MediaAsset,
    val bytes: ByteArray,
)
