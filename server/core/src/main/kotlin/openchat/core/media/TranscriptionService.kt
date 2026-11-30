package openchat.core.media

import openchat.adapters.mediaasr.TranscriptionAdapter
import openchat.adapters.mediaasr.TranscriptionRequest
import openchat.adapters.mediaasr.TranscriptionResult
import openchat.contracts.event.EventType
import openchat.contracts.model.MediaTranscriptionCompletedPayload
import openchat.contracts.model.MediaTranscriptionFailedPayload
import openchat.contracts.model.MediaTranscriptionStatus
import openchat.contracts.model.MediaTranscriptionView
import openchat.contracts.model.Source
import openchat.contracts.OpenchatJson
import openchat.core.event.EventService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet

/**
 * 语音转写任务服务（T-P3-04 / FR-AUD-004 / 005 / 006 / 规格 13.3 / 附录 E 语音转写状态机）。
 *
 * 判据锚点：
 * - FR-AUD-004：任务状态机 待处理 → 处理中 → 成功 / 失败 / 不支持（M025 media_transcription，
 *   状态与字段一致性由表级 CHECK 固化）；
 * - FR-AUD-005：转写失败不破坏原语音——适配器调用在写临界区之外、只读受控存储字节，
 *   结果落 M025 行；media_asset 行与文件在本服务任何路径下零写（失败后 [readContent]
 *   照常可读，Agent 权限允许时仍可获取音频）；
 * - FR-AUD-006：适配器由平台统一装配（CFG-13），凭证只存服务端，不入库不出服务端；
 * - 事件语义（D-A-063）：成功终态发射 message.transcription_completed（载荷含转写文本）；
 *   非成功终态（失败 / 不支持 / 原语音已删除）统一发射 message.transcription_failed，
 *   payload.status 区分 failed / unsupported——事件类型清单不扩（白名单硬门禁）；
 * - CFG-13 为空 = 不启用转写（[adapter] 为 null，语音不入队照常收发，合法降级）。
 *
 * 三段式推进（D-A-049 Webhook 投递同构）：持锁事务领取候选（pending / 崩溃遗留
 * processing）标 processing → 锁外逐行适配器调用（故障隔离，单行异常收敛为失败终态）
 * → 独立小事务推进终态并同事务发射事件。单线程调度循环内领取与推进串行完成，
 * processing 行只会是崩溃遗留（多实例部署评估随 T-P5-03，与 Webhook 同口径）。
 */
class TranscriptionService(
    private val db: SqliteDatabase,
    private val mediaDir: Path,
    /** CFG-13 解析出的适配器；null = 未启用转写（enqueue 为空操作，不产生任务行）。 */
    private val adapter: TranscriptionAdapter?,
    private val events: EventService = EventService(db),
) {

    /**
     * 入队（FR-AUD-004 起点）：voice 媒体 available 同事务调用（[MediaService.completeUpload]
     * 事务内），插 pending 行。按 media_id 主键幂等：同字节重传等重复触发不覆盖既有行。
     * adapter 未配置时为空操作（CFG-13 合法降级）。
     */
    fun enqueue(connection: Connection, mediaId: String, now: String = UtcClock.now()) {
        val configured = adapter ?: return
        connection.prepareStatement(
            "INSERT OR IGNORE INTO media_transcription (media_id, state, adapter, created_at, updated_at) " +
                "VALUES (?, 'pending', ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, mediaId)
            statement.setString(2, configured.id)
            statement.setString(3, now)
            statement.setString(4, now)
            statement.executeUpdate()
        }
    }

    /**
     * 推进一轮转写：领取候选（pending / 崩溃遗留 processing；原语音已删除的行直接终止）
     * → 锁外适配器调用 → 独立事务终态 + 事件。返回本轮处理行数。
     */
    fun dispatchDue(now: String = UtcClock.now(), maxBatch: Int = 100): Int {
        require(maxBatch >= 1) { "转写批量必须为正: $maxBatch" }
        val configured = adapter ?: return 0
        val claimed = claimDue(now, maxBatch)
        if (claimed.isEmpty()) return 0
        for (task in claimed) {
            val result = runAdapter(task)
            settle(task, result, now)
        }
        return claimed.size
    }

    /**
     * 转写状态读取（规格 981 行第 6 项「状态查询与结果同步」）：所有者或引用派生授权实时
     * 判定（与 [MediaService.metadataFor] 同口径——接收方经消息引用行查询语音消息转写段，
     * T-P3-05；无权 / 不存在 / 已删除同形 OCH-3001）；无任务行返回 null（image 媒体、
     * CFG-13 未配置）。
     */
    fun forMedia(mediaId: String, requesterAccountId: String): TranscriptionTask? {
        val asset = MediaService.rowById(db, mediaId)
            ?: throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
        val readable = asset.ownerAccountId == requesterAccountId ||
            MediaService.readableByReference(db, mediaId, requesterAccountId)
        if (!readable || asset.status == "deleted") {
            throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
        }
        db.connection.prepareStatement(
            "SELECT t.media_id, t.state, t.text, t.reason, t.adapter, t.created_at, t.updated_at, " +
                "t.row_version, m.owner_account_id, m.source AS asset_source " +
                "FROM media_transcription t " +
                "JOIN media_asset m ON m.media_id = t.media_id AND m.status != 'deleted' " +
                "WHERE t.media_id = ?",
        ).use { statement ->
            statement.setString(1, mediaId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return mapRow(rs)
            }
        }
    }

    // ---------- phase 1：持锁事务领取候选 ----------

    private fun claimDue(now: String, maxBatch: Int): List<TranscriptionTask> = db.transaction { connection ->
        val available = connection.prepareStatement(
            "SELECT t.media_id, t.state, t.text, t.reason, t.adapter, t.created_at, t.updated_at, t.row_version, " +
                "m.owner_account_id, m.source AS asset_source " +
                "FROM media_transcription t " +
                "JOIN media_asset m ON m.media_id = t.media_id AND m.status = 'available' " +
                "WHERE t.state IN ('pending', 'processing') " +
                "ORDER BY t.created_at ASC, t.media_id ASC LIMIT ?",
        ).use { statement ->
            statement.setInt(1, maxBatch)
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<TranscriptionTask>()
                while (rs.next()) rows.add(mapRow(rs))
                rows
            }
        }
        // 游标关闭后再标 processing（同一连接上先读后写）
        available.forEach { task ->
            connection.prepareStatement(
                "UPDATE media_transcription SET state = 'processing', updated_at = ?, " +
                    "row_version = row_version + 1 WHERE media_id = ? AND state IN ('pending', 'processing')",
            ).use { update ->
                update.setString(1, now)
                update.setString(2, task.mediaId)
                update.executeUpdate()
            }
        }
        // 原语音已删除 / 不再 available 的任务行直接终止（failed + 原因），事件统一发射（D-A-063）
        val stranded = connection.prepareStatement(
            "SELECT t.media_id, t.state, t.text, t.reason, t.adapter, t.created_at, t.updated_at, t.row_version, " +
                "m.owner_account_id, m.source AS asset_source " +
                "FROM media_transcription t JOIN media_asset m ON m.media_id = t.media_id " +
                "WHERE t.state IN ('pending', 'processing') AND m.status != 'available' " +
                "ORDER BY t.created_at ASC, t.media_id ASC LIMIT ?",
        ).use { statement ->
            statement.setInt(1, maxBatch)
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<TranscriptionTask>()
                while (rs.next()) rows.add(mapRow(rs))
                rows
            }
        }
        stranded.forEach { task ->
            connection.prepareStatement(
                "UPDATE media_transcription SET state = 'failed', " +
                    "text = NULL, reason = ?, updated_at = ?, row_version = row_version + 1 " +
                    "WHERE media_id = ? AND state IN ('pending', 'processing')",
            ).use { update ->
                update.setString(1, "原语音已删除或不可用，转写任务终止")
                update.setString(2, now)
                update.setString(3, task.mediaId)
                update.executeUpdate()
            }
        }
        available + stranded.map { it.copy(state = "failed", reason = "原语音已删除或不可用，转写任务终止") }
    }

    // ---------- phase 2：锁外适配器调用（故障隔离） ----------

    private fun runAdapter(task: TranscriptionTask): TranscriptionResult {
        val configured = adapter ?: return TranscriptionResult.Failed("转写适配器未配置（CFG-13）")
        val asset = MediaService.rowById(db, task.mediaId) ?: return TranscriptionResult.Failed("媒体资产行不存在")
        if (asset.status != "available") {
            return TranscriptionResult.Failed("原语音已删除或不可用，转写任务终止")
        }
        // 库内 storage_key 可能来自外部恢复包（D-A-428 同族）：越界即拒绝读取，
        // 单任务失败不打死整批，保持转写 worker 的故障隔离口径；不回显原始值。
        val target = try {
            MediaStorageKey.resolveWithin(mediaDir, asset.storageKey)
        } catch (unsafe: IllegalStateException) {
            return TranscriptionResult.Failed(
                "受控存储键不安全，拒绝读取受控存储之外的文件（平台错误，检查数据根目录完整性）",
            )
        }
        if (!Files.isRegularFile(target)) {
            return TranscriptionResult.Failed("受控存储文件缺失（平台错误，检查数据根目录完整性）")
        }
        return try {
            configured.transcribe(
                TranscriptionRequest(
                    mediaId = task.mediaId,
                    format = asset.format,
                    durationMs = asset.durationMs,
                    content = Files.readAllBytes(target),
                ),
            )
        } catch (exc: Throwable) {
            TranscriptionResult.Failed(
                "适配器调用异常: ${exc.javaClass.simpleName}（原语音不受影响，可重新发起或更换适配器）",
            )
        }
    }

    // ---------- phase 3：独立事务推进终态 + 同事务事件 ----------

    /**
     * 转写事件接收面（D-A-063，T-P3-05 落地）：媒体所有者 + 引用该媒体的消息所在会话
     * 参与者（M026 引用行派生，同事务实时查询；未发送的语音 = 仅所有者）。接收方以
     * media_id 对齐资源、以事件 ID 去重（H20）。
     */
    private fun recipientsFor(connection: Connection, task: TranscriptionTask): List<String> {
        val recipients = linkedSetOf(task.ownerAccountId)
        connection.prepareStatement(
            "SELECT c.account_a_id, c.account_b_id FROM message_media_ref r " +
                "JOIN message m ON m.message_id = r.message_id " +
                "JOIN conversation c ON c.conversation_id = m.conversation_id " +
                "WHERE r.media_id = ?",
        ).use { statement ->
            statement.setString(1, task.mediaId)
            statement.executeQuery().use { rs ->
                while (rs.next()) {
                    recipients.add(rs.getString("account_a_id"))
                    recipients.add(rs.getString("account_b_id"))
                }
            }
        }
        return recipients.toList()
    }

    private fun settle(task: TranscriptionTask, result: TranscriptionResult, now: String) {
        val configured = adapter ?: return
        db.transaction { connection ->
            val recipients = recipientsFor(connection, task)
            when (result) {
                is TranscriptionResult.Text -> {
                    connection.prepareStatement(
                        "UPDATE media_transcription SET state = 'succeeded', text = ?, reason = NULL, " +
                            "adapter = ?, updated_at = ?, row_version = row_version + 1 " +
                            "WHERE media_id = ? AND state IN ('pending', 'processing')",
                    ).use { update ->
                        update.setString(1, result.text)
                        update.setString(2, configured.id)
                        update.setString(3, now)
                        update.setString(4, task.mediaId)
                        update.executeUpdate()
                    }
                    events.append(
                        connection = connection,
                        type = EventType.MESSAGE_TRANSCRIPTION_COMPLETED,
                        actorAccountId = task.ownerAccountId,
                        source = task.assetSource,
                        resourceType = "media",
                        resourceId = task.mediaId,
                        recipientAccountIds = recipients,
                        payload = OpenchatJson.encodeToString(
                            MediaTranscriptionCompletedPayload.serializer(),
                            MediaTranscriptionCompletedPayload(
                                mediaId = task.mediaId,
                                status = MediaTranscriptionStatus.SUCCEEDED,
                                text = result.text,
                                adapter = configured.id,
                            ),
                        ),
                        now = now,
                    )
                }
                is TranscriptionResult.Failed -> {
                    connection.prepareStatement(
                        "UPDATE media_transcription SET state = 'failed', text = NULL, reason = ?, " +
                            "adapter = ?, updated_at = ?, row_version = row_version + 1 " +
                            "WHERE media_id = ? AND state IN ('pending', 'processing')",
                    ).use { update ->
                        update.setString(1, result.reason)
                        update.setString(2, configured.id)
                        update.setString(3, now)
                        update.setString(4, task.mediaId)
                        update.executeUpdate()
                    }
                    events.append(
                        connection = connection,
                        type = EventType.MESSAGE_TRANSCRIPTION_FAILED,
                        actorAccountId = task.ownerAccountId,
                        source = task.assetSource,
                        resourceType = "media",
                        resourceId = task.mediaId,
                        recipientAccountIds = recipients,
                        payload = OpenchatJson.encodeToString(
                            MediaTranscriptionFailedPayload.serializer(),
                            MediaTranscriptionFailedPayload(
                                mediaId = task.mediaId,
                                status = MediaTranscriptionStatus.FAILED,
                                reason = result.reason,
                                adapter = configured.id,
                            ),
                        ),
                        now = now,
                    )
                }
                is TranscriptionResult.Unsupported -> {
                    connection.prepareStatement(
                        "UPDATE media_transcription SET state = 'unsupported', text = NULL, reason = ?, " +
                            "adapter = ?, updated_at = ?, row_version = row_version + 1 " +
                            "WHERE media_id = ? AND state IN ('pending', 'processing')",
                    ).use { update ->
                        update.setString(1, result.reason)
                        update.setString(2, configured.id)
                        update.setString(3, now)
                        update.setString(4, task.mediaId)
                        update.executeUpdate()
                    }
                    events.append(
                        connection = connection,
                        type = EventType.MESSAGE_TRANSCRIPTION_FAILED,
                        actorAccountId = task.ownerAccountId,
                        source = task.assetSource,
                        resourceType = "media",
                        resourceId = task.mediaId,
                        recipientAccountIds = recipients,
                        payload = OpenchatJson.encodeToString(
                            MediaTranscriptionFailedPayload.serializer(),
                            MediaTranscriptionFailedPayload(
                                mediaId = task.mediaId,
                                status = MediaTranscriptionStatus.UNSUPPORTED,
                                reason = result.reason,
                                adapter = configured.id,
                            ),
                        ),
                        now = now,
                    )
                }
            }
        }
    }

    private fun mapRow(rs: ResultSet): TranscriptionTask = TranscriptionTask(
        mediaId = rs.getString("media_id"),
        state = rs.getString("state"),
        text = rs.getString("text"),
        reason = rs.getString("reason"),
        adapter = rs.getString("adapter"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
        ownerAccountId = rs.getString("owner_account_id"),
        assetSource = Source.valueOf(sourceEnumName(rs.getString("asset_source"))),
    )

    private fun sourceEnumName(wire: String): String = when (wire) {
        "app" -> "APP"
        "agent" -> "AGENT"
        "web" -> "WEB"
        "admin" -> "ADMIN"
        else -> throw MediaFieldException("source 枚举非法: $wire")
    }
}

/** 转写任务行（M025 media_transcription）+ 事件发射所需的媒体行事实（所有者 / 来源）。 */
data class TranscriptionTask(
    val mediaId: String,
    val state: String,
    val text: String?,
    val reason: String?,
    val adapter: String,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
    val ownerAccountId: String,
    val assetSource: Source,
)

/** 领域行 → 契约出参映射（MediaAssetView.transcription 段）。 */
fun TranscriptionTask.toView(): MediaTranscriptionView = MediaTranscriptionView(
    status = MediaTranscriptionStatus.valueOf(state.uppercase()),
    text = text,
    reason = reason,
    adapter = adapter,
    createdAt = createdAt,
    updatedAt = updatedAt,
)
