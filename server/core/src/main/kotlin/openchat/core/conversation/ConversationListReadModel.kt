package openchat.core.conversation

import openchat.contracts.model.Source
import openchat.core.message.MessageService
import openchat.core.message.ReadPosition
import openchat.persistence.SqliteDatabase

/**
 * 会话列表读模型（FR-MSG-010 / 计划书 7.3 T-P2-02）。
 *
 * 判据锚点：
 * - FR-MSG-010：会话列表提供最近消息摘要、时间、未读数；只包含调用者自己参与的会话
 *   （FR-CON-004 同口径），对方参与者随行返回；
 * - 未读数（FR-MSG-010）服务端推导：已读位置之后、非本人发送的消息数（与
 *   [openchat.core.message.ReadPositionService.unreadCount] 同口径，SQL 推导不落库）；
 * - keyset 游标分页（手册 2.6 / CFG-39、40）：排序键 = COALESCE(last_message_at, created_at)
 *   倒序、conversation_id 倒序（契约 ConversationListPage 登记的排序键）；游标边界由
 *   调用方从不可伪造游标解析后传入，畸形游标在接口层以 OCH-4004 拒绝；多取一条探测
 *   has_more（limit+1 模式），next_cursor 取本页最后一项的排序键与 ID；
 * - 最近消息正文 / 发送者随行返回（摘要数据源 FR-MSG-010）；无消息会话对应字段缺失
 *   （手册 2.4：字段缺失时省略而不是填假值）。
 */
class ConversationListReadModel(private val db: SqliteDatabase) {

    /** 会话列表项（对应契约 ConversationSummary）。 */
    data class ConversationSummaryItem(
        val conversationId: String,
        val type: String,
        val counterpartAccountId: String,
        val lastSeq: Long?,
        val lastMessageAt: String?,
        val lastMessageSenderAccountId: String?,
        val lastMessageContent: String?,
        val unreadCount: Long,
        val readPosition: ReadPosition?,
        val createdAt: String,
    )

    /** 会话列表分页（对应契约 ConversationListPage；游标由接口层编码为不透明串）。 */
    data class ConversationListPage(
        val items: List<ConversationSummaryItem>,
        val hasMore: Boolean,
        /** 本页最后一项的（排序键, 会话 ID），无更多时为 null。 */
        val lastSortKey: String?,
        val lastConversationId: String?,
    )

    /**
     * [accountId] 的会话列表：keyset 游标分页。[cursorSortKey] / [cursorConversationId]
     * 为上一页末项边界（均为 null 时从头开始），排序键 COALESCE(last_message_at, created_at)
     * 倒序、conversation_id 倒序；最多 [limit] 条。
     */
    fun pageFor(
        accountId: String,
        cursorSortKey: String?,
        cursorConversationId: String?,
        limit: Int,
    ): ConversationListPage {
        require(limit > 0) { "分页 limit 必须为正" }
        require(
            (cursorSortKey == null && cursorConversationId == null) ||
                (cursorSortKey != null && cursorConversationId != null),
        ) { "游标边界必须成对出现" }
        val sql = buildString {
            append(
                "SELECT c.conversation_id, c.type, c.account_a_id, c.account_b_id, c.last_seq, " +
                    "c.last_message_at, c.created_at, " +
                    "(SELECT m.sender_account_id FROM message m WHERE m.conversation_id = c.conversation_id " +
                    "ORDER BY m.server_seq DESC LIMIT 1) AS last_sender, " +
                    // 最近消息摘要按读者视角降级（T-P2-03）：已撤回 →「已撤回」占位；被当前
                    // 读者仅自己删除 → 摘要省略（不填假值）；其余回放原文
                    "(SELECT CASE WHEN r.message_id IS NOT NULL THEN '" + MessageService.RECALLED_PLACEHOLDER + "' " +
                    "WHEN t.message_id IS NOT NULL THEN NULL ELSE m.content END " +
                    "FROM message m " +
                    "LEFT JOIN message_recall r ON r.message_id = m.message_id " +
                    "LEFT JOIN message_tombstone t ON t.message_id = m.message_id AND t.account_id = ? " +
                    "WHERE m.conversation_id = c.conversation_id " +
                    "ORDER BY m.server_seq DESC LIMIT 1) AS last_content, " +
                    "(SELECT COUNT(*) FROM message m WHERE m.conversation_id = c.conversation_id " +
                    "AND m.server_seq > COALESCE(r.last_read_seq, 0) AND m.sender_account_id <> ? " +
                    "AND NOT EXISTS (SELECT 1 FROM message_tombstone t2 " +
                    "WHERE t2.message_id = m.message_id AND t2.account_id = ?)) AS unread_count, ",
            )
            append(
                "r.last_read_seq AS rp_last_read_seq, r.server_seq AS rp_server_seq, " +
                    "r.source AS rp_source, r.credential_id AS rp_credential_id, " +
                    "r.updated_at AS rp_updated_at, r.row_version AS rp_row_version " +
                    "FROM conversation c " +
                    "LEFT JOIN message_read_position r ON r.conversation_id = c.conversation_id AND r.account_id = ? " +
                    "WHERE " + GroupMembershipQuery.memberPredicate("c"),
            )
            if (cursorSortKey != null) {
                append(
                    " AND (COALESCE(c.last_message_at, c.created_at) < ? " +
                        "OR (COALESCE(c.last_message_at, c.created_at) = ? AND c.conversation_id < ?))",
                )
            }
            append(" ORDER BY COALESCE(c.last_message_at, c.created_at) DESC, c.conversation_id DESC LIMIT ?")
        }
        return db.connection.prepareStatement(sql).use { statement ->
            var i = 1
            statement.setString(i++, accountId) // last_content 子查询的读者 tombstone JOIN
            statement.setString(i++, accountId) // unread_count 子查询的排除本人
            statement.setString(i++, accountId) // unread_count 子查询的读者 tombstone
            statement.setString(i++, accountId) // read position JOIN
            // 会话成员资格（H09：direct 参与者 / group 有效成员，同一谓词三占位）
            repeat(GroupMembershipQuery.MEMBER_PREDICATE_PARAMS) { statement.setString(i++, accountId) }
            if (cursorSortKey != null) {
                statement.setString(i++, cursorSortKey)
                statement.setString(i++, cursorSortKey)
                statement.setString(i++, cursorConversationId)
            }
            statement.setInt(i, limit + 1) // limit+1 模式探测 has_more
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<ConversationSummaryItem>()
                while (rs.next()) rows.add(mapSummary(rs, accountId))
                val hasMore = rows.size > limit
                val page = rows.take(limit)
                ConversationListPage(
                    items = page,
                    hasMore = hasMore,
                    lastSortKey = page.lastOrNull()?.let { it.lastMessageAt ?: it.createdAt },
                    lastConversationId = page.lastOrNull()?.conversationId,
                )
            }
        }
    }

    private fun mapSummary(rs: java.sql.ResultSet, accountId: String): ConversationSummaryItem {
        val conversationId = rs.getString("conversation_id")
        val accountAId = rs.getString("account_a_id")
        val accountBId = rs.getString("account_b_id")
        // 对方参与者：direct 恰为两个参与者之一（FR-MSG-020）
        val counterpart = if (accountBId == accountId) accountAId else accountBId
        val readPosition = if (rs.getString("rp_last_read_seq") == null) {
            null
        } else {
            ReadPosition(
                conversationId = conversationId,
                accountId = accountId,
                lastReadSeq = rs.getLong("rp_last_read_seq"),
                serverSeq = rs.getLong("rp_server_seq"),
                source = Source.valueOf(sourceEnumName(rs.getString("rp_source"))),
                credentialId = rs.getString("rp_credential_id"),
                updatedAt = rs.getString("rp_updated_at"),
                rowVersion = rs.getLong("rp_row_version"),
            )
        }
        return ConversationSummaryItem(
            conversationId = conversationId,
            type = rs.getString("type"),
            counterpartAccountId = counterpart,
            lastSeq = rs.getObject("last_seq")?.let { rs.getLong("last_seq") },
            lastMessageAt = rs.getString("last_message_at"),
            lastMessageSenderAccountId = rs.getString("last_sender"),
            lastMessageContent = rs.getString("last_content"),
            unreadCount = rs.getLong("unread_count"),
            readPosition = readPosition,
            createdAt = rs.getString("created_at"),
        )
    }

    private fun sourceEnumName(wire: String): String = when (wire) {
        "app" -> "APP"
        "agent" -> "AGENT"
        "web" -> "WEB"
        "admin" -> "ADMIN"
        else -> throw ConversationFieldException("source 枚举非法: $wire")
    }
}
