package openchat.core.conversation

import openchat.persistence.SqliteDatabase

/**
 * 群成员资格只读查询（FR-GRP-003 / 006 / H09 / AC-20 / 计划书 5.2 M029 / T-P6-01）。
 *
 * 判据锚点：
 * - **成员资格是独立授权表**（附录 F / M029 `group_member`），绝不从 `conversation`
 *   行的 account_a_id / account_b_id 派生（群会话行那两列不承载成员语义，M028 头注）；
 * - **只认 active**：`left`（主动退出）与 `removed`（被移出）都不是成员。这是
 *   「被移除成员立即停止新群消息投递」（FR-GRP-006 / AC-20）可以被精确判定的唯一方式——
 *   成员集合每次实时按 status 判定，无缓存、无副本；
 * - **无第二套消息逻辑**（H09）：本查询是 [ConversationService.isMember] /
 *   [openchat.core.message.MessageService] 会话成员判定的唯一群面事实源；群消息与一对
 *   一消息走同一个 `MessageService` 方法，差异只在这个判定与接收面集合上；
 * - 群会话状态 `dissolved`（M028）为终态：解散后不得再发消息（判定见
 *   [isSendableGroup]），历史读取范围由 T-P6-03 / T-P6-04 接线。
 *
 * 本类只读、无主体类型分支（真人 / AI 成员同一行结构，FR-CON-006 / H02 同口径）。
 * 写侧（建群 / 邀请 / 退出 / 移除 / 角色）在 `server/group` 的 GroupService /
 * GroupMemberService（T-P6-01），本类被两者复用而非重复实现。
 */
class GroupMembershipQuery(private val db: SqliteDatabase) {

    /** 群会话行 `group_conversation` 的只读视图（群资料 + 状态）。 */
    data class GroupConversationRow(
        val conversationId: String,
        val serverId: String,
        val name: String,
        val createdBy: String,
        val status: String,
        val lastSeq: Long?,
        val createdAt: String,
        val updatedAt: String,
        val rowVersion: Long,
    ) {
        val dissolved: Boolean get() = status == DISSOLVED
        val active: Boolean get() = status == ACTIVE
    }

    /**
     * [accountId] 是否为 [conversationId] 的**有效群成员**（status = active）。
     * 非群会话 / 无该行 / 已退出 / 已移出一律 false（不区分，避免存在性探测）。
     */
    fun isActiveMember(conversationId: String, accountId: String): Boolean =
        db.connection.prepareStatement(
            "SELECT 1 FROM group_member WHERE conversation_id = ? AND account_id = ? " +
                "AND status = 'active'",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, accountId)
            statement.executeQuery().use { rs -> rs.next() }
        }

    /**
     * 群的有效成员账号集合（**升序**，事件接收面 / 投递面的唯一事实源）。
     * 被移除 / 已退出的成员不在集合内 —— AC-20「被移除成员不再收到新群消息事件」。
     */
    fun activeMemberIds(conversationId: String): List<String> =
        db.connection.prepareStatement(
            "SELECT account_id FROM group_member WHERE conversation_id = ? AND status = 'active' " +
                "ORDER BY account_id",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<String>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }

    /** 群的有效成员数（FR-GRP-002 成员上限判定的计数面）。 */
    fun activeMemberCount(conversationId: String): Int =
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM group_member WHERE conversation_id = ? AND status = 'active'",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    /** 账号当前参与的有效群数量（FR-GRP-002「每账号群数上限」计数面）。 */
    fun activeGroupCountFor(accountId: String): Int =
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM group_member gm JOIN group_conversation gc " +
                "ON gc.conversation_id = gm.conversation_id " +
                "WHERE gm.account_id = ? AND gm.status = 'active' AND gc.status = 'active'",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    /** 群会话行；不存在返回 null。 */
    fun groupById(conversationId: String): GroupConversationRow? =
        db.connection.prepareStatement(
            "SELECT conversation_id, server_id, name, created_by, status, last_seq, " +
                "created_at, updated_at, row_version FROM group_conversation " +
                "WHERE conversation_id = ?",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                GroupConversationRow(
                    conversationId = rs.getString("conversation_id"),
                    serverId = rs.getString("server_id"),
                    name = rs.getString("name"),
                    createdBy = rs.getString("created_by"),
                    status = rs.getString("status"),
                    lastSeq = rs.getObject("last_seq")?.let { rs.getLong("last_seq") },
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }

    /**
     * 群会话当前是否允许写入（发送消息 / 改动成员）：
     * 会话行为 group（而非 direct）**且**群行存在**且**未解散。
     * 群会话行缺失视为不可写（fail closed，不静默降级成「当作 direct 处理」）。
     */
    fun isSendableGroup(conversation: Conversation): Boolean {
        if (conversation.type != TYPE_GROUP) return false
        val group = groupById(conversation.conversationId) ?: return false
        return group.active
    }

    companion object {
        /**
         * 「[alias] 会话行对某账号可见」的 SQL 谓词（H09：读侧与写侧同一成员语义，无第二套）。
         *
         * - direct 行：参与者之一（M019 口径，逐字保留）；
         * - group 行：`group_member.status = 'active'`（独立授权表 M029；退出 / 移除后立即
         *   不可见，FR-GRP-006「历史可见范围」实时生效）。
         *
         * **占位符 3 个，均绑同一账号 ID**（顺序不可打乱：group 子查询 → a 列 → b 列）。
         * 供会话列表 / 搜索 / 同步变更流 / 媒体引用派生授权等读面复用，
         * 使群成员与一对一会话成员走完全相同的读路径（不引入群专属查询）。
         */
        fun memberPredicate(alias: String): String =
            "(CASE WHEN $alias.type = 'group' THEN EXISTS (" +
                "SELECT 1 FROM group_member gm WHERE gm.conversation_id = $alias.conversation_id " +
                "AND gm.account_id = ? AND gm.status = 'active') " +
                "ELSE ($alias.account_a_id = ? OR $alias.account_b_id = ?) END)"

        /** [memberPredicate] 需要的账号绑定位数（调用方按位数重复 setString 同一账号）。 */
        const val MEMBER_PREDICATE_PARAMS = 3

        /**
         * 「事件行 [eventAlias] 在**投递时刻**仍可交付给该账号」的 SQL 谓词（T-P6-03 / AC-20）。
         *
         * 与 `GroupAccessGuard.deliverableTo` 完全同一语义（两处口径一致，禁止各造一套）：
         * - 资源为群会话（`resource_type='conversation'` 且该会话 type='group'）：要求该群
         *   未解散 **且** 接收账号此刻仍是 active 成员；
         * - 资源为群会话内的消息（`resource_type='message'`，其会话 type='group'）：同上；
         * - 其余（一对一会话 / 账号级事件）：恒真，维持写入时刻接收面（关系解除的历史事件
         *   仍按既有语义交付，本谓词不改变该口径）。
         *
         * **占位符 2 个，均绑同一账号 ID。**
         */
        fun deliverablePredicate(eventAlias: String, accountSql: String = "?"): String =
            "(NOT EXISTS (SELECT 1 FROM conversation dc WHERE dc.conversation_id = $eventAlias.resource_id " +
                "AND dc.type = 'group' AND $eventAlias.resource_type = 'conversation') " +
                "AND NOT EXISTS (SELECT 1 FROM message dm JOIN conversation dc2 " +
                "ON dc2.conversation_id = dm.conversation_id WHERE dm.message_id = $eventAlias.resource_id " +
                "AND dc2.type = 'group' AND $eventAlias.resource_type = 'message') " +
                "OR EXISTS (SELECT 1 FROM group_conversation gc JOIN group_member gm " +
                "ON gm.conversation_id = gc.conversation_id WHERE gc.conversation_id = $eventAlias.resource_id " +
                "AND gc.status = 'active' AND gm.account_id = $accountSql AND gm.status = 'active' " +
                "AND $eventAlias.resource_type = 'conversation') " +
                "OR EXISTS (SELECT 1 FROM message dm3 JOIN group_conversation gc3 " +
                "ON gc3.conversation_id = dm3.conversation_id JOIN group_member gm3 " +
                "ON gm3.conversation_id = dm3.conversation_id WHERE dm3.message_id = $eventAlias.resource_id " +
                "AND gc3.status = 'active' AND gm3.account_id = $accountSql AND gm3.status = 'active' " +
                "AND $eventAlias.resource_type = 'message'))"

        /** [deliverablePredicate] 需要的账号绑定位数（调用方按位数重复 setString 同一账号）。 */
        const val DELIVERABLE_PREDICATE_PARAMS = 2

        /** conversation.type 登记值（M028 扩展）；direct 由 M019 登记。 */
        const val TYPE_DIRECT = "direct"
        const val TYPE_GROUP = "group"

        /** group_conversation.status 登记值（M028）。 */
        const val ACTIVE = "active"
        const val DISSOLVED = "dissolved"
    }
}
