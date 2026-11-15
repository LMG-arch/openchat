package openchat.core.conversation

import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.event.EventService
import openchat.core.relation.AccountRef
import openchat.core.relation.PairState
import openchat.core.relation.RelationService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7

/**
 * 一对一会话领域服务（FR-MSG-020 / 010 / 012 / T-P2-01）。
 *
 * - 同一双方唯一：无序对规范化（accountA < accountB）+ 唯一索引；重复发起返回既有会话；
 * - FR-MSG-012：建立会话要求双方已建立关系且互不屏蔽；关系解除 / 屏蔽后是否可继续
 *   发消息由 [openchat.core.message.MessageService] 在发送时实时判定（FR-CON-010：
 *   唯一事实源 relation 表，本表不复制关系状态）；
 * - last_seq / last_message_at 由消息服务与消息行同事务刷新（会话列表排序与摘要 FR-MSG-010）；
 * - 群会话随 T-P6-01 复用本服务扩展（FR-MSG-020 三形态共用，无第二套会话逻辑）。
 *
 * 本服务无任何主体类型分支（FR-CON-006 / H02 同口径）。
 */
class ConversationService(private val db: SqliteDatabase) {

    /**
     * 发起（或返回既有）direct 会话（FR-MSG-012）：双方必须均 active、已建立关系且互不屏蔽。
     * 同一双方重复发起幂等返回同一会话行；无关系 / 已屏蔽分别以明确语义拒绝。
     * [source] 为调用方标准写管线的事实：新会话创建时发射 conversation.direct_created
     * （计划书 4.2 第 7 步，每接收账号一行）。事件序号在同一写事务内从单一全局分配器
     * 取新序号（T-P2-10 修正 D-A-044 锚点规则的适用边界）：首条消息写同时产生
     * direct_created 与 message.created 两个逻辑事件且接收账号重合，唯一索引
     * (server_seq, recipient_account_id) 守卫「每接收账号每写至多一个事件」——主事实
     * message.created 保持继承写序号（消息行 server_seq 与事件游标对齐，同步口径不变），
     * 辅事实 direct_created 不复用写序号而是分配器取新序号，不引入第二套序号机制；
     * 未在写管线内（source 为空，领域测试事务）不发射——事件来源不采信默认值。
     */
    fun ensureDirect(
        requesterAccountId: String,
        otherRef: String,
        source: Source? = null,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Conversation {
        val localServerId = AccountRef.localServerId(db)
        val other = AccountRef.resolveLocal(otherRef, localServerId, otherRef)
        if (other == requesterAccountId) {
            throw ConversationFieldException("不能与自己建立会话")
        }
        ConversationAccounts.requireBothActive(db, requesterAccountId, other)
        when (RelationService(db).statusBetween(requesterAccountId, other, now = now).state) {
            PairState.ESTABLISHED -> Unit
            PairState.BLOCKED ->
                throw ConversationBlockedException("双方存在屏蔽，不得建立会话（FR-GOV-004）")
            else ->
                throw ConversationNotEstablishedException("双方尚无已建立关系，不得发起会话（FR-MSG-012）")
        }
        val (a, b) = RelationService.canonical(requesterAccountId, other)
        directByPair(a, b)?.let { return it }
        val conversationId = UuidV7.generate()
        db.connection.prepareStatement(
            "INSERT INTO conversation (conversation_id, type, account_a_id, account_b_id, created_by, " +
                "created_at, updated_at) VALUES (?, 'direct', ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, a)
            statement.setString(3, b)
            statement.setString(4, requesterAccountId)
            statement.setString(5, now)
            statement.setString(6, now)
            statement.executeUpdate()
        }
        // 计划书 4.2 第 7 步：新会话创建对双方可见，conversation.direct_created 发给双方
        // （幂等重入路径已在上方提前返回，不重复发射）。序号在调用方事务内由分配器分配
        // （[EventService.append] serverSeq 缺省路径，单一全局序号，T-P2-10 修正见上）。
        if (source != null) {
            EventService(db).append(
                connection = db.connection,
                type = EventType.CONVERSATION_DIRECT_CREATED,
                actorAccountId = requesterAccountId,
                source = source,
                resourceType = "conversation",
                resourceId = conversationId,
                recipientAccountIds = listOf(a, b),
                traceId = traceId,
                now = now,
            )
        }
        return directByPair(a, b)!!
    }

    /** 按 ID 查询会话；不存在抛 [ConversationNotFoundException]。 */
    fun byId(conversationId: String): Conversation {
        db.connection.prepareStatement(
            "SELECT conversation_id, type, account_a_id, account_b_id, created_by, last_seq, " +
                "last_message_at, created_at, updated_at, row_version FROM conversation " +
                "WHERE conversation_id = ?",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw ConversationNotFoundException(conversationId)
                return mapRow(rs)
            }
        }
    }

    /** 同一双方的 direct 会话（无序对规范化）；无行返回 null。 */
    fun directByPair(accountIdA: String, accountIdB: String): Conversation? {
        val (a, b) = RelationService.canonical(accountIdA, accountIdB)
        db.connection.prepareStatement(
            "SELECT conversation_id, type, account_a_id, account_b_id, created_by, last_seq, " +
                "last_message_at, created_at, updated_at, row_version FROM conversation " +
                "WHERE type = 'direct' AND account_a_id = ? AND account_b_id = ?",
        ).use { statement ->
            statement.setString(1, a)
            statement.setString(2, b)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return mapRow(rs)
            }
        }
    }

    /**
     * [accountId] 是否为会话成员（T-P6-01 群面扩展，H09）：
     * - `direct`：恰为两个参与者之一（M019 行语义，零变化）；
     * - `group`：**只看 `group_member.status = 'active'`**（独立授权表，M029）——
     *   conversation 行的两列在群会话上不承载成员语义，绝不参与判定。
     * 已退出 / 已移出的成员立即不是成员（AC-20 / FR-GRP-006），非群会话无群行亦为 false。
     */
    fun isMember(conversationId: String, accountId: String): Boolean {
        val conversation = byId(conversationId)
        return when (conversation.type) {
            GroupMembershipQuery.TYPE_GROUP ->
                GroupMembershipQuery(db).isActiveMember(conversationId, accountId)
            else -> accountId == conversation.accountAId || accountId == conversation.accountBId
        }
    }

    /** 成员判定守卫入口：非成员抛 [ConversationNotMemberException]（OCH-3001 语义）。 */
    fun requireMember(conversationId: String, accountId: String): Conversation {
        val conversation = byId(conversationId)
        val member = when (conversation.type) {
            GroupMembershipQuery.TYPE_GROUP ->
                GroupMembershipQuery(db).isActiveMember(conversationId, accountId)
            else -> accountId == conversation.accountAId || accountId == conversation.accountBId
        }
        if (!member) {
            throw ConversationNotMemberException("账号不是会话参与者，无权访问该会话: $accountId")
        }
        return conversation
    }

    /**
     * 账号的会话列表（只可见自己的会话，FR-CON-004 同口径）：按最近消息时间倒序、
     * 无消息会话按创建时间倒序（FR-MSG-010 会话列表数据源）。
     */
    fun listFor(accountId: String): List<Conversation> {
        val sql = "SELECT conversation_id, type, account_a_id, account_b_id, created_by, last_seq, " +
            "last_message_at, created_at, updated_at, row_version FROM conversation " +
            "WHERE account_a_id = ? OR account_b_id = ? " +
            "ORDER BY last_message_at DESC, created_at DESC, conversation_id DESC"
        return db.connection.prepareStatement(sql).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, accountId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Conversation>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }
    }

    /**
     * 与消息行同事务刷新会话最近消息游标（计划书 4.2 第 6 步：同一事务原子生效）。
     * 调用方必须持有写事务（标准写管线第 6 步或测试事务）。
     */
    fun touchLastMessage(conversationId: String, serverSeq: Long, messageAt: String, now: String) {
        db.connection.prepareStatement(
            "UPDATE conversation SET last_seq = ?, last_message_at = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE conversation_id = ?",
        ).use { statement ->
            statement.setLong(1, serverSeq)
            statement.setString(2, messageAt)
            statement.setString(3, now)
            statement.setString(4, conversationId)
            if (statement.executeUpdate() != 1) {
                throw ConversationNotFoundException(conversationId)
            }
        }
    }

    private fun mapRow(rs: java.sql.ResultSet): Conversation = Conversation(
        conversationId = rs.getString("conversation_id"),
        type = rs.getString("type"),
        accountAId = rs.getString("account_a_id"),
        accountBId = rs.getString("account_b_id"),
        createdBy = rs.getString("created_by"),
        lastSeq = rs.getObject("last_seq")?.let { rs.getLong("last_seq") },
        lastMessageAt = rs.getString("last_message_at"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )
}
