package openchat.core.moment

import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.Connection

/**
 * 动态互动领域服务（FR-MOM-010 / 011 / 015 / 附录 11 Comment·Like / 计划书 7.5 T-P4-01）。
 *
 * 判据锚点：
 * - FR-MOM-010：点赞与评论 MVP 必备；点赞 PK (moment_id, account_id) 天然唯一——重复点赞
 *   约束拒绝（OCH-4001 幂等冲突，附录 11「需唯一约束」）；取消点赞删行，语义两清
 *   （手册 FG-14：不得共用一个接口且不区分语义）；
 * - FR-MOM-015：评论与点赞可见性继承原动态受众——所有互动入口先经
 *   [MomentService.canView] 按最新受众快照逐次鉴权（FR-MOM-013 / H18），不可见同形
 *   OCH-3002（404 不暴露存在性）；通知与事件接收面同样取动态当前可见账号全集，
 *   不泄漏给无权限账号；
 * - FR-MOM-007 / 附录 11 Comment「作者权限校验」：评论删除仅限评论作者本人
 *   （动态作者删除他人评论首版不开放——FR-MOM-006 未授予，保守不实现）；
 * - status 列删除不覆盖原文（M027 迁移注释口径，评论删除不在规格 1486 独立存储清单内）。
 *
 * 写方法必须在调用方写事务内执行（与 [MomentService] 同口径）。
 */
class MomentInteractionService(
    private val db: SqliteDatabase,
    private val moments: MomentService,
) {

    // ---------- 点赞（FR-MOM-010） ----------

    fun like(
        connection: Connection,
        momentId: String,
        byAccountId: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ) {
        requireVisible(momentId, byAccountId)
        try {
            connection.prepareStatement(
                "INSERT INTO moment_like (moment_id, account_id, source, credential_id, created_at) " +
                    "VALUES (?, ?, ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, momentId)
                statement.setString(2, byAccountId)
                statement.setString(3, source.wire())
                if (credentialId == null) statement.setNull(4, java.sql.Types.VARCHAR) else statement.setString(4, credentialId)
                statement.setString(5, now)
                statement.executeUpdate()
            }
        } catch (exc: java.sql.SQLException) {
            throw MomentConflictException("重复点赞: $momentId（OCH-4001）", exc)
        }
        EventService(db).append(
            connection = connection,
            type = EventType.MOMENT_LIKED,
            actorAccountId = byAccountId,
            source = source,
            resourceType = "moment",
            resourceId = momentId,
            recipientAccountIds = moments.visibleAccountIds(momentId, authorOf(momentId), latestVersionOf(momentId)),
            traceId = traceId,
            now = now,
        )
    }

    fun unlike(
        connection: Connection,
        momentId: String,
        byAccountId: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ) {
        requireVisible(momentId, byAccountId)
        val removed = connection.prepareStatement(
            "DELETE FROM moment_like WHERE moment_id = ? AND account_id = ?",
        ).use { statement ->
            statement.setString(1, momentId)
            statement.setString(2, byAccountId)
            statement.executeUpdate()
        }
        if (removed == 0) {
            throw MomentConflictException("未点赞的动态不可取消点赞: $momentId（OCH-4001）")
        }
        EventService(db).append(
            connection = connection,
            type = EventType.MOMENT_UNLIKED,
            actorAccountId = byAccountId,
            source = source,
            resourceType = "moment",
            resourceId = momentId,
            recipientAccountIds = moments.visibleAccountIds(momentId, authorOf(momentId), latestVersionOf(momentId)),
            traceId = traceId,
            now = now,
        )
    }

    // ---------- 评论（FR-MOM-010 / 015：可见性继承原动态受众） ----------

    fun comment(
        connection: Connection,
        momentId: String,
        byAccountId: String,
        content: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): MomentComment {
        requireVisible(momentId, byAccountId)
        if (content.isBlank()) {
            throw MomentFieldException("评论正文不能为空白（OCH-1007）")
        }
        val commentId = UuidV7.generate()
        connection.prepareStatement(
            "INSERT INTO moment_comment (comment_id, moment_id, author_account_id, content, status, " +
                "source, credential_id, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, 'active', ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, commentId)
            statement.setString(2, momentId)
            statement.setString(3, byAccountId)
            statement.setString(4, content)
            statement.setString(5, source.wire())
            if (credentialId == null) statement.setNull(6, java.sql.Types.VARCHAR) else statement.setString(6, credentialId)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.executeUpdate()
        }
        EventService(db).append(
            connection = connection,
            type = EventType.MOMENT_COMMENTED,
            actorAccountId = byAccountId,
            source = source,
            resourceType = "moment_comment",
            resourceId = commentId,
            recipientAccountIds = moments.visibleAccountIds(momentId, authorOf(momentId), latestVersionOf(momentId)),
            traceId = traceId,
            now = now,
        )
        return commentById(commentId)!!
    }

    /** 删除自己评论（FR-MOM-007 / 附录 11 作者权限校验；非本人 / 不存在 / 已删除同形 OCH-3001）。 */
    fun deleteOwnComment(
        connection: Connection,
        commentId: String,
        byAccountId: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ) {
        val comment = commentById(commentId)
        if (comment == null || comment.authorAccountId != byAccountId || comment.status == "deleted") {
            throw MomentAccessException("评论不存在或不可删除: $commentId（OCH-3001）")
        }
        connection.prepareStatement(
            "UPDATE moment_comment SET status = 'deleted', updated_at = ? WHERE comment_id = ?",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, commentId)
            statement.executeUpdate()
        }
        EventService(db).append(
            connection = connection,
            type = EventType.MOMENT_COMMENT_DELETED,
            actorAccountId = byAccountId,
            source = source,
            resourceType = "moment_comment",
            resourceId = commentId,
            recipientAccountIds = moments.visibleAccountIds(comment.momentId, authorOf(comment.momentId), latestVersionOf(comment.momentId)),
            traceId = traceId,
            now = now,
        )
    }

    // ---------- 读模型（无鉴权行读取；鉴权一律经 MomentService.canView） ----------

    /** 动态评论（active 按时间升序——会话式阅读顺序；逐条对 [viewerAccountId] 继承鉴权在装配层）。 */
    fun commentsFor(momentId: String, limit: Int): List<MomentComment> {
        require(limit >= 1) { "limit 必须为正整数" }
        return db.connection.prepareStatement(
            "SELECT * FROM moment_comment WHERE moment_id = ? AND status = 'active' " +
                "ORDER BY created_at ASC, comment_id ASC LIMIT ?",
        ).use { statement ->
            statement.setString(1, momentId)
            statement.setInt(2, limit)
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<MomentComment>()
                while (rs.next()) rows.add(mapComment(rs))
                rows
            }
        }
    }

    fun likeCountFor(momentId: String): Long =
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM moment_like WHERE moment_id = ?",
        ).use { statement ->
            statement.setString(1, momentId)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    fun likedBy(momentId: String, accountId: String): Boolean =
        db.connection.prepareStatement(
            "SELECT 1 FROM moment_like WHERE moment_id = ? AND account_id = ?",
        ).use { statement ->
            statement.setString(1, momentId)
            statement.setString(2, accountId)
            statement.executeQuery().use { rs -> rs.next() }
        }

    fun displayNameOf(accountId: String): String? = moments.displayNameOf(accountId)

    fun commentById(commentId: String): MomentComment? =
        db.connection.prepareStatement("SELECT * FROM moment_comment WHERE comment_id = ?").use { statement ->
            statement.setString(1, commentId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                mapComment(rs)
            }
        }

    // ---------- 内部 ----------

    /** 互动入口统一可见性守卫（T-P4-03 收敛到 [MomentService.requireViewable] 单点）：不可见 / 不存在 / 已删除同形 OCH-3002（FR-MOM-013 / 015 / H18）。 */
    private fun requireVisible(momentId: String, byAccountId: String) {
        moments.requireViewable(byAccountId, momentId)
    }

    private fun authorOf(momentId: String): String =
        moments.momentById(momentId)?.authorAccountId
            ?: throw MomentNotVisibleException("动态不可见: $momentId（OCH-3002）")

    private fun latestVersionOf(momentId: String): Long =
        moments.momentById(momentId)?.audienceVersion
            ?: throw MomentNotVisibleException("动态不可见: $momentId（OCH-3002）")

    private fun mapComment(rs: java.sql.ResultSet): MomentComment = MomentComment(
        commentId = rs.getString("comment_id"),
        momentId = rs.getString("moment_id"),
        authorAccountId = rs.getString("author_account_id"),
        content = rs.getString("content"),
        status = rs.getString("status"),
        source = MomentService.sourceFromWire(rs.getString("source")),
        credentialId = rs.getString("credential_id"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
    )
}
