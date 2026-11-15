package openchat.core.message

import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.conversation.ConversationService
import openchat.core.conversation.GroupAccessGuard
import openchat.core.conversation.GroupMembershipQuery
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.Connection
import java.time.Duration
import java.time.Instant

/**
 * 消息生命周期领域服务（撤回 / 仅自己删除 / 搜索，FR-MSG-011 / 013 / 014 / 015 /
 * 计划书 7.3 T-P2-03）。
 *
 * 判据锚点：
 * - H19：撤回与仅自己删除是两个语义、两个接口，禁止合并——撤回（[recall]）由发送者
 *   本人在 CFG-38 窗口内发起、对双方生效；仅自己删除（[tombstone]）写 MessageTombstone
 *   只影响本账号自己的视图；
 * - 附录 F：两类标记独立存储（M022 message_recall / message_tombstone），不覆盖原记录，
 *   原文始终在 message 表；
 * - R28：撤回窗口判定只用服务端时间（消息行 created_at 与服务器当前 UTC 时间），禁止
 *   客户端时钟；超窗抛 OCH-4007 明确拒绝（CFG-38 缺失或非正整数启动失败）；
 * - FR-MSG-015：搜索只覆盖当前账号已加入会话内的文字消息，结果按会话隔离；排除已撤回
 *   （原文不再下发）与调用账号已仅自己删除的消息（语音转写文本随 P3 纳入同一查询）；
 * - 写方法必须在调用方写事务内执行（标准写管线第 6 步或测试事务），[serverSeq] 由管线
 *   分配并作为本标记的 /sync 游标锚点（FR-MSG-019）。
 */
class MessageLifecycleService(private val db: SqliteDatabase) {

    /** 群成员资格鉴权单点（T-P6-03 / AC-20）：成员判定统一走 guard，不在本类另造口径。 */
    private val access = GroupAccessGuard(db)

    private val messages = MessageService(db)

    /**
     * 撤回消息（FR-MSG-013）：守卫序——消息存在（OCH-3001 不泄露存在性）→ 调用者是会话
     * 成员（OCH-3001）→ 仅发送者本人可撤回（OCH-3001）→ 撤回窗口内（OCH-4007）；
     * 已撤回消息幂等返回既有标记。返回带同步游标的撤回标记行。
     */
    fun recall(
        connection: Connection,
        messageId: String,
        callerAccountId: String,
        writeServerSeq: Long,
        source: Source,
        credentialId: String?,
        windowSeconds: Long,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): RecallRecord {
        val message = messages.byId(messageId)
        // 成员资格经 guard 单点判定（群面 = group_member.status='active'，AC-20）
        try {
            access.requireAccess(message.conversationId, callerAccountId)
        } catch (_: openchat.core.conversation.ConversationNotMemberException) {
            throw MessageNotMemberException("账号不是会话参与者，无权撤回该消息: $callerAccountId")
        }
        if (message.senderAccountId != callerAccountId) {
            throw MessageNotMemberException("仅发送者本人可撤回消息（FR-MSG-013）: $messageId")
        }
        val windowSecondsSafe = if (windowSeconds < 1) {
            throw MessageFieldException("撤回窗口配置非法（必须为正整数秒）: $windowSeconds")
        } else {
            windowSeconds
        }
        val elapsed = Duration.between(Instant.parse(message.createdAt), Instant.parse(now))
        if (elapsed.seconds > windowSecondsSafe) {
            throw RecallWindowExpiredException(
                "消息已超过撤回窗口（OCH_MESSAGE_RECALL_WINDOW_SECONDS=$windowSecondsSafe 秒）: $messageId",
            )
        }
        findRecall(messageId)?.let { return it }
        if (writeServerSeq < 1) {
            throw MessageFieldException("写入序号非法（必须为正）: $writeServerSeq")
        }
        connection.prepareStatement(
            "INSERT INTO message_recall (message_id, recalled_by, server_seq, source, " +
                "credential_id, recalled_at) VALUES (?, ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.setString(2, callerAccountId)
            statement.setLong(3, writeServerSeq)
            statement.setString(4, source.wire())
            statement.setString(5, credentialId)
            statement.setString(6, now)
            statement.executeUpdate()
        }
        // 计划书 4.2 第 7 步：撤回对双方生效（FR-MSG-013），message.recalled 发给双方
        // （每接收账号一行，共享本写全局序号，D-A-044；幂等重放路径已在上方提前返回）
        val conversation = ConversationService(db).byId(message.conversationId)
        // 接收面与 MessageService.recipientsFor 同一口径（H09 / AC-20）：群面 = 当前 active 成员全集，
        // 被移除 / 已退出成员不在集合内；direct 面沿用双方（零变化）。
        val recallRecipients = if (conversation.type == GroupMembershipQuery.TYPE_GROUP) {
            GroupMembershipQuery(db).activeMemberIds(conversation.conversationId)
                .ifEmpty { listOf(callerAccountId) }
        } else {
            listOf(conversation.accountAId, conversation.accountBId)
        }
        EventService(db).append(
            connection = connection,
            type = EventType.MESSAGE_RECALLED,
            actorAccountId = callerAccountId,
            source = source,
            resourceType = "message",
            resourceId = messageId,
            recipientAccountIds = recallRecipients,
            traceId = traceId,
            serverSeq = writeServerSeq,
            now = now,
        )
        return findRecall(messageId)!!
    }

    /**
     * 仅自己视图删除（FR-MSG-014，MessageTombstone）：调用者必须是会话成员（OCH-3001，
     * 与撤回不同——不要求是发送者，自己收到的消息同样可从自己视图删除）；重复删除幂等
     * 返回既有标记。删除只写本账号标记行，不影响对方视图。
     */
    fun tombstone(
        connection: Connection,
        messageId: String,
        callerAccountId: String,
        writeServerSeq: Long,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): TombstoneRecord {
        val message = messages.byId(messageId)
        try {
            access.requireAccess(message.conversationId, callerAccountId)
        } catch (_: openchat.core.conversation.ConversationNotMemberException) {
            throw MessageNotMemberException("账号不是会话参与者，无权删除该消息视图: $callerAccountId")
        }
        findTombstone(messageId, callerAccountId)?.let { return it }
        if (writeServerSeq < 1) {
            throw MessageFieldException("写入序号非法（必须为正）: $writeServerSeq")
        }
        connection.prepareStatement(
            "INSERT INTO message_tombstone (message_id, account_id, delete_type, server_seq, " +
                "source, credential_id, deleted_at) VALUES (?, ?, 'self_view', ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.setString(2, callerAccountId)
            statement.setLong(3, writeServerSeq)
            statement.setString(4, source.wire())
            statement.setString(5, credentialId)
            statement.setString(6, now)
            statement.executeUpdate()
        }
        // 计划书 4.2 第 7 步：仅自己删除只影响本账号（H19），message.self_deleted
        // 只发给本账号（每接收账号一行，共享本写全局序号，D-A-044）
        EventService(db).append(
            connection = connection,
            type = EventType.MESSAGE_SELF_DELETED,
            actorAccountId = callerAccountId,
            source = source,
            resourceType = "message",
            resourceId = messageId,
            recipientAccountIds = listOf(callerAccountId),
            traceId = traceId,
            serverSeq = writeServerSeq,
            now = now,
        )
        return findTombstone(messageId, callerAccountId)!!
    }

    /**
     * 引用 / 转发来源消息读取守卫（FR-MSG-016 / 017，发送路径调用）：原消息必须存在、
     * 调用者是其会话成员（可读到原文，OCH-3001）且未撤回（OCH-1007——原文不再经接口
     * 下发，快照无从取值）。返回原消息供发送路径取正文与快照。
     */
    fun readableOriginal(messageId: String, callerAccountId: String): Message {
        val message = messages.byId(messageId)
        try {
            access.requireAccess(message.conversationId, callerAccountId)
        } catch (_: openchat.core.conversation.ConversationNotMemberException) {
            throw MessageNotMemberException("原消息不在调用者可读会话内: $messageId")
        }
        if (findRecall(messageId) != null) {
            throw MessageFieldException("原消息已撤回，不可引用或转发（OCH-1007）: $messageId")
        }
        return message
    }

    /**
     * 消息搜索（FR-MSG-015）：当前账号已加入会话内的文字消息按关键字子串匹配（SQLite
     * LIKE，ASCII 大小写不敏感），并覆盖已成功转写的语音消息（转写文本纳入搜索，FR-AUD-004
     * / T-P3-05 承接 T-P3-04 登记——M026 引用行定位语音，M025 succeeded 行文本匹配），
     * 排除已撤回与调用账号已仅自己删除的消息；按 server_seq 倒序 keyset 游标分页
     * （[beforeServerSeq] 为空时从最新开始），最多 [limit] 条。
     * 读者视角降级（撤回占位 / 引用预览）与历史读取同口径合成。
     */
    fun search(
        accountId: String,
        query: String,
        beforeServerSeq: Long?,
        limit: Int,
    ): List<MessageRead> {
        require(limit > 0) { "搜索 limit 必须为正" }
        if (query.isBlank()) {
            throw MessageFieldException("搜索关键字不能为空白（OCH-1007）")
        }
        val sql = buildString {
            append(
                "SELECT m.message_id, m.conversation_id, m.sender_account_id, m.type, m.content, " +
                    "m.server_seq, m.status, m.source, m.credential_id, m.quoted_message_id, " +
                    "m.quote_summary, m.forward_from_message_id, m.created_at, m.updated_at, " +
                    "m.row_version FROM message m " +
                    "JOIN conversation c ON c.conversation_id = m.conversation_id " +
                    "WHERE " + openchat.core.conversation.GroupMembershipQuery.memberPredicate("c") + " " +
                    "AND ( (m.type = 'text' AND m.content LIKE ? ESCAPE '\\') " +
                    "OR (m.type = 'voice' AND EXISTS (SELECT 1 FROM message_media_ref r " +
                    "JOIN media_transcription t ON t.media_id = r.media_id AND t.state = 'succeeded' " +
                    "WHERE r.message_id = m.message_id AND t.text LIKE ? ESCAPE '\\')) ) " +
                    "AND NOT EXISTS (SELECT 1 FROM message_recall r WHERE r.message_id = m.message_id) " +
                    "AND NOT EXISTS (SELECT 1 FROM message_tombstone t " +
                    "WHERE t.message_id = m.message_id AND t.account_id = ?)",
            )
            if (beforeServerSeq != null) append(" AND m.server_seq < ?")
            append(" ORDER BY m.server_seq DESC LIMIT ?")
        }
        val rows = db.connection.prepareStatement(sql).use { statement ->
            var i = 1
            repeat(openchat.core.conversation.GroupMembershipQuery.MEMBER_PREDICATE_PARAMS) {
                statement.setString(i++, accountId)
            }
            statement.setString(i++, likePattern(query))
            statement.setString(i++, likePattern(query))
            statement.setString(i++, accountId)
            if (beforeServerSeq != null) {
                statement.setLong(i++, beforeServerSeq)
            }
            statement.setInt(i, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Message>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }
        return messages.decorate(rows, accountId)
    }

    /**
     * 本账号相关会话（direct 参与方）在全局序号之后的撤回标记（/sync 数据源，
     * FR-MSG-019：撤回对双方生效，双方设备都收到）。
     */
    fun recallChangesFor(accountId: String, afterServerSeq: Long, limit: Int): List<RecallRecord> {
        require(limit > 0) { "同步 limit 必须为正" }
        if (afterServerSeq < 0) {
            throw MessageFieldException("同步游标非法（不能为负）: $afterServerSeq")
        }
        return db.connection.prepareStatement(
            "SELECT r.message_id, m.conversation_id, r.recalled_by, r.server_seq, r.source, " +
                "r.credential_id, r.recalled_at FROM message_recall r " +
                "JOIN message m ON m.message_id = r.message_id " +
                "JOIN conversation c ON c.conversation_id = m.conversation_id " +
                "WHERE " + openchat.core.conversation.GroupMembershipQuery.memberPredicate("c") +
                " AND r.server_seq > ? " +
                "ORDER BY r.server_seq ASC LIMIT ?",
        ).use { statement ->
            var i = 1
            repeat(openchat.core.conversation.GroupMembershipQuery.MEMBER_PREDICATE_PARAMS) {
                statement.setString(i++, accountId)
            }
            statement.setLong(i++, afterServerSeq)
            statement.setInt(i, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<RecallRecord>()
                while (rs.next()) out.add(mapRecall(rs))
                out
            }
        }
    }

    /** 本账号的仅自己删除标记在全局序号之后的推进（/sync 数据源，仅本账号设备收到）。 */
    fun tombstoneChangesFor(accountId: String, afterServerSeq: Long, limit: Int): List<TombstoneRecord> {
        require(limit > 0) { "同步 limit 必须为正" }
        if (afterServerSeq < 0) {
            throw MessageFieldException("同步游标非法（不能为负）: $afterServerSeq")
        }
        return db.connection.prepareStatement(
            "SELECT t.message_id, m.conversation_id, t.account_id, t.delete_type, t.server_seq, " +
                "t.source, t.credential_id, t.deleted_at FROM message_tombstone t " +
                "JOIN message m ON m.message_id = t.message_id " +
                "WHERE t.account_id = ? AND t.server_seq > ? " +
                "ORDER BY t.server_seq ASC LIMIT ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setLong(2, afterServerSeq)
            statement.setInt(3, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<TombstoneRecord>()
                while (rs.next()) out.add(mapTombstone(rs))
                out
            }
        }
    }

    /** 撤回标记；未撤回返回 null。 */
    fun findRecall(messageId: String): RecallRecord? {
        db.connection.prepareStatement(
            "SELECT r.message_id, m.conversation_id, r.recalled_by, r.server_seq, r.source, " +
                "r.credential_id, r.recalled_at FROM message_recall r " +
                "JOIN message m ON m.message_id = r.message_id WHERE r.message_id = ?",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return mapRecall(rs)
            }
        }
    }

    /** 账号对消息的仅自己删除标记；未删除返回 null。 */
    fun findTombstone(messageId: String, accountId: String): TombstoneRecord? {
        db.connection.prepareStatement(
            "SELECT t.message_id, m.conversation_id, t.account_id, t.delete_type, t.server_seq, " +
                "t.source, t.credential_id, t.deleted_at FROM message_tombstone t " +
                "JOIN message m ON m.message_id = t.message_id " +
                "WHERE t.message_id = ? AND t.account_id = ?",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.setString(2, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return mapTombstone(rs)
            }
        }
    }

    /** LIKE 模式：精确子串匹配，转义通配符防止关键字注入通配语义（OCH-1007 输入约束）。 */
    private fun likePattern(query: String): String =
        "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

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

    private fun mapRecall(rs: java.sql.ResultSet): RecallRecord = RecallRecord(
        messageId = rs.getString("message_id"),
        conversationId = rs.getString("conversation_id"),
        recalledBy = rs.getString("recalled_by"),
        serverSeq = rs.getLong("server_seq"),
        source = Source.valueOf(sourceEnumName(rs.getString("source"))),
        credentialId = rs.getString("credential_id"),
        recalledAt = rs.getString("recalled_at"),
    )

    private fun mapTombstone(rs: java.sql.ResultSet): TombstoneRecord = TombstoneRecord(
        messageId = rs.getString("message_id"),
        conversationId = rs.getString("conversation_id"),
        accountId = rs.getString("account_id"),
        deleteType = rs.getString("delete_type"),
        serverSeq = rs.getLong("server_seq"),
        source = Source.valueOf(sourceEnumName(rs.getString("source"))),
        credentialId = rs.getString("credential_id"),
        deletedAt = rs.getString("deleted_at"),
    )

    private fun sourceEnumName(wire: String): String = when (wire) {
        "app" -> "APP"
        "agent" -> "AGENT"
        "web" -> "WEB"
        "admin" -> "ADMIN"
        else -> throw MessageFieldException("source 枚举非法: $wire")
    }
}
