package openchat.core.moment

import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.core.media.MediaService
import openchat.core.relation.RelationService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.Connection

/**
 * 空间动态领域服务（FR-MOM-001—009 / 012 / 014 / 014A / 016 / 附录 11 /
 * 计划书 7.5 T-P4-01）。
 *
 * 判据锚点：
 * - FR-MOM-001：纯文字 / 纯图片 / 图文三形态均可发布，「空动态禁止」= 正文空白且无媒体
 *   即拒绝（OCH-1007，跨表条件由领域守卫承接，M027 迁移注释同口径）；
 * - FR-MOM-003：字数（CFG-36，Unicode 字符计数）与图数（CFG-37）上限启动期注入
 *   （[MomentServiceLimits]），超出 OCH-1007 显式报错不静默截断；
 * - FR-MOM-012 / 016：受众三态（全部联系人 / 指定联系人 / 仅自己）；指定目标必须为本
 *   实例账号（OCH-1003），账号类型不参与过滤（真人 / AI 同一路径，H02 同口径）；
 * - FR-MOM-014：发布后允许修改受众，每次修改保存**新版本受众快照**并重新鉴权；
 *   历史快照行永不删除（DoD「受众快照版本可追溯」），最新版本（[Moment.audienceVersion]）
 *   是唯一鉴权依据；
 * - FR-MOM-014A：关系解除或屏蔽后历史动态对相关主体立即失效——可见性每次请求实时按
 *   最新快照 + 关系表判定，无缓存无独立授权表（D-A-073，同 D-A-067 派生模型口径）；
 * - FR-MOM-006 / 007：删除与管理仅限作者本人；非作者 / 不存在 / 已删除同形 OCH-3001
 *   不暴露存在性（D-A-061 媒体域同形先例）；
 * - FR-MOM-008：草稿按（所有者, 类型）一行 upsert，发布成功由接口装配层清草稿；
 *   草稿媒体存 JSON 数组（发布时逐个按媒体引用守卫重新校验，D-A-072）。
 *
 * 写方法必须在调用方写事务内执行（标准写管线或测试事务）：动态行、快照行、媒体引用行
 * 与事件同事务原子生效（计划书 4.2 第 6 步同口径）。
 */
class MomentService(
    private val db: SqliteDatabase,
    val limits: MomentServiceLimits,
    private val media: MediaService,
) {

    // ---------- 发布（FR-MOM-001 / 002 / 003 / 012 / 016） ----------

    fun publish(
        connection: Connection,
        authorAccountId: String,
        content: String,
        mediaIds: List<String>,
        audience: MomentAudienceSpec,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Moment {
        validateContent(content, mediaIds)
        validateMediaRefs(mediaIds, authorAccountId)
        validateAudience(audience)
        val momentId = UuidV7.generate()
        insertMoment(connection, momentId, authorAccountId, content, audience, source, credentialId, now)
        insertAudienceSnapshot(connection, momentId, 1, authorAccountId, audience, now)
        insertMediaRefs(connection, momentId, mediaIds)
        val recipients = visibleAccountIds(authorAccountId, audience)
        EventService(db).append(
            connection = connection,
            type = EventType.MOMENT_CREATED,
            actorAccountId = authorAccountId,
            source = source,
            resourceType = "moment",
            resourceId = momentId,
            recipientAccountIds = recipients,
            traceId = traceId,
            now = now,
        )
        return momentById(momentId)!!
    }

    // ---------- 受众变更（FR-MOM-014 / H18：新版本快照 + 重新鉴权） ----------

    fun updateAudience(
        connection: Connection,
        momentId: String,
        byAccountId: String,
        audience: MomentAudienceSpec,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Moment {
        val moment = requireAuthorMoment(momentId, byAccountId)
        validateAudience(audience)
        val latestVersion = moment.audienceVersion
        val current = audienceSpecOf(momentId, latestVersion)
        if (current == audience) {
            return moment // 与最新快照一致：幂等返回，不产生空版本（快照历史只记录真实变更）
        }
        val newVersion = latestVersion + 1
        insertAudienceSnapshot(connection, momentId, newVersion, byAccountId, audience, now)
        connection.prepareStatement(
            "UPDATE moment SET audience_scope = ?, current_audience_version = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE moment_id = ?",
        ).use { statement ->
            statement.setString(1, audience.scope.wire)
            statement.setLong(2, newVersion)
            statement.setString(3, now)
            statement.setString(4, momentId)
            statement.executeUpdate()
        }
        EventService(db).append(
            connection = connection,
            type = EventType.MOMENT_AUDIENCE_CHANGED,
            actorAccountId = byAccountId,
            source = source,
            resourceType = "moment",
            resourceId = momentId,
            recipientAccountIds = visibleAccountIds(byAccountId, audience),
            traceId = traceId,
            now = now,
        )
        return momentById(momentId)!!
    }

    // ---------- 删除（FR-MOM-006：仅作者本人；行保留审计） ----------

    fun delete(
        connection: Connection,
        momentId: String,
        byAccountId: String,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Moment {
        val moment = requireAuthorMoment(momentId, byAccountId)
        if (moment.status == "deleted") {
            return moment // 幂等：重复删除同形成功，不重复发事件（媒体域 delete 幂等先例）
        }
        val recipients = visibleAccountIds(momentId, moment.authorAccountId, moment.audienceVersion)
        connection.prepareStatement(
            "UPDATE moment SET status = 'deleted', updated_at = ?, row_version = row_version + 1 " +
                "WHERE moment_id = ?",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, momentId)
            statement.executeUpdate()
        }
        EventService(db).append(
            connection = connection,
            type = EventType.MOMENT_DELETED,
            actorAccountId = byAccountId,
            source = source,
            resourceType = "moment",
            resourceId = momentId,
            recipientAccountIds = recipients,
            traceId = traceId,
            now = now,
        )
        return momentById(momentId)!!
    }

    // ---------- 可见性判定（FR-MOM-013 / 014 / 014A：逐次按最新快照实时鉴权） ----------

    /**
     * [viewerAccountId] 能否看到动态（最新受众快照 + 关系实时判定）。
     * 不存在 / 已删除 / 非受众统一 false——读路径映射 OCH-3002（404 不暴露存在性），
     * 由装配层把 false 归一为同形拒绝。
     */
    fun canView(viewerAccountId: String, momentId: String, now: String = UtcClock.now()): Boolean {
        val moment = momentById(momentId) ?: return false
        if (moment.status != "active") return false
        if (viewerAccountId == moment.authorAccountId) return true
        return visibleToSnapshot(viewerAccountId, moment.authorAccountId, momentId, moment.audienceVersion)
    }

    /**
     * 动态可见性统一守卫（T-P4-03 鉴权中间件入口 / H18）：详情、互动（点赞 / 评论）等
     * 单资源读取一律经本入口逐次判定，不可见 / 不存在 / 已删除同形抛
     * [MomentNotVisibleException]（OCH-3002 404 不暴露存在性）。列表读（动态流 / 个人空间）
     * 走逐条过滤不抛错（无权限条目不返回，FR-MOM-015）。
     */
    fun requireViewable(viewerAccountId: String, momentId: String) {
        if (!canView(viewerAccountId, momentId)) {
            throw MomentNotVisibleException("动态不可见: $momentId（OCH-3002）")
        }
    }

    /**
     * 动态图片受众派生授权（T-P4-03 媒体面 / H18 可见性继承）：媒体被任一 active 动态
     * 引用且请求者对该动态可见即放行——判定复用 [canView]（最新快照 + 关系实时，无缓存），
     * 受众修改 / 关系解除 / 动态删除后立即失效。无动态引用返回 false（消息引用派生与
     * 所有者路径不受影响，见 [MediaService] 读守卫）。
     */
    fun canViewMedia(viewerAccountId: String, mediaId: String): Boolean {
        val referencingMoments = db.connection.prepareStatement(
            "SELECT moment_id FROM moment_media WHERE media_id = ?",
        ).use { statement ->
            statement.setString(1, mediaId)
            statement.executeQuery().use { rs ->
                val ids = mutableListOf<String>()
                while (rs.next()) ids.add(rs.getString(1))
                ids
            }
        }
        return referencingMoments.any { canView(viewerAccountId, it) }
    }

    /** 当前可见账号全集（作者 + 最新快照解析出的受众；事件投递接收面，FR-MOM-011 / 015）。 */
    fun visibleAccountIds(momentId: String, authorAccountId: String, snapshotVersion: Long): List<String> {
        val spec = audienceSpecOf(momentId, snapshotVersion)
        return visibleAccountIds(authorAccountId, spec)
    }

    // ---------- 读模型（FR-MOM-004 / 005：发布时间倒序分页，个人空间） ----------

    /**
     * 个人空间：[authorAccountId] 的 active 动态按发布时间倒序，逐条对 [viewerAccountId] 鉴权。
     * 先物化候选行再逐条鉴权（同一 JDBC 连接上嵌套查询会使遍历中的外层游标失效，
     * SQLite JDBC 单语句游标语义）；本地实例规模可接受，分页经 [limit] 截断。
     */
    fun listPersonalSpace(
        authorAccountId: String,
        viewerAccountId: String,
        limit: Int,
        beforeCreatedAt: String? = null,
        beforeMomentId: String? = null,
        now: String = UtcClock.now(),
    ): List<Moment> {
        require(limit >= 1) { "limit 必须为正整数" }
        // keyset 游标复合谓词与 ORDER BY（created_at DESC, moment_id DESC）对齐：
        // 同毫秒发布按 ID 决胜续页，不漏项不重复（T-P4-02 分页判据）
        require((beforeCreatedAt == null) == (beforeMomentId == null)) {
            "keyset 游标必须同时携带 beforeCreatedAt 与 beforeMomentId"
        }
        val candidates = db.connection.prepareStatement(
            "SELECT * FROM moment WHERE author_account_id = ? AND status = 'active' " +
                "AND (? IS NULL OR created_at < ? OR (created_at = ? AND moment_id < ?)) " +
                "ORDER BY created_at DESC, moment_id DESC",
        ).use { statement ->
            statement.setString(1, authorAccountId)
            statement.setString(2, beforeCreatedAt)
            statement.setString(3, beforeCreatedAt)
            statement.setString(4, beforeCreatedAt)
            statement.setString(5, beforeMomentId)
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<Moment>()
                while (rs.next()) rows.add(mapMoment(rs))
                rows
            }
        }
        return candidates.filter { moment ->
            viewerAccountId == authorAccountId ||
                visibleToSnapshot(viewerAccountId, authorAccountId, moment.momentId, moment.audienceVersion)
        }.take(limit)
    }

    /**
     * 动态流（FR-MOM-004）：请求者按最新受众快照授权可见的全部账号 active 动态，
     * 发布时间倒序 keyset 分页。与 [listPersonalSpace] 同口径：先物化候选行再逐条
     * 实时鉴权（D-A-073 无缓存判定），无权限条目不返回不暴露存在性（FR-MOM-015）。
     */
    fun listFeed(
        viewerAccountId: String,
        limit: Int,
        beforeCreatedAt: String? = null,
        beforeMomentId: String? = null,
        now: String = UtcClock.now(),
    ): List<Moment> {
        require(limit >= 1) { "limit 必须为正整数" }
        // 与 [listPersonalSpace] 同口径的复合 keyset 谓词（时间 + ID 决胜），同毫秒不漏项
        require((beforeCreatedAt == null) == (beforeMomentId == null)) {
            "keyset 游标必须同时携带 beforeCreatedAt 与 beforeMomentId"
        }
        val candidates = db.connection.prepareStatement(
            "SELECT * FROM moment WHERE status = 'active' " +
                "AND (? IS NULL OR created_at < ? OR (created_at = ? AND moment_id < ?)) " +
                "ORDER BY created_at DESC, moment_id DESC",
        ).use { statement ->
            statement.setString(1, beforeCreatedAt)
            statement.setString(2, beforeCreatedAt)
            statement.setString(3, beforeCreatedAt)
            statement.setString(4, beforeMomentId)
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<Moment>()
                while (rs.next()) rows.add(mapMoment(rs))
                rows
            }
        }
        return candidates.filter { moment ->
            viewerAccountId == moment.authorAccountId ||
                visibleToSnapshot(viewerAccountId, moment.authorAccountId, moment.momentId, moment.audienceVersion)
        }.take(limit)
    }

    // ---------- 草稿（FR-MOM-008：发布失败保留草稿，可恢复可覆盖） ----------

    fun saveDraft(
        connection: Connection,
        ownerAccountId: String,
        content: String,
        mediaIds: List<String>,
        now: String = UtcClock.now(),
    ) {
        validateContent(content, mediaIds)
        val mediaJson = jsonArrayOf(mediaIds)
        connection.prepareStatement(
            "INSERT INTO moment_draft (owner_account_id, draft_type, content, media_ids, updated_at) " +
                "VALUES (?, 'moment', ?, ?, ?) " +
                "ON CONFLICT (owner_account_id, draft_type) " +
                "DO UPDATE SET content = excluded.content, media_ids = excluded.media_ids, " +
                "updated_at = excluded.updated_at",
        ).use { statement ->
            statement.setString(1, ownerAccountId)
            statement.setString(2, content)
            statement.setString(3, mediaJson)
            statement.setString(4, now)
            statement.executeUpdate()
        }
    }

    fun draftFor(ownerAccountId: String): MomentDraft? =
        db.connection.prepareStatement(
            "SELECT owner_account_id, draft_type, content, media_ids, updated_at FROM moment_draft " +
                "WHERE owner_account_id = ? AND draft_type = 'moment'",
        ).use { statement ->
            statement.setString(1, ownerAccountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                MomentDraft(
                    ownerAccountId = rs.getString("owner_account_id"),
                    draftType = rs.getString("draft_type"),
                    content = rs.getString("content"),
                    mediaIds = parseJsonStringArray(rs.getString("media_ids")),
                    updatedAt = rs.getString("updated_at"),
                )
            }
        }

    fun deleteDraft(connection: Connection, ownerAccountId: String) {
        connection.prepareStatement(
            "DELETE FROM moment_draft WHERE owner_account_id = ? AND draft_type = 'moment'",
        ).use { statement ->
            statement.setString(1, ownerAccountId)
            statement.executeUpdate()
        }
    }

    // ---------- 查询（无鉴权行读取；鉴权一律经 canView / requireAuthorMoment） ----------

    fun momentById(momentId: String): Moment? =
        db.connection.prepareStatement("SELECT * FROM moment WHERE moment_id = ?").use { statement ->
            statement.setString(1, momentId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                mapMoment(rs)
            }
        }

    /** 动态媒体引用（按 position 升序，FR-MOM-009 顺序稳定）。 */
    fun mediaIdsFor(momentId: String): List<String> =
        db.connection.prepareStatement(
            "SELECT media_id FROM moment_media WHERE moment_id = ? ORDER BY position ASC",
        ).use { statement ->
            statement.setString(1, momentId)
            statement.executeQuery().use { rs ->
                val ids = mutableListOf<String>()
                while (rs.next()) ids.add(rs.getString(1))
                ids
            }
        }

    /** 受众快照行（按 target 升序；空串哨兵行表示非 specified 范围）。 */
    fun audienceSnapshot(momentId: String, snapshotVersion: Long): List<MomentAudienceRow> =
        db.connection.prepareStatement(
            "SELECT moment_id, snapshot_version, scope, target_account_id, created_at " +
                "FROM moment_audience WHERE moment_id = ? AND snapshot_version = ? " +
                "ORDER BY target_account_id ASC",
        ).use { statement ->
            statement.setString(1, momentId)
            statement.setLong(2, snapshotVersion)
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<MomentAudienceRow>()
                while (rs.next()) {
                    rows.add(
                        MomentAudienceRow(
                            momentId = rs.getString("moment_id"),
                            snapshotVersion = rs.getLong("snapshot_version"),
                            scope = rs.getString("scope"),
                            targetAccountId = rs.getString("target_account_id"),
                            createdAt = rs.getString("created_at"),
                        ),
                    )
                }
                rows
            }
        }

    // ---------- 内部守卫 ----------

    /** 空动态禁止 + 字数上限（FR-MOM-001 / 003，OCH-1007）。 */
    private fun validateContent(content: String, mediaIds: List<String>) {
        if (content.isBlank() && mediaIds.isEmpty()) {
            throw MomentFieldException("空动态禁止：正文与图片至少其一非空（FR-MOM-001，OCH-1007）")
        }
        if (MomentText.charCount(content) > limits.maxChars) {
            throw MomentFieldException(
                "正文 ${MomentText.charCount(content)} 字超过单条动态上限 ${limits.maxChars} 字（CFG-36，OCH-1007）",
            )
        }
    }

    /** 媒体引用守卫：存在 OCH-3001 / 仅限作者自有媒体（D-A-073）/ available OCH-1007 / 必须图片 OCH-1006。 */
    private fun validateMediaRefs(mediaIds: List<String>, authorAccountId: String) {
        if (mediaIds.size > limits.maxImages) {
            throw MomentFieldException(
                "图片 ${mediaIds.size} 张超过单条动态上限 ${limits.maxImages} 张（CFG-37，OCH-1007）",
            )
        }
        if (mediaIds.toSet().size != mediaIds.size) {
            throw MomentFieldException("图片引用不得重复（OCH-1007）")
        }
        for (mediaId in mediaIds) {
            val asset = media.byIdOrNull(mediaId)
                ?: throw MomentAccessException("引用媒体不存在: $mediaId（OCH-3001）")
            if (asset.ownerAccountId != authorAccountId) {
                throw MomentAccessException("动态图片仅限作者自有媒体: $mediaId（OCH-3001）")
            }
            if (asset.status != "available") {
                throw MomentFieldException("引用媒体不可用（${asset.status}）: $mediaId（OCH-1007）")
            }
            if (asset.mediaType != "image") {
                throw openchat.core.media.MediaTypeNotSupportedException(
                    "动态仅支持图片媒体，实际类型 ${asset.mediaType}: $mediaId（OCH-1006）",
                )
            }
        }
    }

    /** 受众守卫（OCH-1003）：范围与目标清单形态匹配、目标为本实例账号且存在、去重。 */
    private fun validateAudience(audience: MomentAudienceSpec) {
        if (audience.scope == MomentAudienceScope.SPECIFIED && audience.targetAccountIds.isEmpty()) {
            throw MomentAudienceException("指定联系人受众必须携带至少一个目标账号（OCH-1003）")
        }
        if (audience.scope != MomentAudienceScope.SPECIFIED && audience.targetAccountIds.isNotEmpty()) {
            throw MomentAudienceException(
                "受众范围 ${audience.scope.wire} 不接受目标账号清单（OCH-1003）",
            )
        }
        audience.targetAccountIds.forEach { target ->
            val resolved = MomentAccounts.resolveLocal(db, target)
            MomentAccounts.requireExisting(db, resolved, target)
        }
        if (audience.targetAccountIds.toSet().size != audience.targetAccountIds.size) {
            throw MomentAudienceException("受众目标账号不得重复（OCH-1003）")
        }
    }

    /** 非作者修改 / 删除、动态不存在或已删除：同形 OCH-3001（D-A-061 不暴露存在性先例）。 */
    private fun requireAuthorMoment(momentId: String, byAccountId: String): Moment {
        val moment = momentById(momentId)
            ?: throw MomentAccessException("动态不存在或不可管理: $momentId（OCH-3001）")
        if (moment.authorAccountId != byAccountId) {
            throw MomentAccessException("动态不存在或不可管理: $momentId（OCH-3001）")
        }
        return moment
    }

    /** 最新快照可见性：指定目标成员 / 全部联系人已建立关系；任一方向屏蔽即失效（FR-MOM-014A）。 */
    private fun visibleToSnapshot(
        viewerAccountId: String,
        authorAccountId: String,
        momentId: String,
        snapshotVersion: Long,
    ): Boolean {
        val relation = RelationService(db)
        if (relation.isBlocked(viewerAccountId, authorAccountId) ||
            relation.isBlocked(authorAccountId, viewerAccountId)
        ) {
            return false
        }
        val rows = audienceSnapshot(momentId, snapshotVersion)
        if (rows.isEmpty()) return false
        val scope = rows.first().scope
        return when (scope) {
            MomentAudienceScope.SELF_ONLY.wire -> false
            MomentAudienceScope.SPECIFIED.wire ->
                rows.any { it.targetAccountId == viewerAccountId }
            MomentAudienceScope.ALL_CONTACTS.wire ->
                relation.relationBetween(viewerAccountId, authorAccountId)?.status == "established"
            else -> false
        }
    }

    /** 发布 / 变更时点的可见账号全集（事件接收面）：作者 + 快照解析受众。 */
    private fun visibleAccountIds(authorAccountId: String, audience: MomentAudienceSpec): List<String> {
        val visible = mutableListOf(authorAccountId)
        when (audience.scope) {
            MomentAudienceScope.SPECIFIED ->
                audience.targetAccountIds.forEach { visible.add(MomentAccounts.resolveLocal(db, it)) }
            MomentAudienceScope.ALL_CONTACTS -> {
                val relation = RelationService(db)
                relation.listEstablishedFor(authorAccountId).forEach { row ->
                    val other = if (row.accountAId == authorAccountId) row.accountBId else row.accountAId
                    if (!relation.isBlocked(authorAccountId, other) && !relation.isBlocked(other, authorAccountId)) {
                        visible.add(other)
                    }
                }
            }
            MomentAudienceScope.SELF_ONLY -> Unit
        }
        return visible.distinct()
    }

    /** 快照行还原为受众规格（audienceSpecOf：历史快照可追溯的读侧口径）。 */
    private fun audienceSpecOf(momentId: String, snapshotVersion: Long): MomentAudienceSpec {
        val rows = audienceSnapshot(momentId, snapshotVersion)
        if (rows.isEmpty()) {
            throw IllegalStateException("受众快照缺失: $momentId v$snapshotVersion（M027 一致性破坏）")
        }
        val scope = MomentAudienceScope.entries.first { it.wire == rows.first().scope }
        val targets = if (scope == MomentAudienceScope.SPECIFIED) {
            rows.map { it.targetAccountId }
        } else {
            emptyList()
        }
        return MomentAudienceSpec(scope = scope, targetAccountIds = targets)
    }

    private fun insertMoment(
        connection: Connection,
        momentId: String,
        authorAccountId: String,
        content: String,
        audience: MomentAudienceSpec,
        source: Source,
        credentialId: String?,
        now: String,
    ) {
        connection.prepareStatement(
            "INSERT INTO moment (moment_id, author_account_id, content, audience_scope, " +
                "current_audience_version, status, source, credential_id, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, 1, 'active', ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, momentId)
            statement.setString(2, authorAccountId)
            statement.setString(3, content)
            statement.setString(4, audience.scope.wire)
            statement.setString(5, source.wire())
            if (credentialId == null) statement.setNull(6, java.sql.Types.VARCHAR) else statement.setString(6, credentialId)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.executeUpdate()
        }
    }

    /** 快照行落库：非 specified 范围写作者哨兵行（FK→account 完整性，M027 / D-A-072 口径）。 */
    private fun insertAudienceSnapshot(
        connection: Connection,
        momentId: String,
        snapshotVersion: Long,
        authorAccountId: String,
        audience: MomentAudienceSpec,
        now: String,
    ) {
        val targets = if (audience.scope == MomentAudienceScope.SPECIFIED) {
            audience.targetAccountIds.map { MomentAccounts.resolveLocal(db, it) }
        } else {
            listOf(authorAccountId)
        }
        connection.prepareStatement(
            "INSERT INTO moment_audience (moment_id, snapshot_version, scope, target_account_id, created_at) " +
                "VALUES (?, ?, ?, ?, ?)",
        ).use { statement ->
            for (target in targets) {
                statement.setString(1, momentId)
                statement.setLong(2, snapshotVersion)
                statement.setString(3, audience.scope.wire)
                statement.setString(4, target)
                statement.setString(5, now)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    private fun insertMediaRefs(connection: Connection, momentId: String, mediaIds: List<String>) {
        if (mediaIds.isEmpty()) return
        connection.prepareStatement(
            "INSERT INTO moment_media (moment_id, position, media_id) VALUES (?, ?, ?)",
        ).use { statement ->
            mediaIds.forEachIndexed { position, mediaId ->
                statement.setString(1, momentId)
                statement.setInt(2, position)
                statement.setString(3, mediaId)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    private fun mapMoment(rs: java.sql.ResultSet): Moment = Moment(
        momentId = rs.getString("moment_id"),
        authorAccountId = rs.getString("author_account_id"),
        content = rs.getString("content"),
        audienceScope = rs.getString("audience_scope"),
        audienceVersion = rs.getLong("current_audience_version"),
        status = rs.getString("status"),
        source = sourceFromWire(rs.getString("source")),
        credentialId = rs.getString("credential_id"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    /** 读取账号展示名（来自持久化 account_profile，CHG-032）。 */
    fun displayNameOf(accountId: String): String? =
        db.connection.prepareStatement(
            "SELECT display_name FROM account_profile WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getString("display_name") else null
            }
        }

    /** 持久化点赞人清单（按点赞时间升序，附展示名，CHG-032）。 */
    fun likesFor(momentId: String): List<MomentLikerRecord> =
        db.connection.prepareStatement(
            "SELECT l.account_id, p.display_name, l.created_at " +
                "FROM moment_like l " +
                "LEFT JOIN account_profile p ON p.account_id = l.account_id " +
                "WHERE l.moment_id = ? " +
                "ORDER BY l.created_at ASC, l.account_id ASC",
        ).use { statement ->
            statement.setString(1, momentId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<MomentLikerRecord>()
                while (rs.next()) {
                    out.add(
                        MomentLikerRecord(
                            accountId = rs.getString("account_id"),
                            displayName = rs.getString("display_name"),
                            createdAt = rs.getString("created_at"),
                        ),
                    )
                }
                out
            }
        }

    /** 持久化未删除活跃评论清单（按发表时间升序，附作者展示名，CHG-032）。 */
    fun activeCommentsFor(momentId: String, limit: Int = 200): List<MomentCommentRecord> =
        db.connection.prepareStatement(
            "SELECT c.comment_id, c.moment_id, c.author_account_id, p.display_name, " +
                "c.content, c.source, c.created_at, c.updated_at " +
                "FROM moment_comment c " +
                "LEFT JOIN account_profile p ON p.account_id = c.author_account_id " +
                "WHERE c.moment_id = ? AND c.status = 'active' " +
                "ORDER BY c.created_at ASC, c.comment_id ASC LIMIT ?",
        ).use { statement ->
            statement.setString(1, momentId)
            statement.setInt(2, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<MomentCommentRecord>()
                while (rs.next()) {
                    out.add(
                        MomentCommentRecord(
                            commentId = rs.getString("comment_id"),
                            momentId = rs.getString("moment_id"),
                            authorAccountId = rs.getString("author_account_id"),
                            authorDisplayName = rs.getString("display_name"),
                            content = rs.getString("content"),
                            source = sourceFromWire(rs.getString("source")),
                            createdAt = rs.getString("created_at"),
                            updatedAt = rs.getString("updated_at"),
                        ),
                    )
                }
                out
            }
        }

    data class MomentLikerRecord(
        val accountId: String,
        val displayName: String?,
        val createdAt: String,
    )

    data class MomentCommentRecord(
        val commentId: String,
        val momentId: String,
        val authorAccountId: String,
        val authorDisplayName: String?,
        val content: String,
        val source: Source,
        val createdAt: String,
        val updatedAt: String,
    )

    companion object {
        /** source 列 wire → 枚举（MediaService.sourceEnumName 同口径）。 */
        fun sourceFromWire(wire: String): Source = when (wire) {
            "app" -> Source.APP
            "agent" -> Source.AGENT
            "web" -> Source.WEB
            "admin" -> Source.ADMIN
            else -> throw MomentFieldException("source 枚举非法: $wire")
        }

        /** media_ids JSON 数组编码（草稿媒体清单，D-A-072）。 */
        fun jsonArrayOf(ids: List<String>): String {
            val quoted = ids.joinToString(",") { id ->
                "\"" + id.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            }
            return "[$quoted]"
        }

        /** media_ids JSON 数组解码（仅接受字符串数组，其余形态视为脏数据拒绝）。 */
        fun parseJsonStringArray(json: String): List<String> {
            val element = openchat.contracts.OpenchatJson.parseToJsonElement(json)
            require(element is kotlinx.serialization.json.JsonArray) { "草稿 media_ids 必须为 JSON 数组" }
            return element.map { item ->
                require(item is kotlinx.serialization.json.JsonPrimitive && item.isString) {
                    "草稿 media_ids 元素必须为字符串"
                }
                item.content
            }
        }
    }
}
