package openchat.core.conversation

import openchat.core.event.EventRow
import openchat.persistence.SqliteDatabase

/**
 * 群成员资格鉴权中间件（T-P6-03 / FR-GRP-006 / AC-20）。
 *
 * 判据锚点：
 * - **一处判定**：会话可访问性只经 [canAccess] / [requireAccess] / [requireAccessConversation]，
 *   群面唯一事实源是 `group_member.status='active'`（[GroupMembershipQuery]）与群状态
 *   `group_conversation.status='active'`；一对一沿用会话行双方列语义（M019 零变化）。
 *   历史 / 搜索 / 撤回 / 已读四个读面与事件投递面共用本入口，不引入第二条判定路径
 *   （H09 无第二套消息逻辑）。
 * - **投递面逐项校验**（[deliverableTo]）：群消息事件与群会话事件的资源在**投递时刻**
 *   再校验一次接收账号的当前成员资格，被移除 / 已退出成员不再获得交付（AC-20
 *   「被移除成员立即停止新消息投递」）；资格实时读库、无缓存副本（D-A-073 同口径）。
 *   同一语义的 SQL 形态见 [GroupMembershipQuery.deliverablePredicate]，供事件补拉与
 *   Webhook 投递在选取阶段直接排除（两处口径一致，禁止各自造谓词）。
 * - **同形拒绝**：[requireAccess] 对「无该会话」「非成员」「群已解散 / 群行缺失」一律
 *   [ConversationNotMemberException]（OCH-3001），不暴露会话 / 群的存在性与成员构成
 *   （D-A-061 / D-A-075 同形先例）。
 *
 * 本类是只读判定，不写库、不进写事务；调用方各自的事务边界不变。
 */
class GroupAccessGuard(private val db: SqliteDatabase) {

    private val conversations = ConversationService(db)
    private val groups = GroupMembershipQuery(db)

    /**
     * 是否可访问该会话（不抛异常版本，供列表过滤与投递面判别）。
     * 会话不存在 / 非成员 / 群已解散 / 群行缺失一律 false。
     */
    fun canAccess(conversationId: String, accountId: String): Boolean = lookup(conversationId, accountId) != null

    /**
     * 成员资格守卫：不可访问即抛 [ConversationNotMemberException]（OCH-3001 同形）。
     * 历史 / 搜索 / 撤回 / 已读 / 投递五面共用本入口。
     */
    fun requireAccess(conversationId: String, accountId: String) {
        requireAccessConversation(conversationId, accountId)
    }

    /**
     * 守卫并返回会话行（读面需要 `last_seq` 等字段时用，避免「先守卫再查一次」的双读口径）。
     */
    fun requireAccessConversation(conversationId: String, accountId: String): Conversation =
        lookup(conversationId, accountId) ?: throw ConversationNotMemberException(
            "账号不是会话参与者，无权访问该会话（群面为群成员资格失效或群已解散）: $accountId",
        )

    /**
     * 单点判定：会话存在 → 成员资格 → 群未解散。群动作一律按 `group_member.status` 与
     * `group_conversation.status` 实时判定；非群会话只看会话行双方列。
     */
    private fun lookup(conversationId: String, accountId: String): Conversation? {
        val conversation = try {
            conversations.byId(conversationId)
        } catch (_: ConversationNotFoundException) {
            return null
        }
        if (conversation.type != GroupMembershipQuery.TYPE_GROUP) {
            val member = accountId == conversation.accountAId || accountId == conversation.accountBId
            return if (member) conversation else null
        }
        // 群面：群行必须存在且未解散（群行缺失 fail closed，不降级为 direct 语义）
        val group = groups.groupById(conversationId) ?: return null
        if (!group.active) return null
        return if (groups.isActiveMember(conversationId, accountId)) conversation else null
    }

    /**
     * 投递面逐项校验（AC-20）：事件 [row] 的资源若是群会话或群会话内的消息，则接收账号
     * 必须**此刻**仍是该群有效成员；非群资源（一对一会话 / 账号级事件）沿用写入时刻的
     * 接收面，不重复判定（关系解除的历史事件仍按既有语义交付，不在本任务改变）。
     */
    fun deliverableTo(row: EventRow, accountId: String): Boolean {
        val conversationId = when (row.resourceType) {
            RESOURCE_CONVERSATION -> row.resourceId
            RESOURCE_MESSAGE -> messageConversationId(row.resourceId) ?: return true
            else -> return true
        }
        val conversation = try {
            conversations.byId(conversationId)
        } catch (_: ConversationNotFoundException) {
            return true
        }
        if (conversation.type != GroupMembershipQuery.TYPE_GROUP) return true
        return canAccess(conversationId, accountId)
    }

    /** 投递面批量过滤：只保留此刻仍有资格接收的行（保持原顺序，不重排事件流）。 */
    fun filterDeliverable(rows: List<EventRow>, accountId: String): List<EventRow> =
        rows.filter { deliverableTo(it, accountId) }

    private fun messageConversationId(messageId: String): String? =
        db.connection.prepareStatement("SELECT conversation_id FROM message WHERE message_id = ?").use { statement ->
            statement.setString(1, messageId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    companion object {
        /** 事件行的会话资源类型（events.yaml 登记值）。 */
        const val RESOURCE_CONVERSATION = "conversation"

        /** 事件行的消息资源类型（events.yaml 登记值；群消息事件用此类型，T-P6-01）。 */
        const val RESOURCE_MESSAGE = "message"
    }
}
