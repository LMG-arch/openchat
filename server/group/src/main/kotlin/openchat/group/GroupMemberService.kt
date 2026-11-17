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
 * 群成员领域服务（FR-GRP-001—003 / 006 / 008 / T-P6-01 / M029）。
 *
 * 判据锚点：
 * - FR-GRP-001：邀请**本实例**账号（跨服 `uuid@serverId` 由 [AccountRef.resolveLocal]
 *   以 OCH-1003 明确拒绝，FR-GRP-008，不新增拒绝路径）；真人与 AI 成员同一行结构同一判定；
 * - FR-GRP-002：加入使有效成员数超过注入上限即 [GroupLimitExceededException]，
 *   **不静默截断**、不部分成功（同一写事务内整体回滚由调用方保证）；
 * - FR-GRP-003：一行持久承载角色 / 状态 / 加入退出移除记录；行**永不删除**，
 *   重新加入复用同一行并刷新时间戳（历史处置可追溯）；
 * - FR-GRP-006 / AC-20：成员资格变更立即生效——本服务只改 `group_member.status`，
 *   消息投递面每次实时读 active 集合（[GroupMembershipQuery.activeMemberIds]），无缓存副本；
 * - 角色（FR-GRP-003）：owner 唯一；只有 owner 可授予 / 收回 admin、可移除 admin；
 *   admin 可移除普通成员；任何人不得移除自己（走退出），owner 不得被移除（先解散）。
 *
 * 写方法必须在调用方写事务内执行（标准写管线或测试事务）：成员行与事件同事务原子生效。
 */
class GroupMemberService(
    private val db: SqliteDatabase,
    private val limits: GroupLimits,
) {

    private val groups = GroupMembershipQuery(db)

    // ---------- 邀请 / 加入（FR-GRP-001 / 002） ----------

    /**
     * 邀请本实例账号加入群（FR-GRP-001）：邀请者必须是有效成员；群未解散；被邀请账号
     * 必须存在且 active（不含跨服标识）；有效成员数超上限即明确拒绝（FR-GRP-002）。
     *
     * 首版邀请即加入（`member_invited` + `member_joined` 两个事实同一事务发射）：接受流程
     * 需要独立的待处理邀请状态机，不在 M029 登记范围内，属 T-P6-02 接口面裁决事项；
     * 本任务只交付模型与授权判定（D-A-093 第 1 条口径）。
     */
    fun invite(
        connection: Connection,
        conversationId: String,
        inviterAccountId: String,
        inviteeRef: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): GroupMember {
        val group = requireActiveGroup(conversationId)
        requireActiveMember(conversationId, inviterAccountId)
        val invitee = resolveLocalAccount(inviteeRef)
        if (invitee == inviterAccountId) {
            throw GroupFieldException("不能邀请自己（自己已是群成员）: $invitee")
        }
        requireActiveAccount(invitee)
        val existing = findBy(conversationId, invitee)
        if (existing?.active == true) {
            // 幂等：已在群内不做第二行、不重复事件、不重复计数
            return existing
        }
        if (groups.activeMemberCount(conversationId) + 1 > limits.maxMembersPerGroup) {
            throw GroupLimitExceededException(
                "群成员已达上限（OCH_GROUP_MAX_MEMBERS=${limits.maxMembersPerGroup}，CFG-23 / FR-GRP-002）: " +
                    "群 $conversationId 当前有效成员 ${groups.activeMemberCount(conversationId)} 人",
            )
        }
        val member = if (existing == null) {
            insertActiveRow(connection, conversationId, invitee, GroupRole.MEMBER, source, credentialId, now)
        } else {
            reviveRow(connection, conversationId, invitee, GroupRole.MEMBER, source, credentialId, now)
        }
        EventService(db).append(
            connection = connection,
            type = EventType.CONVERSATION_MEMBER_INVITED,
            actorAccountId = inviterAccountId,
            source = source,
            resourceType = "conversation",
            resourceId = conversationId,
            recipientAccountIds = groups.activeMemberIds(conversationId),
            traceId = traceId,
            now = now,
        )
        // 加入事实（接收面 = 变更后的 active 全集：新成员自己与既有成员都收到）
        EventService(db).append(
            connection = connection,
            type = EventType.CONVERSATION_MEMBER_JOINED,
            actorAccountId = invitee,
            source = source,
            resourceType = "conversation",
            resourceId = conversationId,
            recipientAccountIds = groups.activeMemberIds(conversationId),
            traceId = traceId,
            now = now,
        )
        return member
    }

    /**
     * 接受入群（T-P6-02 / FR-GRP-005 接口对等面）。
     *
     * **首版邀请即加入**（M029 未登记「待处理邀请」状态，本任务不越界造表，D-A-093），
     * 因此本方法只做**幂等确认**，绝不提供「凭群 ID 自助入群」通道：
     * - 已是 active 成员 → 返回该成员行，不写第二行、不重复发射事件（幂等）；
     * - 其余（无成员行 / 已退出 / 已被移除 / 无该群）→ [GroupNotFoundException]（OCH-3001
     *   同形），不区分不暴露群存在性。非成员只能经 [invite] 正式邀请路径加入。
     *
     * [accepterAccountId] 必须是 [accountId] 本人（不接受代他人接受，越权同形拒绝）。
     */
    fun acceptInvite(
        connection: Connection,
        conversationId: String,
        accepterAccountId: String,
        accountId: String,
        now: String = UtcClock.now(),
    ): GroupMember {
        if (accepterAccountId != accountId) {
            throw GroupAccessDeniedException("只能接受发给本账号的邀请: $accountId")
        }
        requireActiveGroup(conversationId)
        val member = findBy(conversationId, accountId)
        if (member == null || !member.active) {
            throw GroupNotFoundException(
                "无待接受的邀请（首版邀请即加入，非成员只能经邀请加入）: $conversationId",
            )
        }
        return member
    }

    // ---------- 退出（FR-GRP-003 退出记录） ----------

    /**
     * 主动退出群：owner 不得直接退出（先转让或解散，避免无主群）。退出后立即不再是成员——
     * 后续新群消息事件与投递面不再包含该账号（FR-GRP-006 / AC-20）。
     */
    fun leave(
        connection: Connection,
        conversationId: String,
        accountId: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): GroupMember {
        requireActiveGroup(conversationId)
        val member = requireActiveMember(conversationId, accountId)
        if (member.role == GroupRole.OWNER) {
            throw GroupAccessDeniedException(
                "群主不得直接退出，须先转让群主或解散群（FR-GRP-003）: $conversationId",
            )
        }
        val updated = markStatus(connection, conversationId, accountId, GroupMemberStatus.LEFT, null, source, credentialId, now)
        EventService(db).append(
            connection = connection,
            type = EventType.CONVERSATION_MEMBER_LEFT,
            actorAccountId = accountId,
            source = source,
            resourceType = "conversation",
            resourceId = conversationId,
            // 接收面取变更后的 active 全集：退出者不在其中（自己不再收到该群事件）
            recipientAccountIds = groups.activeMemberIds(conversationId),
            traceId = traceId,
            now = now,
        )
        return updated
    }

    // ---------- 移除（FR-GRP-006 / AC-20 核心判据） ----------

    /**
     * 移除成员：owner 可移除任意成员（含 admin）；admin 只能移除 member；任何人不得移除
     * 自己（走退出）；owner 不得被移除。移除后该账号立即不是成员——**不再收到新群消息
     * 事件**（AC-20 的地基，投递面接线随 T-P6-03 / T-P6-04）。
     */
    fun remove(
        connection: Connection,
        conversationId: String,
        operatorAccountId: String,
        targetAccountId: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): GroupMember {
        requireActiveGroup(conversationId)
        val operator = requireActiveMember(conversationId, operatorAccountId)
        val target = requireActiveMember(conversationId, targetAccountId)
        if (operatorAccountId == targetAccountId) {
            throw GroupAccessDeniedException("不能移除自己，退出请走退出接口（FR-GRP-003）")
        }
        if (target.role == GroupRole.OWNER) {
            throw GroupAccessDeniedException("群主不可被移除，请先转让群主（FR-GRP-003）")
        }
        val allowed = when (operator.role) {
            GroupRole.OWNER -> true
            GroupRole.ADMIN -> target.role == GroupRole.MEMBER
            GroupRole.MEMBER -> false
        }
        if (!allowed) {
            throw GroupAccessDeniedException(
                "无权移除该成员（角色 ${operator.role.wire} → ${target.role.wire}）: $targetAccountId",
            )
        }
        val updated = markStatus(
            connection, conversationId, targetAccountId, GroupMemberStatus.REMOVED,
            operatorAccountId, source, credentialId, now,
        )
        EventService(db).append(
            connection = connection,
            type = EventType.CONVERSATION_MEMBER_REMOVED,
            actorAccountId = operatorAccountId,
            source = source,
            resourceType = "conversation",
            resourceId = conversationId,
            // 接收面取变更后的 active 全集：被移除者不在其中（AC-20「被移除成员不再收到新群消息事件」）
            recipientAccountIds = groups.activeMemberIds(conversationId),
            traceId = traceId,
            now = now,
        )
        return updated
    }

    // ---------- 角色（FR-GRP-003） ----------

    /** 变更成员角色：仅 owner 可授予 / 收回 admin；owner 身份只能经转让变更（[transferOwnership]）。 */
    fun changeRole(
        connection: Connection,
        conversationId: String,
        operatorAccountId: String,
        targetAccountId: String,
        newRole: GroupRole,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
    ): GroupMember {
        requireActiveGroup(conversationId)
        val operator = requireActiveMember(conversationId, operatorAccountId)
        val target = requireActiveMember(conversationId, targetAccountId)
        if (operator.role != GroupRole.OWNER) {
            throw GroupAccessDeniedException("仅群主可变更成员角色（FR-GRP-003）: $operatorAccountId")
        }
        if (newRole == GroupRole.OWNER) {
            throw GroupAccessDeniedException("群主变更须走转让流程（仅一位群主）: $targetAccountId")
        }
        if (target.role == GroupRole.OWNER) {
            throw GroupAccessDeniedException("群主角色不可经本方法变更: $targetAccountId")
        }
        connection.prepareStatement(
            "UPDATE group_member SET role = ?, source = ?, credential_id = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE conversation_id = ? AND account_id = ?",
        ).use { statement ->
            statement.setString(1, newRole.wire)
            statement.setString(2, source.wire())
            statement.setString(3, credentialId)
            statement.setString(4, now)
            statement.setString(5, conversationId)
            statement.setString(6, targetAccountId)
            statement.executeUpdate()
        }
        return findBy(conversationId, targetAccountId)
            ?: throw GroupNotFoundException("成员行不存在: $targetAccountId")
    }

    /** 转让群主：原 owner 降为 admin（不产生无主群），新 owner 升为 owner。 */
    fun transferOwnership(
        connection: Connection,
        conversationId: String,
        operatorAccountId: String,
        newOwnerAccountId: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
    ): GroupMember {
        requireActiveGroup(conversationId)
        val operator = requireActiveMember(conversationId, operatorAccountId)
        if (operator.role != GroupRole.OWNER) {
            throw GroupAccessDeniedException("仅群主可转让群主（FR-GRP-003）: $operatorAccountId")
        }
        requireActiveMember(conversationId, newOwnerAccountId)
        if (operatorAccountId == newOwnerAccountId) {
            throw GroupFieldException("不能转让给自己: $newOwnerAccountId")
        }
        changeRoleRaw(connection, conversationId, operatorAccountId, GroupRole.ADMIN, source, credentialId, now)
        changeRoleRaw(connection, conversationId, newOwnerAccountId, GroupRole.OWNER, source, credentialId, now)
        return findBy(conversationId, newOwnerAccountId)
            ?: throw GroupNotFoundException("成员行不存在: $newOwnerAccountId")
    }

    // ---------- 读侧 ----------

    /** 有效成员（active）全集，升序；事件接收面与投递面唯一事实源。 */
    fun activeMembers(conversationId: String): List<GroupMember> =
        groups.activeMemberIds(conversationId).map { accountId ->
            findBy(conversationId, accountId)
                ?: throw GroupNotFoundException("成员行缺失（索引与行不一致）: $accountId")
        }

    /** 单行查询（含非 active 行，供审计与重加入判定）；无行返回 null。 */    fun findBy(conversationId: String, accountId: String): GroupMember? =
        db.connection.prepareStatement(
            "SELECT conversation_id, account_id, role, status, joined_at, left_at, removed_at, " +
                "removed_by, created_at, updated_at, row_version FROM group_member " +
                "WHERE conversation_id = ? AND account_id = ?",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, accountId)
            statement.executeQuery().use { rs -> if (rs.next()) mapRow(rs) else null }
        }

    /**
     * 成员列表（T-P6-02 / FR-GRP-003 成员记录）：调用者必须是有效成员（非成员同形
     * OCH-3001，不暴露成员构成）。[includeInactive] 为真时附带退出 / 移除历史行供管理员
     * 审计；行序固定（active 在前，再按加入时间与账号 ID 决胜）保证响应稳定。
     */
    fun list(conversationId: String, viewerAccountId: String, includeInactive: Boolean): List<GroupMember> {
        requireActiveGroup(conversationId)
        if (!groups.isActiveMember(conversationId, viewerAccountId)) {
            throw GroupNotFoundException("账号不是该群的有效成员: $conversationId")
        }
        val sql = "SELECT conversation_id, account_id, role, status, joined_at, left_at, removed_at, " +
            "removed_by, created_at, updated_at, row_version FROM group_member " +
            "WHERE conversation_id = ?" +
            (if (includeInactive) "" else " AND status = 'active'") +
            " ORDER BY CASE status WHEN 'active' THEN 0 ELSE 1 END, joined_at, account_id"
        return db.connection.prepareStatement(sql).use { statement ->
            statement.setString(1, conversationId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<GroupMember>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }
    }

    // ---------- 内部 ----------

    internal fun insertActiveRow(
        connection: Connection,
        conversationId: String,
        accountId: String,
        role: GroupRole,
        source: Source,
        credentialId: String?,
        now: String,
    ): GroupMember {
        connection.prepareStatement(
            "INSERT INTO group_member (conversation_id, account_id, role, status, joined_at, " +
                "source, credential_id, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'active', ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, accountId)
            statement.setString(3, role.wire)
            statement.setString(4, now)
            statement.setString(5, source.wire())
            statement.setString(6, credentialId)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.executeUpdate()
        }
        return findBy(conversationId, accountId)
            ?: throw GroupNotFoundException("成员行写入后不可见: $accountId")
    }

    /** 重新加入：复用同一行（历史处置可追溯），清空退出 / 移除痕迹并刷新加入时间。 */
    private fun reviveRow(
        connection: Connection,
        conversationId: String,
        accountId: String,
        role: GroupRole,
        source: Source,
        credentialId: String?,
        now: String,
    ): GroupMember {
        connection.prepareStatement(
            "UPDATE group_member SET status = 'active', role = ?, joined_at = ?, left_at = NULL, " +
                "removed_at = NULL, removed_by = NULL, source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 " +
                "WHERE conversation_id = ? AND account_id = ?",
        ).use { statement ->
            statement.setString(1, role.wire)
            statement.setString(2, now)
            statement.setString(3, source.wire())
            statement.setString(4, credentialId)
            statement.setString(5, now)
            statement.setString(6, conversationId)
            statement.setString(7, accountId)
            statement.executeUpdate()
        }
        return findBy(conversationId, accountId)
            ?: throw GroupNotFoundException("成员行不存在: $accountId")
    }

    private fun markStatus(
        connection: Connection,
        conversationId: String,
        accountId: String,
        status: GroupMemberStatus,
        removedBy: String?,
        source: Source,
        credentialId: String?,
        now: String,
    ): GroupMember {
        val leftAt = if (status == GroupMemberStatus.LEFT) now else null
        val removedAt = if (status == GroupMemberStatus.REMOVED) now else null
        connection.prepareStatement(
            "UPDATE group_member SET status = ?, left_at = ?, removed_at = ?, removed_by = ?, " +
                "source = ?, credential_id = ?, updated_at = ?, row_version = row_version + 1 " +
                "WHERE conversation_id = ? AND account_id = ?",
        ).use { statement ->
            statement.setString(1, status.wire)
            statement.setString(2, leftAt)
            statement.setString(3, removedAt)
            statement.setString(4, removedBy)
            statement.setString(5, source.wire())
            statement.setString(6, credentialId)
            statement.setString(7, now)
            statement.setString(8, conversationId)
            statement.setString(9, accountId)
            if (statement.executeUpdate() != 1) {
                throw GroupNotFoundException("成员行不存在: $accountId")
            }
        }
        return findBy(conversationId, accountId)
            ?: throw GroupNotFoundException("成员行不存在: $accountId")
    }

    private fun changeRoleRaw(
        connection: Connection,
        conversationId: String,
        accountId: String,
        role: GroupRole,
        source: Source,
        credentialId: String?,
        now: String,
    ) {
        connection.prepareStatement(
            "UPDATE group_member SET role = ?, source = ?, credential_id = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE conversation_id = ? AND account_id = ?",
        ).use { statement ->
            statement.setString(1, role.wire)
            statement.setString(2, source.wire())
            statement.setString(3, credentialId)
            statement.setString(4, now)
            statement.setString(5, conversationId)
            statement.setString(6, accountId)
            if (statement.executeUpdate() != 1) {
                throw GroupNotFoundException("成员行不存在: $accountId")
            }
        }
    }

    private fun requireActiveGroup(conversationId: String): GroupMembershipQuery.GroupConversationRow {
        val group = groups.groupById(conversationId)
            ?: throw GroupNotFoundException("群会话不存在: $conversationId")
        if (!group.active) {
            throw GroupUnavailableException("群已解散，不接受成员变更: $conversationId")
        }
        return group
    }

    private fun requireActiveMember(conversationId: String, accountId: String): GroupMember {
        val member = findBy(conversationId, accountId)
        if (member == null || !member.active) {
            // 非成员与非存在同形（OCH-3001），不泄露群成员构成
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

    /** 本实例账号解析：`uuid@serverId` 的他服标识 OCH-1003 明确拒绝（FR-GRP-008）。 */
    private fun resolveLocalAccount(ref: String): String {
        val localServerId = AccountRef.localServerId(db)
        val resolved = try {
            AccountRef.resolveLocal(ref, localServerId, ref)
        } catch (e: openchat.core.relation.CrossServerNotSupportedException) {
            throw GroupCrossServerException(e.message ?: "群聊不支持跨服务器成员（FR-GRP-008）: $ref")
        }
        // 解析后的账号必须真实存在（不存在按「不可交互」拒绝，不泄露账号存在性差异之外的细节）
        return resolved
    }

    private fun mapRow(rs: java.sql.ResultSet): GroupMember = GroupMember(
        conversationId = rs.getString("conversation_id"),
        accountId = rs.getString("account_id"),
        role = GroupRole.of(rs.getString("role")),
        status = GroupMemberStatus.of(rs.getString("status")),
        joinedAt = rs.getString("joined_at"),
        leftAt = rs.getString("left_at"),
        removedAt = rs.getString("removed_at"),
        removedBy = rs.getString("removed_by"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )
}
