package openchat.core.message

import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.conversation.GroupAccessGuard
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.Connection
import java.sql.ResultSet

/**
 * 已读位置领域服务（FR-MSG-019 / FR-MSG-010 / 计划书 7.3 T-P2-02）。
 *
 * 判据锚点：
 * - FR-MSG-019：已读位置以服务端为唯一事实源，按（会话, 账号）一行存储——同一账号的
 *   全部设备共享同一游标，任一设备推进对所有设备立即生效，不存在设备本地副本；
 * - 单调不回退（FG-08）：推进值不超过当前已读位置时视为无状态变化，返回当前状态、
 *   不改写行（同步游标不动，避免产生无意义的变更事件）；
 * - 成员资格是读取与推进的授权底线（附录 F）：非会话参与者一律 OCH-3001；
 * - 未读数（FR-MSG-010）由服务端推导：已读位置之后、非本人发送的消息数；
 * - [serverSeq] 由调用方标准写管线第 6 步分配（与业务写同事务），作为本行同步游标。
 */
class ReadPositionService(private val db: SqliteDatabase) {

    /**
     * 推进已读位置（必须在调用方写事务内执行，标准写管线第 6 步或测试事务）：
     * 首次推进插入行，之后只在 [upToSeq] 严格大于当前值时更新；守卫逐项：
     * 会话存在且调用账号是参与者（OCH-3001）→ upToSeq 为正且不超过会话最新消息序号
     * （OCH-1007：不能把没收到的消息标记为已读）→ 单调前进才写行。
     */
    fun markRead(
        connection: Connection,
        conversationId: String,
        accountId: String,
        upToSeq: Long,
        writeServerSeq: Long,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): ReadPosition {
        // 成员资格经 guard 单点判定（T-P6-03 / AC-20）：群面 = group_member.status='active'
        val conversation = GroupAccessGuard(db).requireAccessConversation(conversationId, accountId)
        if (upToSeq < 1) {
            throw ReadPositionFieldException("已读位置必须为正的服务端序号: $upToSeq")
        }
        val lastSeq = conversation.lastSeq
        if (lastSeq == null || upToSeq > lastSeq) {
            throw ReadPositionFieldException(
                "已读位置不能超过会话最新消息序号: $upToSeq > ${lastSeq ?: "<无消息>"}",
            )
        }
        val existing = byConversationAndAccount(conversationId, accountId)
        if (existing != null && upToSeq <= existing.lastReadSeq) {
            // 单调不回退：无状态变化，不改写行、不推进同步游标（FR-MSG-019）
            return existing
        }
        if (writeServerSeq < 1) {
            throw ReadPositionFieldException("写入序号非法（必须为正）: $writeServerSeq")
        }
        if (existing == null) {
            connection.prepareStatement(
                "INSERT INTO message_read_position (conversation_id, account_id, last_read_seq, " +
                    "server_seq, source, credential_id, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, conversationId)
                statement.setString(2, accountId)
                statement.setLong(3, upToSeq)
                statement.setLong(4, writeServerSeq)
                statement.setString(5, source.wire())
                statement.setString(6, credentialId)
                statement.setString(7, now)
                statement.setString(8, now)
                statement.executeUpdate()
            }
        } else {
            connection.prepareStatement(
                "UPDATE message_read_position SET last_read_seq = ?, server_seq = ?, source = ?, " +
                    "credential_id = ?, updated_at = ?, row_version = row_version + 1 " +
                    "WHERE conversation_id = ? AND account_id = ?",
            ).use { statement ->
                statement.setLong(1, upToSeq)
                statement.setLong(2, writeServerSeq)
                statement.setString(3, source.wire())
                statement.setString(4, credentialId)
                statement.setString(5, now)
                statement.setString(6, conversationId)
                statement.setString(7, accountId)
                if (statement.executeUpdate() != 1) {
                    throw ReadPositionFieldException("已读位置行更新失败: $conversationId / $accountId")
                }
            }
        }
        // 计划书 4.2 第 7 步：已读位置是本账号状态（多设备共享游标，FR-MSG-019），
        // message.read 只发给本账号（每接收账号一行，共享本写全局序号，D-A-044；
        // 单调不回退的无状态变化路径已在上方提前返回，不发射无意义事件）。
        // 已读推进是会话级游标状态而非单条消息，资源定位到会话
        EventService(db).append(
            connection = connection,
            type = EventType.MESSAGE_READ,
            actorAccountId = accountId,
            source = source,
            resourceType = "conversation",
            resourceId = conversationId,
            recipientAccountIds = listOf(accountId),
            traceId = traceId,
            serverSeq = writeServerSeq,
            now = now,
        )
        return byConversationAndAccount(conversationId, accountId)!!
    }

    /** 当前已读位置；从未标记已读返回 null（响应中省略该字段，不填假值）。 */
    fun byConversationAndAccount(conversationId: String, accountId: String): ReadPosition? {
        db.connection.prepareStatement(
            "SELECT conversation_id, account_id, last_read_seq, server_seq, source, credential_id, " +
                "updated_at, row_version FROM message_read_position " +
                "WHERE conversation_id = ? AND account_id = ?",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return mapRow(rs)
            }
        }
    }

    /**
     * 未读数（FR-MSG-010）：已读位置之后、非本人发送、且未被本人仅自己删除的消息数；
     * 已撤回消息仍占位显示、计入未读。服务端推导，不落库计数（避免与消息行漂移）。
     */
    fun unreadCount(conversationId: String, accountId: String): Long {
        val lastReadSeq = byConversationAndAccount(conversationId, accountId)?.lastReadSeq ?: 0
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM message m WHERE m.conversation_id = ? AND m.server_seq > ? " +
                "AND m.sender_account_id <> ? AND NOT EXISTS (SELECT 1 FROM message_tombstone t " +
                "WHERE t.message_id = m.message_id AND t.account_id = ?)",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.setLong(2, lastReadSeq)
            statement.setString(3, accountId)
            statement.setString(4, accountId)
            statement.executeQuery().use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    /**
     * 本账号已读位置在 [afterServerSeq] 之后发生过的推进（多设备同步补拉数据源，
     * FR-MSG-019）：按推进时的全局写入序号升序，最多 [limit] 行。
     */
    fun changesFor(accountId: String, afterServerSeq: Long, limit: Int): List<ReadPosition> {
        require(limit > 0) { "同步 limit 必须为正" }
        if (afterServerSeq < 0) {
            throw ReadPositionFieldException("同步游标非法（不能为负）: $afterServerSeq")
        }
        return db.connection.prepareStatement(
            "SELECT conversation_id, account_id, last_read_seq, server_seq, source, credential_id, " +
                "updated_at, row_version FROM message_read_position " +
                "WHERE account_id = ? AND server_seq > ? ORDER BY server_seq ASC LIMIT ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setLong(2, afterServerSeq)
            statement.setInt(3, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<ReadPosition>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }
    }

    private fun mapRow(rs: ResultSet): ReadPosition = ReadPosition(
        conversationId = rs.getString("conversation_id"),
        accountId = rs.getString("account_id"),
        lastReadSeq = rs.getLong("last_read_seq"),
        serverSeq = rs.getLong("server_seq"),
        source = Source.valueOf(sourceEnumName(rs.getString("source"))),
        credentialId = rs.getString("credential_id"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    private fun sourceEnumName(wire: String): String = when (wire) {
        "app" -> "APP"
        "agent" -> "AGENT"
        "web" -> "WEB"
        "admin" -> "ADMIN"
        else -> throw ReadPositionFieldException("source 枚举非法: $wire")
    }
}
