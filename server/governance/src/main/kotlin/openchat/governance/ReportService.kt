package openchat.governance

import openchat.contracts.model.Source
import openchat.core.conversation.GroupAccessGuard
import openchat.core.infra.wire
import openchat.core.moment.MomentService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.Connection

/**
 * 举报领域服务（FR-GOV-001 / 003 / SEC-009 / SEC-021 / H17 / AC-37 / M030）。
 *
 * 判据锚点：
 * - **双向适用**（FR-GOV-001 / SEC-021）：本服务对 reporter / target 不做任何账号类型或角色分支，
 *   四种主体组合（真人↔真人、真人↔AI、AI↔真人、AI↔AI）与群内互动走同一段判定；
 * - **可访问性校验**（SEC-009）：被举报资源必须存在且调用者可访问，否则与不存在同形
 *   [GovernanceNotFoundException]（OCH-3001），不暴露资源是否存在、是否属于他人；
 * - **不新增自动处置**（FR-GOV-002）：提交举报只写一行举报，不改动任何业务数据、不发射
 *   处置类事件、不做内容识别或风险评分；
 * - **幂等**（AC-11 同口径）：同一举报人对同一资源（`reporter + resource_type + resource_id`
 *   唯一索引）重复提交返回首次结果，不产生第二行、不重复计数；
 * - 举报自己无意义（M030 CHECK）：[GovernanceFieldException]（OCH-1007）。
 *
 * 写方法必须在调用方写事务内执行（标准写管线或测试事务）。
 */
class ReportService(
    private val db: SqliteDatabase,
    private val moments: MomentService,
    private val groupAccess: GroupAccessGuard,
) {

    // ---------- 提交（FR-GOV-003） ----------

    /**
     * 提交举报。返回 [ReportSubmission]，`created=false` 表示命中去重（幂等重放）。
     *
     * 资源解析顺序：先按 resource_type 定位资源与其作者（target），再校验调用方可访问，
     * 最后写举报行。定位失败与不可访问同形——不暴露「资源存在但不属于你」。
     */
    fun submit(
        connection: Connection,
        reporterAccountId: String,
        resourceType: ReportResourceType,
        resourceId: String,
        reasonCode: ReportReasonCode,
        reasonDetail: String?,
        conversationId: String?,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
    ): ReportSubmission {
        if (!UuidV7.isValid(resourceId)) {
            throw GovernanceFieldException("resource_id 必须为 UUID v7: $resourceId")
        }
        reasonDetail?.let {
            if (it.length > 1000) throw GovernanceFieldException("reason_detail 超过 1000 字上限")
        }
        val targetAccountId = resolveTargetAndAuthorize(reporterAccountId, resourceType, resourceId, conversationId)
        if (targetAccountId == reporterAccountId) {
            throw GovernanceFieldException("不能举报自己")
        }
        // 消息举报必须带会话；动态 / 账号举报不得带（M030 CHECK 同口径）
        val effectiveConversationId = when (resourceType) {
            ReportResourceType.MESSAGE -> requireNotNull(conversationId) {
                throw GovernanceFieldException("消息举报必须携带 conversation_id")
            }
            else -> null
        }

        existing(reporterAccountId, resourceType, resourceId)?.let {
            return ReportSubmission(it, created = false)
        }

        val reportId = UuidV7.generate()
        connection.prepareStatement(
            "INSERT INTO report (report_id, reporter_account_id, target_account_id, resource_type, " +
                "resource_id, conversation_id, reason_code, reason_detail, status, source, credential_id, " +
                "occurred_at, created_at, updated_at, row_version) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'open', ?, ?, ?, ?, ?, 1)",
        ).use { statement ->
            statement.setString(1, reportId)
            statement.setString(2, reporterAccountId)
            statement.setString(3, targetAccountId)
            statement.setString(4, resourceType.wire)
            statement.setString(5, resourceId)
            if (effectiveConversationId == null) statement.setNull(6, java.sql.Types.VARCHAR)
            else statement.setString(6, effectiveConversationId)
            statement.setString(7, reasonCode.wire)
            if (reasonDetail == null) statement.setNull(8, java.sql.Types.VARCHAR)
            else statement.setString(8, reasonDetail)
            statement.setString(9, source.wire())
            if (credentialId == null) statement.setNull(10, java.sql.Types.VARCHAR)
            else statement.setString(10, credentialId)
            statement.setString(11, now)
            statement.setString(12, now)
            statement.setString(13, now)
            statement.executeUpdate()
        }
        return ReportSubmission(byId(reportId)!!, created = true)
    }

    /** 撤回举报（open → withdrawn，行保留）。仅举报人本人；已处置不可撤回。 */
    fun withdraw(
        connection: Connection,
        reporterAccountId: String,
        reportId: String,
        now: String = UtcClock.now(),
    ): Report {
        val report = byId(reportId)?.takeIf { it.reporterAccountId == reporterAccountId }
            ?: throw GovernanceNotFoundException("举报不存在或不属于调用者: $reportId")
        if (report.status == ReportStatus.WITHDRAWN) return report
        if (report.status != ReportStatus.OPEN) {
            throw GovernanceStateException("举报已处置（${report.status.wire}），不可撤回: $reportId")
        }
        connection.prepareStatement(
            "UPDATE report SET status = 'withdrawn', updated_at = ?, row_version = row_version + 1 " +
                "WHERE report_id = ? AND status = 'open'",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, reportId)
            if (statement.executeUpdate() == 0) {
                throw GovernanceStateException("举报状态已变化，撤回失败: $reportId")
            }
        }
        return byId(reportId)!!
    }

    // ---------- 查询 ----------

    /** 我提交的举报（按创建时间倒序；`before` 为 keyset 游标 = 上一页最后一条 `createdAt|reportId`）。 */
    fun listMine(reporterAccountId: String, limit: Int, afterCursor: CursorKey? = null): List<Report> {
        val sql = buildString {
            append("SELECT ") ; append(COLUMNS)
            append(" FROM report WHERE reporter_account_id = ?")
            if (afterCursor != null) append(" AND (created_at < ? OR (created_at = ? AND report_id < ?))")
            append(" ORDER BY created_at DESC, report_id DESC LIMIT ?")
        }
        db.connection.prepareStatement(sql).use { statement ->
            var i = 1
            statement.setString(i++, reporterAccountId)
            if (afterCursor != null) {
                statement.setString(i++, afterCursor.createdAt)
                statement.setString(i++, afterCursor.createdAt)
                statement.setString(i++, afterCursor.id)
            }
            statement.setInt(i, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Report>()
                while (rs.next()) out.add(mapReport(rs))
                return out
            }
        }
    }

    /** 管理面队列（按状态过滤；keyset 游标同上）。 */
    fun listForAdmin(status: ReportStatus?, limit: Int, afterCursor: CursorKey? = null): List<Report> {
        val sql = buildString {
            append("SELECT "); append(COLUMNS)
            append(" FROM report WHERE 1 = 1")
            if (status != null) append(" AND status = ?")
            if (afterCursor != null) append(" AND (created_at < ? OR (created_at = ? AND report_id < ?))")
            append(" ORDER BY created_at DESC, report_id DESC LIMIT ?")
        }
        db.connection.prepareStatement(sql).use { statement ->
            var i = 1
            if (status != null) statement.setString(i++, status.wire)
            if (afterCursor != null) {
                statement.setString(i++, afterCursor.createdAt)
                statement.setString(i++, afterCursor.createdAt)
                statement.setString(i++, afterCursor.id)
            }
            statement.setInt(i, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Report>()
                while (rs.next()) out.add(mapReport(rs))
                return out
            }
        }
    }

    fun byId(reportId: String): Report? =
        db.connection.prepareStatement("SELECT $COLUMNS FROM report WHERE report_id = ?").use { statement ->
            statement.setString(1, reportId)
            statement.executeQuery().use { rs -> if (rs.next()) mapReport(rs) else null }
        }

    /**
     * 同一举报人对同一资源的**当前有效**举报（D-A-211 / KI-015）。
     *
     * M036 之后唯一索引是**部分唯一**（只约束 `status <> 'withdrawn'`），撤回行不参与唯一性：
     * 举报人自己撤销（withdrawn）不构成对再次举报的裁决，撤回后可重新举报并产生新行，
     * 旧行保留可回溯。`resolved` / `dismissed` 是**管理员已作出裁决**的终态，仍在 `<> 'withdrawn'`
     * 范围内 → 继续阻止重复举报（否则等于绕过处置结论）。
     *
     * 查询与索引同口径，并显式 `ORDER BY created_at DESC, report_id DESC`：万一历史数据存在
     * 多行，取最新一条，杜绝非确定返回（D-A-210 同型的次生缺陷）。
     */
    private fun existing(reporter: String, type: ReportResourceType, resourceId: String): Report? =
        db.connection.prepareStatement(
            "SELECT $COLUMNS FROM report WHERE reporter_account_id = ? AND resource_type = ? " +
                "AND resource_id = ? AND status <> 'withdrawn' " +
                "ORDER BY created_at DESC, report_id DESC LIMIT 1",
        ).use { statement ->
            statement.setString(1, reporter)
            statement.setString(2, type.wire)
            statement.setString(3, resourceId)
            statement.executeQuery().use { rs -> if (rs.next()) mapReport(rs) else null }
        }

    // ---------- 资源定位与可访问性（SEC-009：同形拒绝） ----------

    /**
     * 定位资源并返回其作者账号；调用方无权访问时与不存在同形。
     *
     * 消息：先确认调用者是该会话的参与者（群面走 [GroupAccessGuard] 单点，一对一走会话双方列），
     * 再取 `sender_account_id` 为被举报账号——群内互动与一对一同一口径（FR-GRP-007）。
     */
    private fun resolveTargetAndAuthorize(
        reporterAccountId: String,
        resourceType: ReportResourceType,
        resourceId: String,
        conversationId: String?,
    ): String = when (resourceType) {
        ReportResourceType.MESSAGE -> {
            val row = db.connection.prepareStatement(
                "SELECT sender_account_id, conversation_id FROM message WHERE message_id = ?",
            ).use { statement ->
                statement.setString(1, resourceId)
                statement.executeQuery().use { rs ->
                    if (rs.next()) rs.getString(1) to rs.getString(2) else null
                }
            } ?: throw GovernanceNotFoundException("被举报消息不存在: $resourceId")
            val (sender, actualConversationId) = row
            if (conversationId != null && conversationId != actualConversationId) {
                throw GovernanceNotFoundException("被举报消息不存在于该会话: $resourceId")
            }
            if (!groupAccess.canAccess(actualConversationId, reporterAccountId)) {
                throw GovernanceNotFoundException("被举报消息不存在: $resourceId")
            }
            sender
        }

        ReportResourceType.MOMENT -> {
            val author = db.connection.prepareStatement(
                "SELECT author_account_id FROM moment WHERE moment_id = ? AND status = 'active'",
            ).use { statement ->
                statement.setString(1, resourceId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            } ?: throw GovernanceNotFoundException("被举报动态不存在: $resourceId")
            // 动态可见性按受众实时判定（FR-MOM-014A）：不可见即同形拒绝，避免举报成为可见性探测
            moments.requireViewable(reporterAccountId, resourceId)
            author
        }

        ReportResourceType.ACCOUNT -> {
            val exists = db.connection.prepareStatement(
                "SELECT 1 FROM account WHERE account_id = ? AND status = 'active'",
            ).use { statement ->
                statement.setString(1, resourceId)
                statement.executeQuery().use { rs -> rs.next() }
            }
            if (!exists) throw GovernanceNotFoundException("被举报账号不存在: $resourceId")
            resourceId
        }
    }

    companion object {
        private const val COLUMNS =
            "report_id, reporter_account_id, target_account_id, resource_type, resource_id, " +
                "conversation_id, reason_code, reason_detail, status, created_at, updated_at, row_version"

        internal fun mapReport(rs: java.sql.ResultSet): Report = Report(
            reportId = rs.getString("report_id"),
            reporterAccountId = rs.getString("reporter_account_id"),
            targetAccountId = rs.getString("target_account_id"),
            resourceType = ReportResourceType.fromWire(rs.getString("resource_type")),
            resourceId = rs.getString("resource_id"),
            conversationId = rs.getString("conversation_id"),
            reasonCode = ReportReasonCode.fromWire(rs.getString("reason_code")),
            reasonDetail = rs.getString("reason_detail"),
            status = ReportStatus.fromWire(rs.getString("status")),
            createdAt = rs.getString("created_at"),
            updatedAt = rs.getString("updated_at"),
            rowVersion = rs.getInt("row_version"),
        )
    }
}

/** keyset 游标（`created_at` + `report_id` 复合，手册 2.6）。 */
data class CursorKey(val createdAt: String, val id: String)
