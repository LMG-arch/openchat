package openchat.governance

import openchat.contracts.model.Source
import openchat.core.account.PushTokenService
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.ServerSequenceAllocator
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.Connection

/**
 * 处置与封禁领域服务（FR-GOV-002 / 005 / SEC-021 / H17 / AC-13 / AC-37 / M031 / M033）。
 *
 * 判据锚点：
 * - **处置不冒充账号**（SEC-021 / 本任务 DoD）：处置只向 `moderation_action` 追加流水并更新
 *   举报状态；**不写任何 message / moment 业务行**，不改变被处置账号的作者归属与内容。
 *   结构上杜绝「以某个账号身份发言/发布」；
 * - **人工处置、零自动化**（FR-GOV-002）：决策由管理员逐条给出，服务端不做内容识别、
 *   风险评分或自动处置；
 * - **处置必须有举报依据**（M031 CHECK）：`report_id` 必填，处置与举报状态同事务推进；
 * - **只追加不可改写**（M031 口径）：同一举报只能处置一次（`report_id` UNIQUE），重复处置
 *   [GovernanceStateException]（OCH-4002）；
 * - **封禁即时生效**（AC-13 / FR-GOV-005）：同事务吊销该账号全部 Agent 凭证、设备会话与推送令牌
 *   （D-A-208）；封禁状态落 M033 单行（解封在原行记 `lifted_at`，不删除历史）；
 * - 管理员主体 `acted_by` 只留标识，**不引用 account 表**——管理员不是「某个账号」。
 */
class ModerationService(
    private val db: SqliteDatabase,
    private val agents: AgentCredentialService,
    private val sessions: DeviceSessionService,
) {

    // ---------- 处置（FR-GOV-002） ----------

    /**
     * 处置一条举报。`decision=resolved` 时必须给 `action`（追加处置流水并吊销凭证，若 action=ban
     * 则由调用方再走 [banAccount]）；`decision=dismissed` 时不得给 `action`。
     *
     * 本方法只推进举报状态与处置流水；封禁的「当前状态 + 凭证吊销」由 [banAccount] 专门承担，
     * 保证两个判据（处置不冒充 / 封禁即时生效）各自有独立可测的落点。
     */
    fun resolve(
        connection: Connection,
        reportId: String,
        decision: ModerationDecision,
        action: ModerationActionType?,
        reason: String,
        actedBy: String,
        credentialId: String?,
        occurredAt: String = UtcClock.now(),
    ): ModerationAction? {
        require(reason.isNotBlank()) { throw GovernanceFieldException("处置理由必填") }
        if (reason.length > 1000) throw GovernanceFieldException("处置理由超过 1000 字上限")
        if (decision == ModerationDecision.RESOLVED && action == null) {
            throw GovernanceFieldException("decision=resolved 必须给出 action")
        }
        if (decision == ModerationDecision.DISMISSED && action != null) {
            throw GovernanceFieldException("decision=dismissed 不得携带 action")
        }
        data class Row(
            val targetAccountId: String,
            val resourceType: String,
            val resourceId: String,
            val status: String,
        )
        val report = db.connection.prepareStatement(
            "SELECT target_account_id, resource_type, resource_id, status FROM report WHERE report_id = ?",
        ).use { statement ->
            statement.setString(1, reportId)
            statement.executeQuery().use { rs ->
                if (rs.next()) Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)) else null
            }
        } ?: throw GovernanceNotFoundException("举报不存在: $reportId")
        val targetAccountId = report.targetAccountId
        val resourceType = report.resourceType
        val resourceId = report.resourceId
        val status = report.status
        if (status != ReportStatus.OPEN.wire) {
            throw GovernanceStateException("举报已处置或已撤回（$status），不可重复处置: $reportId")
        }

        connection.prepareStatement(
            "UPDATE report SET status = ?, updated_at = ?, row_version = row_version + 1 " +
                "WHERE report_id = ? AND status = 'open'",
        ).use { statement ->
            statement.setString(1, decision.wire)
            statement.setString(2, occurredAt)
            statement.setString(3, reportId)
            if (statement.executeUpdate() == 0) {
                throw GovernanceStateException("举报状态已变化，处置失败: $reportId")
            }
        }

        if (action == null) return null

        val actionId = UuidV7.generate()
        // 只有 remove_content 携带资源定位（M031 CHECK 同口径）
        val actionResourceType = if (action == ModerationActionType.REMOVE_CONTENT) resourceType else null
        val actionResourceId = if (action == ModerationActionType.REMOVE_CONTENT) resourceId else null
        connection.prepareStatement(
            "INSERT INTO moderation_action (action_id, report_id, action, target_account_id, resource_type, " +
                "resource_id, reason, acted_by, source, credential_id, occurred_at, created_at, updated_at, row_version) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'admin', ?, ?, ?, ?, 1)",
        ).use { statement ->
            statement.setString(1, actionId)
            statement.setString(2, reportId)
            statement.setString(3, action.wire)
            statement.setString(4, targetAccountId)
            if (actionResourceType == null) statement.setNull(5, java.sql.Types.VARCHAR)
            else statement.setString(5, actionResourceType)
            if (actionResourceId == null) statement.setNull(6, java.sql.Types.VARCHAR)
            else statement.setString(6, actionResourceId)
            statement.setString(7, reason)
            statement.setString(8, actedBy)
            if (credentialId == null) statement.setNull(9, java.sql.Types.VARCHAR)
            else statement.setString(9, credentialId)
            statement.setString(10, occurredAt)
            statement.setString(11, occurredAt)
            statement.setString(12, occurredAt)
            statement.executeUpdate()
        }

        // remove_content 的语义：把内容置为不可见（消息 → 撤回标记；动态 → status=deleted），
        // **不删除作者归属**（SEC-021；消息面走独立标记不覆盖原记录，D-A-226）
        if (action == ModerationActionType.REMOVE_CONTENT) {
            removeContent(connection, resourceType, resourceId, occurredAt, credentialId)
        }
        return actionById(actionId)
    }

    /**
     * 移除内容（remove_content 处置的唯一业务副作用）：消息 → **撤回标记**；动态 → status=deleted。
     * **不改作者归属**，不产生新业务行，符合 SEC-021「处置不冒充」。
     *
     * 消息面为何写 `message_recall` 而不是 `message.status`（D-A-226，实测缺陷修复）：
     * `message.status` 的口径是「服务端受理状态」，M020 / M026 的
     * `CHECK (status IN ('sent'))` 与 M022 头注都明确「撤回经 message_recall 标记在读取时合成，
     * 不覆盖原记录」（附录 F 1486 行同口径）。此前这里写的 `UPDATE message SET status='recalled'`
     * 必然撞 CHECK、使整个处置事务回滚，举报永远停在 open。
     *
     * 撤回标记的行口径（M022 约束逐项满足）：
     * - `recalled_by` = **原消息发送者**（不是管理员）——M022 语义与 SEC-021「处置不冒充」要求
     *   撤回行只能归属发送者；管理员的留痕在 `moderation_action.acted_by` 与本次标记的
     *   `source='admin'` / `credential_id` 上；
     * - `server_seq` 由 [ServerSequenceAllocator] 在**同一事务内**分配（计划书 4.2 序号唯一事实源），
     *   作为 /sync 与搜索排除的游标锚点；
     * - 幂等：已有 `message_recall` 行（发送者自己撤回 / 前一次处置）时**不再插入**——
     *   主键是 `message_id`，重复插入会把整个处置事务打回，而「已撤回」语义上已达成处置目的。
     */
    private fun removeContent(
        connection: Connection,
        resourceType: String,
        resourceId: String,
        now: String,
        credentialId: String?,
    ) {
        when (resourceType) {
            ReportResourceType.MESSAGE.wire -> recallMessage(connection, resourceId, now, credentialId)
            ReportResourceType.MOMENT.wire -> connection.prepareStatement(
                "UPDATE moment SET status = 'deleted', updated_at = ?, row_version = row_version + 1 " +
                    "WHERE moment_id = ?",
            ).use { statement ->
                statement.setString(1, now)
                statement.setString(2, resourceId)
                statement.executeUpdate()
            }
            else -> Unit // 账号级举报不谈「移除内容」
        }
    }

    /** 以已登记的撤回语义让消息对被举报双方不可见（详见 [removeContent] 注释）。 */
    private fun recallMessage(connection: Connection, messageId: String, now: String, credentialId: String?) {
        val sender = connection.prepareStatement(
            "SELECT sender_account_id FROM message WHERE message_id = ?",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1) else null
            }
        } ?: throw GovernanceNotFoundException("被举报消息不存在: $messageId")
        // 幂等：主键 message_id 已存在即视为已不可见，不重复写标记（重复插入会打回整个事务）
        val alreadyRecalled = connection.prepareStatement(
            "SELECT 1 FROM message_recall WHERE message_id = ?",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.executeQuery().use { rs -> rs.next() }
        }
        if (alreadyRecalled) return
        connection.prepareStatement(
            "INSERT INTO message_recall (message_id, recalled_by, server_seq, source, credential_id, recalled_at) " +
                "VALUES (?, ?, ?, 'admin', ?, ?)",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.setString(2, sender)
            statement.setLong(3, ServerSequenceAllocator.next(connection, now))
            statement.setString(4, credentialId)
            statement.setString(5, now)
            statement.executeUpdate()
        }
    }

    // ---------- 封禁 / 解封（FR-GOV-005 / AC-13） ----------

    /**
     * 封禁账号：必须由一条已 `resolved` 且 `action=ban` 的举报触发（不做无来源处置）；
     * 写 M033 当前封禁状态行，并**同事务吊销该账号全部 Agent 凭证与设备会话**（即时生效）。
     *
     * 幂等：已在封禁中再次封禁返回现状，不重复吊销（吊销本身也幂等，但避免重复审计噪声）。
     */
    fun banAccount(
        connection: Connection,
        accountId: String,
        reportId: String,
        reason: String,
        actedBy: String,
        credentialId: String?,
        now: String = UtcClock.now(),
    ): AccountBan {
        require(reason.isNotBlank()) { throw GovernanceFieldException("封禁理由必填") }
        if (reason.length > 1000) throw GovernanceFieldException("封禁理由超过 1000 字上限")
        val report = db.connection.prepareStatement(
            "SELECT target_account_id, status FROM report WHERE report_id = ?",
        ).use { statement ->
            statement.setString(1, reportId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1) to rs.getString(2) else null
            }
        } ?: throw GovernanceNotFoundException("举报不存在: $reportId")
        if (report.first != accountId) {
            throw GovernanceNotFoundException("举报不指向该账号: $reportId")
        }
        if (report.second != ReportStatus.RESOLVED.wire) {
            throw GovernanceStateException("举报尚未处置为 resolved，不能据此封禁: $reportId")
        }
        // 必须存在与该举报对应的 ban 处置流水（不做无来源处置）
        val banActionExists = db.connection.prepareStatement(
            "SELECT action FROM moderation_action WHERE report_id = ?",
        ).use { statement ->
            statement.setString(1, reportId)
            statement.executeQuery().use { rs ->
                rs.next() && rs.getString(1) == ModerationActionType.BAN.wire
            }
        }
        if (!banActionExists) {
            throw GovernanceFieldException("举报的处置动作不是 ban，不能据此封禁账号: $reportId")
        }
        if (!accountExists(accountId)) throw GovernanceNotFoundException("账号不存在: $accountId")

        val existing = banByAccount(accountId)
        if (existing != null && existing.active) return existing

        if (existing == null) {
            connection.prepareStatement(
                "INSERT INTO governance_account_ban (account_id, report_id, banned_at, lifted_at, ban_reason, " +
                    "lift_reason, acted_by, lifted_by, source, credential_id, created_at, updated_at, row_version) " +
                    "VALUES (?, ?, ?, NULL, ?, NULL, ?, NULL, 'admin', ?, ?, ?, 1)",
            ).use { statement ->
                statement.setString(1, accountId)
                statement.setString(2, reportId)
                statement.setString(3, now)
                statement.setString(4, reason)
                statement.setString(5, actedBy)
                if (credentialId == null) statement.setNull(6, java.sql.Types.VARCHAR)
                else statement.setString(6, credentialId)
                statement.setString(7, now)
                statement.setString(8, now)
                statement.executeUpdate()
            }
        } else {
            // 再次封禁：刷新封禁时刻与理由，清空解封三列（M033 CHECK 要求三者同在场或同缺席）
            connection.prepareStatement(
                "UPDATE governance_account_ban SET report_id = ?, banned_at = ?, ban_reason = ?, " +
                    "lifted_at = NULL, lift_reason = NULL, lifted_by = NULL, acted_by = ?, credential_id = ?, " +
                    "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
            ).use { statement ->
                statement.setString(1, reportId)
                statement.setString(2, now)
                statement.setString(3, reason)
                statement.setString(4, actedBy)
                if (credentialId == null) statement.setNull(5, java.sql.Types.VARCHAR)
                else statement.setString(5, credentialId)
                statement.setString(6, now)
                statement.setString(7, accountId)
                statement.executeUpdate()
            }
        }

        // 即时生效：同事务吊销全部 Agent 凭证、设备会话与推送令牌（H07 / AC-13）
        agents.revokeAllForAccount(accountId, now)
        sessions.revokeAllForAccount(accountId, now)
        // 推送令牌同口径撤销（D-A-208）：被判封禁的账号不得继续收到系统通知；
        // 撤销保留行不删除（M034），解封不自动复活（需设备重新登记，D-A-207 同口径）。
        PushTokenService(db).revokeAllForAccount(connection, accountId, now)

        return banByAccount(accountId)!!
    }

    /** 解封：封禁行记 `lifted_at` / `lift_reason` / `lifted_by`，历史行保留不删除。 */
    fun liftBan(
        connection: Connection,
        accountId: String,
        reason: String,
        actedBy: String,
        now: String = UtcClock.now(),
    ): AccountBan {
        require(reason.isNotBlank()) { throw GovernanceFieldException("解封理由必填") }
        val existing = banByAccount(accountId)
            ?: throw GovernanceNotFoundException("该账号从未被封禁: $accountId")
        if (!existing.active) {
            throw GovernanceStateException("该账号当前不在封禁中: $accountId")
        }
        connection.prepareStatement(
            "UPDATE governance_account_ban SET lifted_at = ?, lift_reason = ?, lifted_by = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE account_id = ? AND lifted_at IS NULL",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, reason)
            statement.setString(3, actedBy)
            statement.setString(4, now)
            statement.setString(5, accountId)
            if (statement.executeUpdate() == 0) {
                throw GovernanceStateException("封禁状态已变化，解封失败: $accountId")
            }
        }
        return banByAccount(accountId)!!
    }

    /** 账号当前是否处于封禁中（鉴权面实时读，不缓存）。 */
    fun isBanned(accountId: String): Boolean = banByAccount(accountId)?.active == true

    fun banByAccount(accountId: String): AccountBan? =
        db.connection.prepareStatement(
            "SELECT account_id, report_id, banned_at, lifted_at, ban_reason, lift_reason, acted_by, " +
                "lifted_by, row_version FROM governance_account_ban WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) null else AccountBan(
                    accountId = rs.getString("account_id"),
                    reportId = rs.getString("report_id"),
                    bannedAt = rs.getString("banned_at"),
                    liftedAt = rs.getString("lifted_at"),
                    banReason = rs.getString("ban_reason"),
                    liftReason = rs.getString("lift_reason"),
                    actedBy = rs.getString("acted_by"),
                    liftedBy = rs.getString("lifted_by"),
                    rowVersion = rs.getInt("row_version"),
                )
            }
        }

    fun actionById(actionId: String): ModerationAction? =
        db.connection.prepareStatement(
            "SELECT action_id, report_id, action, target_account_id, resource_type, resource_id, reason, " +
                "acted_by, occurred_at FROM moderation_action WHERE action_id = ?",
        ).use { statement ->
            statement.setString(1, actionId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) null else ModerationAction(
                    actionId = rs.getString("action_id"),
                    reportId = rs.getString("report_id"),
                    action = ModerationActionType.fromWire(rs.getString("action")),
                    targetAccountId = rs.getString("target_account_id"),
                    resourceType = rs.getString("resource_type"),
                    resourceId = rs.getString("resource_id"),
                    reason = rs.getString("reason"),
                    actedBy = rs.getString("acted_by"),
                    occurredAt = rs.getString("occurred_at"),
                )
            }
        }

    fun actionsForTarget(targetAccountId: String): List<ModerationAction> =
        db.connection.prepareStatement(
            "SELECT action_id, report_id, action, target_account_id, resource_type, resource_id, reason, " +
                "acted_by, occurred_at FROM moderation_action WHERE target_account_id = ? ORDER BY occurred_at",
        ).use { statement ->
            statement.setString(1, targetAccountId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<ModerationAction>()
                while (rs.next()) out.add(
                    ModerationAction(
                        actionId = rs.getString("action_id"),
                        reportId = rs.getString("report_id"),
                        action = ModerationActionType.fromWire(rs.getString("action")),
                        targetAccountId = rs.getString("target_account_id"),
                        resourceType = rs.getString("resource_type"),
                        resourceId = rs.getString("resource_id"),
                        reason = rs.getString("reason"),
                        actedBy = rs.getString("acted_by"),
                        occurredAt = rs.getString("occurred_at"),
                    ),
                )
                out
            }
        }

    private fun accountExists(accountId: String): Boolean =
        db.connection.prepareStatement("SELECT 1 FROM account WHERE account_id = ?").use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs -> rs.next() }
        }

    /** 供路由层构造审计来源（管理员恒为 [Source.ADMIN]）。 */
    val adminSource: Source = Source.ADMIN
}
