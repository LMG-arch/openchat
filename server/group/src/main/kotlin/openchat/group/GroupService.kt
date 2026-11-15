package openchat.group

import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.AccountStatus
import openchat.core.conversation.GroupMembershipQuery
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.core.relation.AccountRef
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.Connection

/**
 * 群会话领域服务（FR-GRP-001 / 002 / 003 / 008 / FR-MSG-020 / H09 / T-P6-01 / M028）。
 *
 * 判据锚点：
 * - FR-GRP-001：任何 active 账号可建群并邀请本实例账号（建群时创建者恒为 owner 成员）；
 * - FR-GRP-002：每账号群数上限与建群时首批成员上限由 [GroupLimits] 注入，超限明确拒绝；
 * - FR-GRP-003：群资料（名称 / 创建者 / 状态 / 最后消息序号）+ 成员记录（M029）；
 * - FR-GRP-008：跨服成员邀请以 OCH-1003 明确拒绝（[AccountRef.resolveLocal] 既有路径）；
 * - **H09 / FR-MSG-020**：群会话在 `conversation` 行 `type='group'`，消息完全走既有
 *   `MessageService`（同一方法、同一序号、同一撤回 / 删除 / 已读 / 搜索 / 引用 / 转发 /
 *   媒体规则），本任务不引入任何第二套消息逻辑。
 *
 * 群会话行 `account_a_id` / `account_b_id` 均填创建者（M028 头注：这两列在群会话上
 * **不承载成员语义**，仅沿用既有行结构）。成员判定唯一事实源是 `group_member`。
 *
 * 写方法必须在调用方写事务内执行（标准写管线或测试事务）。
 */
class GroupService(
    private val db: SqliteDatabase,
    private val limits: GroupLimits,
) {

    private val groups = GroupMembershipQuery(db)

    // ---------- 建群（FR-GRP-001 / 002 / 003） ----------

    /**
     * 创建群：创建者 active → 每账号群数上限 → 名称合法 → 插入会话行（type=group）+
     * 群资料行 + 创建者 owner 成员行 → 邀请首批成员（逐个走 [GroupMemberService.invite]
     * 的全量守卫，含成员上限）→ 发射 conversation.group_created。
     *
     * 任一步失败即抛出，由调用方事务整体回滚（不留半成品群）。
     */
    fun create(
        connection: Connection,
        creatorAccountId: String,
        name: String,
        initialMemberRefs: List<String> = emptyList(),
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Group {
        requireActiveAccount(creatorAccountId)
        validateName(name)
        if (groups.activeGroupCountFor(creatorAccountId) + 1 > limits.maxGroupsPerAccount) {
            throw GroupLimitExceededException(
                "每账号群数已达上限（OCH_GROUP_MAX_PER_ACCOUNT=${limits.maxGroupsPerAccount}，" +
                    "FR-GRP-002）: $creatorAccountId 当前参与 " +
                    "${groups.activeGroupCountFor(creatorAccountId)} 个有效群",
            )
        }
        val serverId = AccountRef.localServerId(db)
        val conversationId = UuidV7.generate()
        // 会话行：群会话两列不承载成员语义（M028 头注），统一填创建者
        connection.prepareStatement(
            "INSERT INTO conversation (conversation_id, type, account_a_id, account_b_id, created_by, " +
                "created_at, updated_at) VALUES (?, 'group', ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, creatorAccountId)
            statement.setString(3, creatorAccountId)
            statement.setString(4, creatorAccountId)
            statement.setString(5, now)
            statement.setString(6, now)
            statement.executeUpdate()
        }
        connection.prepareStatement(
            "INSERT INTO group_conversation (conversation_id, server_id, name, created_by, status, " +
                "source, credential_id, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, 'active', ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, serverId)
            statement.setString(3, name.trim())
            statement.setString(4, creatorAccountId)
            statement.setString(5, source.wire())
            statement.setString(6, credentialId)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.executeUpdate()
        }
        val members = GroupMemberService(db, limits)
        members.insertActiveRow(
            connection, conversationId, creatorAccountId, GroupRole.OWNER, source, credentialId, now,
        )
        // 首批成员走同一邀请路径（成员上限、跨服、active 校验全部复用，无第二套逻辑）
        initialMemberRefs.distinct().forEach { ref ->
            members.invite(
                connection = connection,
                conversationId = conversationId,
                inviterAccountId = creatorAccountId,
                inviteeRef = ref,
                source = source,
                credentialId = credentialId,
                now = now,
                traceId = traceId,
            )
        }
        EventService(db).append(
            connection = connection,
            type = EventType.CONVERSATION_GROUP_CREATED,
            actorAccountId = creatorAccountId,
            source = source,
            resourceType = "conversation",
            resourceId = conversationId,
            recipientAccountIds = groups.activeMemberIds(conversationId),
            traceId = traceId,
            now = now,
        )
        return byId(conversationId)
    }

    // ---------- 资料变更（FR-GRP-003 / 005 的领域面） ----------

    /** 修改群名称：仅 owner / admin；群未解散；名称合法。 */
    fun rename(
        connection: Connection,
        conversationId: String,
        operatorAccountId: String,
        newName: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Group {
        requireActiveGroup(conversationId)
        val operator = requireManager(conversationId, operatorAccountId)
        if (operator.role != GroupRole.OWNER && operator.role != GroupRole.ADMIN) {
            throw GroupAccessDeniedException("仅群主或管理员可修改群资料（FR-GRP-003）: $operatorAccountId")
        }
        validateName(newName)
        connection.prepareStatement(
            "UPDATE group_conversation SET name = ?, source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE conversation_id = ?",
        ).use { statement ->
            statement.setString(1, newName.trim())
            statement.setString(2, source.wire())
            statement.setString(3, credentialId)
            statement.setString(4, now)
            statement.setString(5, conversationId)
            if (statement.executeUpdate() != 1) {
                throw GroupNotFoundException("群会话不存在: $conversationId")
            }
        }
        EventService(db).append(
            connection = connection,
            type = EventType.CONVERSATION_GROUP_UPDATED,
            actorAccountId = operatorAccountId,
            source = source,
            resourceType = "conversation",
            resourceId = conversationId,
            recipientAccountIds = groups.activeMemberIds(conversationId),
            traceId = traceId,
            now = now,
        )
        return byId(conversationId)
    }

    // ---------- 解散（FR-GRP-003 群状态终态） ----------

    /**
     * 解散群（仅 owner）：群行 status → dissolved；成员行全部置 removed（移除者为 owner，
     * 记录完整）；发射 conversation.group_dissolved 给**解散前**的有效成员全集（解散后
     * 无人是成员，接收面取变更前集合——这是唯一正确的语义：通知发生在解散那一刻）。
     */
    fun dissolve(
        connection: Connection,
        conversationId: String,
        operatorAccountId: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Group {
        requireActiveGroup(conversationId)
        val operator = requireManager(conversationId, operatorAccountId)
        if (operator.role != GroupRole.OWNER) {
            throw GroupAccessDeniedException("仅群主可解散群（FR-GRP-003）: $operatorAccountId")
        }
        // 解散通知的接收面 = 解散那一刻的有效成员（必须先取，后置状态）
        val recipients = groups.activeMemberIds(conversationId)
        connection.prepareStatement(
            "UPDATE group_conversation SET status = 'dissolved', source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE conversation_id = ?",
        ).use { statement ->
            statement.setString(1, source.wire())
            statement.setString(2, credentialId)
            statement.setString(3, now)
            statement.setString(4, conversationId)
            if (statement.executeUpdate() != 1) {
                throw GroupNotFoundException("群会话不存在: $conversationId")
            }
        }
        connection.prepareStatement(
            "UPDATE group_member SET status = 'removed', removed_at = ?, removed_by = ?, " +
                "source = ?, credential_id = ?, updated_at = ?, row_version = row_version + 1 " +
                "WHERE conversation_id = ? AND status = 'active'",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, operatorAccountId)
            statement.setString(3, source.wire())
            statement.setString(4, credentialId)
            statement.setString(5, now)
            statement.setString(6, conversationId)
            statement.executeUpdate()
        }
        EventService(db).append(
            connection = connection,
            type = EventType.CONVERSATION_GROUP_DISSOLVED,
            actorAccountId = operatorAccountId,
            source = source,
            resourceType = "conversation",
            resourceId = conversationId,
            recipientAccountIds = recipients,
            traceId = traceId,
            now = now,
        )
        return byId(conversationId)
    }

    // ---------- 读侧 ----------

    /** 按会话 ID 取群视图；不存在 [GroupNotFoundException]（OCH-3001 同形）。 */
    fun byId(conversationId: String): Group {
        val row = groups.groupById(conversationId)
            ?: throw GroupNotFoundException("群会话不存在: $conversationId")
        return row.toGroup(groups.activeMemberCount(conversationId))
    }

    /**
     * 群详情读守卫（T-P6-02 / FR-GRP-006 / AC-20）：调用者必须是当前有效成员。
     * 非成员 / 无该群 / 群行缺失一律 [GroupNotFoundException]（OCH-3001 同形），
     * 不暴露群存在性与成员构成。成员判定只认 `group_member.status='active'`。
     */
    fun forMember(conversationId: String, accountId: String): Group {
        if (groups.groupById(conversationId) == null) {
            throw GroupNotFoundException("群会话不存在: $conversationId")
        }
        if (!groups.isActiveMember(conversationId, accountId)) {
            throw GroupNotFoundException("账号不是该群的有效成员: $conversationId")
        }
        return byId(conversationId)
    }

    /** 账号参与的**有效**群（active 成员 + 群未解散），按最近消息时间倒序（会话列表口径）。 */
    fun listFor(accountId: String): List<Group> =
        db.connection.prepareStatement(
            "SELECT gc.conversation_id FROM group_conversation gc " +
                "JOIN group_member gm ON gm.conversation_id = gc.conversation_id " +
                "LEFT JOIN conversation c ON c.conversation_id = gc.conversation_id " +
                "WHERE gm.account_id = ? AND gm.status = 'active' AND gc.status = 'active' " +
                "ORDER BY COALESCE(c.last_message_at, c.created_at) DESC, gc.conversation_id DESC",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Group>()
                while (rs.next()) out.add(byId(rs.getString(1)))
                out
            }
        }

    // ---------- 内部 ----------

    private fun validateName(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw GroupFieldException("群名称不能为空（OCH-1007）")
        if (trimmed.length > MAX_NAME_LENGTH) {
            throw GroupFieldException("群名称超过 $MAX_NAME_LENGTH 字（OCH-1007）: ${trimmed.length}")
        }
    }

    private fun requireActiveGroup(conversationId: String): GroupMembershipQuery.GroupConversationRow {
        val row = groups.groupById(conversationId)
            ?: throw GroupNotFoundException("群会话不存在: $conversationId")
        if (!row.active) throw GroupUnavailableException("群已解散: $conversationId")
        return row
    }

    private fun requireManager(conversationId: String, accountId: String): GroupMember {
        val member = GroupMemberService(db, limits).findBy(conversationId, accountId)
        if (member == null || !member.active) {
            throw GroupAccessDeniedException("账号不是该群的有效成员: $accountId")
        }
        return member
    }

    private fun requireActiveAccount(accountId: String) {
        val account = AccountService(db).byId(accountId)
        if (account.status != AccountStatus.ACTIVE) {
            throw GroupAccountUnavailableException(
                "账号不在可交互状态（${account.status.wire}）: $accountId",
            )
        }
    }

    companion object {
        /** 群名称长度上限（M028 CHECK length(name) <= 64，领域侧同值守卫）。 */
        const val MAX_NAME_LENGTH = 64
    }
}
