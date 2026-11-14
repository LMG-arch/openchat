package openchat.core.message

import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.conversation.ConversationBlockedException
import openchat.core.conversation.ConversationNotEstablishedException
import openchat.core.conversation.ConversationService
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.core.relation.PairState
import openchat.core.relation.RelationService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.Connection

/**
 * 消息领域服务（FR-MSG-004 / 006 / 012 / 020 / 025 / T-P2-01）。
 *
 * 判据锚点：
 * - FR-MSG-020：真人↔真人、真人↔AI、AI↔AI 与群会话（T-P6-01）共用本服务，无主体类型分支；
 * - FR-MSG-012 / FR-GOV-004 / FR-CON-010：发送时实时判定双方关系（必须已建立）与屏蔽
 *   （任一方向即拒绝），关系解除或屏蔽后新消息立即失效——唯一事实源 relation /
 *   relation_block，不在会话或消息行复制状态；
 * - FR-STS-004：注销中 / 已注销账号不得收发；
 * - FR-MSG-025：source 与凭证 ID 由调用方传入（服务端从凭证推导，不采信客户端自报）；
 *   server_seq 来自 M018 全局序号（与业务写入同事务分配，计划书 4.2 第 6 步）。
 *
 * [sendText] 必须在调用方写事务内执行（标准写管线第 6 步或测试事务）：消息行与会话
 * last_seq 刷新同事务原子生效；失败整体回滚，不产生部分可见状态。
 * 幂等键由标准写管线幂等框架（M018 write_idempotency）在 API 层处理（FR-MSG-005 / 006），
 * 域层不重复实现幂等。
 */
class MessageService(private val db: SqliteDatabase) {

    /**
     * 发送文字消息（FR-MSG-001；媒体消息随 P3 以新类型扩展进入同一服务）。
     * 逐项守卫：会话存在且类型 direct（其余形态随对应任务接线）→ 发送者是会话成员
     * （OCH-3001）→ 双方账号 active（FR-STS-004）→ 双方关系仍已建立（FR-CON-010）→
     * 任一方向屏蔽即拒绝（FR-GOV-004）→ 正文非空白（OCH-1007）。
     * 引用（FR-MSG-016）：[quotedMessageId] 与 [quoteSummary]（发送时原消息正文快照）
     * 必须成对在场；转发（FR-MSG-017）：[forwardFromMessageId] 保留来源、正文由服务端
     * 从原消息复制；引用与转发互斥（表级互斥约束无法经 ALTER TABLE 补齐，写入前守卫）。
     */
    fun sendText(
        connection: Connection,
        conversationId: String,
        senderAccountId: String,
        content: String,
        serverSeq: Long,
        source: Source,
        credentialId: String?,
        quotedMessageId: String? = null,
        quoteSummary: String? = null,
        forwardFromMessageId: String? = null,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Message {
        if (content.isBlank()) {
            throw MessageFieldException("消息正文不能为空白（OCH-1007）")
        }
        if (serverSeq < 1) {
            throw MessageFieldException("服务端序号非法（必须为正）: $serverSeq")
        }
        if (quotedMessageId != null && forwardFromMessageId != null) {
            throw MessageFieldException("引用与转发不得并用（OCH-1007）")
        }
        if (quotedMessageId != null && quoteSummary.isNullOrBlank()) {
            throw MessageFieldException("引用必须携带发送时原消息快照（FR-MSG-016，OCH-1007）")
        }
        if (quotedMessageId == null && quoteSummary != null) {
            throw MessageFieldException("quote_summary 只能随 quoted_message_id 在场（OCH-1007）")
        }
        val conversations = ConversationService(db)
        val conversation = conversations.byId(conversationId)
        if (senderAccountId != conversation.accountAId && senderAccountId != conversation.accountBId) {
            throw MessageNotMemberException("账号不是会话参与者，无权发送消息: $senderAccountId")
        }
        if (conversation.type != "direct") {
            throw MessageConversationTypeException(
                "会话类型 ${conversation.type} 的消息发送随对应任务接线（FR-MSG-020 同一服务）",
            )
        }
        val recipient = conversation.otherParticipant(senderAccountId)
        openchat.core.conversation.ConversationAccounts.requireBothActive(db, senderAccountId, recipient)
        val relations = RelationService(db)
        when (relations.statusBetween(senderAccountId, recipient, now = now).state) {
            PairState.ESTABLISHED -> Unit
            PairState.BLOCKED ->
                throw ConversationBlockedException("双方存在屏蔽，不得发送消息（FR-GOV-004）")
            else ->
                throw ConversationNotEstablishedException("双方关系已失效，不得发送消息（FR-CON-010）")
        }
        val messageId = UuidV7.generate()
        connection.prepareStatement(
            "INSERT INTO message (message_id, conversation_id, sender_account_id, type, content, " +
                "server_seq, status, source, credential_id, quoted_message_id, quote_summary, " +
                "forward_from_message_id, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'text', ?, ?, 'sent', ?, ?, ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.setString(2, conversationId)
            statement.setString(3, senderAccountId)
            statement.setString(4, content)
            statement.setLong(5, serverSeq)
            statement.setString(6, source.wire())
            statement.setString(7, credentialId)
            statement.setString(8, quotedMessageId)
            statement.setString(9, quoteSummary)
            statement.setString(10, forwardFromMessageId)
            statement.setString(11, now)
            statement.setString(12, now)
            statement.executeUpdate()
        }
        // 会话最近消息游标与消息行同事务刷新（FR-MSG-010 会话列表摘要数据源）
        conversations.touchLastMessage(conversationId, serverSeq, now, now)
        // 计划书 4.2 第 7 步：不可变事件与投递行同事务写入（D-A-044：每接收账号一行，
        // 共享本写全局序号；message.created 发给双方——发送方多设备同步、接收方投递）
        EventService(db).append(
            connection = connection,
            type = EventType.MESSAGE_CREATED,
            actorAccountId = senderAccountId,
            source = source,
            resourceType = "message",
            resourceId = messageId,
            recipientAccountIds = listOf(senderAccountId, recipient),
            traceId = traceId,
            serverSeq = serverSeq,
            now = now,
        )
        return byId(messageId)
    }

    /** 按 ID 查询消息；不存在抛 [MessageNotFoundException]。 */
    fun byId(messageId: String): Message {
        db.connection.prepareStatement(
            "SELECT message_id, conversation_id, sender_account_id, type, content, server_seq, " +
                "status, source, credential_id, quoted_message_id, quote_summary, " +
                "forward_from_message_id, created_at, updated_at, row_version FROM message " +
                "WHERE message_id = ?",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw MessageNotFoundException(messageId)
                return mapRow(rs)
            }
        }
    }

    /**
     * 会话历史游标分页（FR-MSG-001 / 010 的领域读能力）：按 server_seq 降序，
     * [beforeServerSeq] 为空时从最新开始，最多 [limit] 条。读者视角合成（T-P2-03）：
     * 排除当前读者已仅自己删除的消息（FR-MSG-014）；撤回标记按读者合成进
     * [MessageRead]（原文不再下发，引用预览按规则降级 FR-MSG-013 / 016）。
     * 成员资格由调用方先经 [openchat.core.conversation.ConversationService.requireMember] 校验。
     */
    fun history(conversationId: String, readerAccountId: String, beforeServerSeq: Long?, limit: Int): List<MessageRead> {
        require(limit > 0) { "分页 limit 必须为正" }
        val sql = buildString {
            append(
                "SELECT m.message_id, m.conversation_id, m.sender_account_id, m.type, m.content, " +
                    "m.server_seq, m.status, m.source, m.credential_id, m.quoted_message_id, " +
                    "m.quote_summary, m.forward_from_message_id, m.created_at, m.updated_at, " +
                    "m.row_version FROM message m WHERE m.conversation_id = ? " +
                    "AND NOT EXISTS (SELECT 1 FROM message_tombstone t " +
                    "WHERE t.message_id = m.message_id AND t.account_id = ?)",
            )
            if (beforeServerSeq != null) append(" AND m.server_seq < ?")
            append(" ORDER BY m.server_seq DESC LIMIT ?")
        }
        val rows = db.connection.prepareStatement(sql).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, readerAccountId)
            if (beforeServerSeq != null) {
                statement.setLong(3, beforeServerSeq)
                statement.setInt(4, limit)
            } else {
                statement.setInt(3, limit)
            }
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Message>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }
        return decorate(rows, readerAccountId)
    }

    /**
     * 本账号相关会话（direct 参与方）在全局序号之后的新消息（多设备同步数据源，
     * FR-MSG-019 / T-P2-02）：按 server_seq 升序，最多 [limit] 条。
     */
    fun changesForAccount(accountId: String, afterServerSeq: Long, limit: Int): List<Message> {
        require(limit > 0) { "同步 limit 必须为正" }
        if (afterServerSeq < 0) {
            throw MessageFieldException("同步游标非法（不能为负）: $afterServerSeq")
        }
        return db.connection.prepareStatement(
            "SELECT m.message_id, m.conversation_id, m.sender_account_id, m.type, m.content, " +
                "m.server_seq, m.status, m.source, m.credential_id, m.quoted_message_id, " +
                "m.quote_summary, m.forward_from_message_id, m.created_at, m.updated_at, " +
                "m.row_version FROM message m " +
                "JOIN conversation c ON c.conversation_id = m.conversation_id " +
                "WHERE (c.account_a_id = ? OR c.account_b_id = ?) AND m.server_seq > ? " +
                "ORDER BY m.server_seq ASC LIMIT ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, accountId)
            statement.setLong(3, afterServerSeq)
            statement.setInt(4, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Message>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }
    }

    /** 会话内消息数（测试与备份核对辅助）。 */
    fun countFor(conversationId: String): Long {
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM message WHERE conversation_id = ?",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.executeQuery().use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    /**
     * 读者视角合成（T-P2-03 / FR-MSG-013 / 016）：批量查询撤回标记与当前读者的
     * 仅自己删除标记，产出 [MessageRead]——撤回消息的引用预览降级「已撤回」、被读者
     * 删除的原消息引用预览降级「已删除」，其余引用回放发送时快照。撤回原文不在本层
     * 删除（独立存储不覆盖原记录，附录 F），只在读取视角替换为「已撤回」占位文案。
     */
    fun decorate(rows: List<Message>, readerAccountId: String): List<MessageRead> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.flatMap { row ->
            listOf(row.messageId) + listOfNotNull(row.quotedMessageId)
        }.distinct()
        val placeholders = ids.joinToString(",") { "?" }
        val recalledIds = mutableSetOf<String>()
        db.connection.prepareStatement(
            "SELECT message_id FROM message_recall WHERE message_id IN ($placeholders)",
        ).use { statement ->
            ids.forEachIndexed { index, id -> statement.setString(index + 1, id) }
            statement.executeQuery().use { rs ->
                while (rs.next()) recalledIds.add(rs.getString("message_id"))
            }
        }
        val tombstonedByReader = mutableSetOf<String>()
        db.connection.prepareStatement(
            "SELECT message_id FROM message_tombstone WHERE account_id = ? AND message_id IN ($placeholders)",
        ).use { statement ->
            statement.setString(1, readerAccountId)
            ids.forEachIndexed { index, id -> statement.setString(index + 2, id) }
            statement.executeQuery().use { rs ->
                while (rs.next()) tombstonedByReader.add(rs.getString("message_id"))
            }
        }
        return rows.map { row ->
            MessageRead(
                message = row,
                recalled = row.messageId in recalledIds,
                quoteSummaryForReader = when {
                    row.quotedMessageId == null -> null
                    row.quotedMessageId in recalledIds -> QUOTE_DEGRADED_RECALLED
                    row.quotedMessageId in tombstonedByReader -> QUOTE_DEGRADED_DELETED
                    else -> row.quoteSummary
                },
            )
        }
    }

    private fun mapRow(rs: java.sql.ResultSet): Message = Message(
        messageId = rs.getString("message_id"),
        conversationId = rs.getString("conversation_id"),
        senderAccountId = rs.getString("sender_account_id"),
        type = rs.getString("type"),
        content = rs.getString("content"),
        serverSeq = rs.getLong("server_seq"),
        status = rs.getString("status"),
        source = Source.valueOf(sourceEnumName(rs.getString("source"))),
        credentialId = rs.getString("credential_id"),
        quotedMessageId = rs.getString("quoted_message_id"),
        quoteSummary = rs.getString("quote_summary"),
        forwardFromMessageId = rs.getString("forward_from_message_id"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    private fun sourceEnumName(wire: String): String = when (wire) {
        "app" -> "APP"
        "agent" -> "AGENT"
        "web" -> "WEB"
        "admin" -> "ADMIN"
        else -> throw MessageFieldException("source 枚举非法: $wire")
    }

    companion object {
        /** 撤回占位文案（契约 MessageView 登记：status=recalled 时 content 恒为本值）。 */
        const val RECALLED_PLACEHOLDER = "已撤回"

        /** 引用预览降级文案：原消息已撤回（FR-MSG-013）。 */
        const val QUOTE_DEGRADED_RECALLED = "已撤回"

        /** 引用预览降级文案：原消息已被当前读者仅自己删除（FR-MSG-016 按读者计算）。 */
        const val QUOTE_DEGRADED_DELETED = "已删除"
    }
}
