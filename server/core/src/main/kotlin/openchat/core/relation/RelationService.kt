package openchat.core.relation

import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.event.EventService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7

/**
 * 双账号关系领域服务（规格 11 Relation / FR-CON-003 / 006 / 010 / FR-GOV-004 / FR-PRO-009 / T-P1-05）。
 *
 * - 同一双方唯一：无序对规范化（accountA < accountB）+ 唯一索引；解除后重新建立
 *   复用同一行（状态回到 established，历史经 row_version 与时间戳可追踪）；
 * - FR-CON-003：[statusBetween] 是唯一状态判定入口（未建立 / 申请中 / 已建立 / 已屏蔽 / 已解除）；
 * - FR-CON-010：解除与屏蔽在本行原子落库；消息 / 动态受众 / 群成员资格 / 事件权限的
 *   同步失效由各消费域按本表状态判定（接线随 T-P2 各任务，域层先提供唯一事实源）；
 * - FR-GOV-004：屏蔽为方向性行（blocker 阻止 blocked），不删除关系行；
 * - FR-PRO-009 / C40：本地备注按（owner, target）私有，只存在 owner 视角，不影响他人。
 *
 * 本服务无任何主体类型分支（FR-CON-006 / H02 同口径）。
 */
class RelationService(private val db: SqliteDatabase) {

    private val events = EventService(db)

    // ---------- 判定（FR-CON-003） ----------

    /** 双账号关系的唯一判定入口。任一方向屏蔽即 BLOCKED（FR-GOV-004 阻断全部新交互）。 */
    fun statusBetween(
        accountIdARef: String,
        accountIdBRef: String,
        now: String = UtcClock.now(),
    ): PairStatus {
        val localServerId = AccountRef.localServerId(db)
        val a = AccountRef.resolveLocal(accountIdARef, localServerId, accountIdARef)
        val b = AccountRef.resolveLocal(accountIdBRef, localServerId, accountIdBRef)
        val relation = relationBetween(a, b)
        val pending = RelationRequestService(db).findPendingBetween(a, b)
        val blocks = blocksBetween(a, b)
        val state = when {
            blocks.isNotEmpty() -> PairState.BLOCKED
            pending != null -> PairState.PENDING
            relation?.status == "established" -> PairState.ESTABLISHED
            relation?.status == "dissolved" -> PairState.DISSOLVED
            else -> PairState.NONE
        }
        return PairStatus(state = state, relation = relation, pendingRequest = pending, blocks = blocks)
    }

    /** [blocker] 是否屏蔽了 [blocked]（方向性判定；供消息 / 动态 / 群域鉴权复用）。 */
    fun isBlocked(blockerAccountId: String, blockedAccountId: String): Boolean {
        db.connection.prepareStatement(
            "SELECT 1 FROM relation_block WHERE blocker_account_id = ? AND blocked_account_id = ?",
        ).use { statement ->
            statement.setString(1, blockerAccountId)
            statement.setString(2, blockedAccountId)
            statement.executeQuery().use { rs -> return rs.next() }
        }
    }

    /** 关系行（无序对规范化），无行返回 null。 */
    fun relationBetween(accountIdA: String, accountIdB: String): Relation? {
        val (a, b) = canonical(accountIdA, accountIdB)
        db.connection.prepareStatement(
            "SELECT relation_id, account_a_id, account_b_id, status, established_at, dissolved_at, " +
                "created_at, updated_at, row_version FROM relation " +
                "WHERE account_a_id = ? AND account_b_id = ?",
        ).use { statement ->
            statement.setString(1, a)
            statement.setString(2, b)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return Relation(
                    relationId = rs.getString("relation_id"),
                    accountAId = rs.getString("account_a_id"),
                    accountBId = rs.getString("account_b_id"),
                    status = rs.getString("status"),
                    establishedAt = rs.getString("established_at"),
                    dissolvedAt = rs.getString("dissolved_at"),
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }
    }

    /** 账号的全部 established 关系（自己的关系，FR-CON-004：不枚举无关账号）。 */
    fun listEstablishedFor(accountId: String): List<Relation> {
        val sql = "SELECT relation_id, account_a_id, account_b_id, status, established_at, dissolved_at, " +
            "created_at, updated_at, row_version FROM relation " +
            "WHERE status = 'established' AND (account_a_id = ? OR account_b_id = ?) " +
            "ORDER BY established_at, relation_id"
        return db.connection.prepareStatement(sql).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, accountId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Relation>()
                while (rs.next()) {
                    out.add(
                        Relation(
                            relationId = rs.getString("relation_id"),
                            accountAId = rs.getString("account_a_id"),
                            accountBId = rs.getString("account_b_id"),
                            status = rs.getString("status"),
                            establishedAt = rs.getString("established_at"),
                            dissolvedAt = rs.getString("dissolved_at"),
                            createdAt = rs.getString("created_at"),
                            updatedAt = rs.getString("updated_at"),
                            rowVersion = rs.getLong("row_version"),
                        ),
                    )
                }
                out
            }
        }
    }

    // ---------- 状态迁移 ----------

    /** 建立 / 恢复关系（申请接受的唯一内部入口；无序对一行，解除后复用）。 */
    fun establish(accountIdA: String, accountIdB: String, now: String = UtcClock.now()): Relation {
        val (a, b) = canonical(accountIdA, accountIdB)
        val existing = relationBetween(a, b)
        if (existing?.status == "established") return existing
        if (existing == null) {
            db.connection.prepareStatement(
                "INSERT INTO relation (relation_id, account_a_id, account_b_id, status, " +
                    "established_at, created_at, updated_at) VALUES (?, ?, ?, 'established', ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, UuidV7.generate())
                statement.setString(2, a)
                statement.setString(3, b)
                statement.setString(4, now)
                statement.setString(5, now)
                statement.setString(6, now)
                statement.executeUpdate()
            }
        } else {
            // 解除后重新建立：同一双方唯一（规格 11），状态回 established 并刷新建立时间
            db.connection.prepareStatement(
                "UPDATE relation SET status = 'established', established_at = ?, dissolved_at = NULL, " +
                    "updated_at = ?, row_version = row_version + 1 " +
                    "WHERE relation_id = ? AND status = 'dissolved'",
            ).use { statement ->
                statement.setString(1, now)
                statement.setString(2, now)
                statement.setString(3, existing.relationId)
                statement.executeUpdate()
            }
        }
        return relationBetween(a, b)!!
    }

    /**
     * 解除关系（FR-CON-010）：任一方可解除；established → dissolved，dissolved_at 落库。
     * 无关系行或已解除抛 [RelationRequestStateException] 语义的状态守卫（幂等解除由调用方
     * 先经 [statusBetween] 判定，本方法不静默成功）。
     */
    fun dissolve(
        byAccountId: String,
        otherRef: String,
        now: String = UtcClock.now(),
        source: Source = Source.APP,
        traceId: String = UuidV7.generate(),
    ): Relation {
        val localServerId = AccountRef.localServerId(db)
        val other = AccountRef.resolveLocal(otherRef, localServerId, otherRef)
        val relation = relationBetween(byAccountId, other)
            ?: throw RelationRequestStateException("双方无已建立关系，无从解除")
        if (relation.status != "established") {
            throw RelationRequestStateException("关系已解除，不得重复解除")
        }
        db.connection.prepareStatement(
            "UPDATE relation SET status = 'dissolved', dissolved_at = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE relation_id = ? AND status = 'established'",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, now)
            statement.setString(3, relation.relationId)
            statement.executeUpdate()
        }
        // KI-008 / D-A-188：关系解除是双边事实，两侧视图都变，双方各得一行事件
        events.append(
            connection = db.connection,
            type = EventType.RELATION_REMOVED,
            actorAccountId = byAccountId,
            source = source,
            resourceType = "relation",
            resourceId = relation.relationId,
            recipientAccountIds = listOf(byAccountId, other),
            traceId = traceId,
            now = now,
        )
        return relationBetween(byAccountId, other)!!
    }

    // ---------- 屏蔽（FR-GOV-004 / FR-CON-009，方向性行） ----------

    /** 屏蔽：幂等（重复屏蔽返回现状）；屏蔽不删除关系行。 */
    fun block(
        blockerAccountId: String,
        blockedRef: String,
        now: String = UtcClock.now(),
        source: Source = Source.APP,
        traceId: String = UuidV7.generate(),
    ): BlockRow {
        val localServerId = AccountRef.localServerId(db)
        val blocked = AccountRef.resolveLocal(blockedRef, localServerId, blockedRef)
        if (blocked == blockerAccountId) {
            throw RelationFieldException("不能屏蔽自己")
        }
        if (!isBlocked(blockerAccountId, blocked)) {
            db.connection.prepareStatement(
                "INSERT INTO relation_block (blocker_account_id, blocked_account_id, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, blockerAccountId)
                statement.setString(2, blocked)
                statement.setString(3, now)
                statement.setString(4, now)
                statement.executeUpdate()
            }
            // KI-008 / D-A-188：只通知屏蔽发起者本人——通知被屏蔽方等于对外泄露屏蔽行为，
            // 同 account.status_changed 自收先例（D-A-110）。重复屏蔽（幂等）不发射。
            events.append(
                connection = db.connection,
                type = EventType.RELATION_BLOCKED,
                actorAccountId = blockerAccountId,
                source = source,
                resourceType = "relation",
                resourceId = blocked,
                recipientAccountIds = listOf(blockerAccountId),
                traceId = traceId,
                now = now,
            )
        }
        return blockRow(blockerAccountId, blocked)!!
    }

    /** 解除屏蔽：无此屏蔽行抛状态守卫（不静默成功）。 */
    fun unblock(blockerAccountId: String, blockedRef: String, now: String = UtcClock.now()) {
        val localServerId = AccountRef.localServerId(db)
        val blocked = AccountRef.resolveLocal(blockedRef, localServerId, blockedRef)
        db.connection.prepareStatement(
            "DELETE FROM relation_block WHERE blocker_account_id = ? AND blocked_account_id = ?",
        ).use { statement ->
            statement.setString(1, blockerAccountId)
            statement.setString(2, blocked)
            if (statement.executeUpdate() == 0) {
                throw RelationRequestStateException("该方向不存在屏蔽，无从解除")
            }
        }
    }

    /** 双方之间的全部屏蔽行（两个方向，BLOCKED 判定依据）。 */
    private fun blocksBetween(accountIdA: String, accountIdB: String): List<BlockRow> {
        val out = mutableListOf<BlockRow>()
        val sql = "SELECT blocker_account_id, blocked_account_id, created_at, updated_at, row_version " +
            "FROM relation_block WHERE (blocker_account_id = ? AND blocked_account_id = ?) OR " +
            "(blocker_account_id = ? AND blocked_account_id = ?) ORDER BY created_at"
        db.connection.prepareStatement(sql).use { statement ->
            statement.setString(1, accountIdA)
            statement.setString(2, accountIdB)
            statement.setString(3, accountIdB)
            statement.setString(4, accountIdA)
            statement.executeQuery().use { rs ->
                while (rs.next()) out.add(mapBlockRow(rs))
            }
        }
        return out
    }

    private fun blockRow(blocker: String, blocked: String): BlockRow? {
        db.connection.prepareStatement(
            "SELECT blocker_account_id, blocked_account_id, created_at, updated_at, row_version " +
                "FROM relation_block WHERE blocker_account_id = ? AND blocked_account_id = ?",
        ).use { statement ->
            statement.setString(1, blocker)
            statement.setString(2, blocked)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return mapBlockRow(rs)
            }
        }
    }

    private fun mapBlockRow(rs: java.sql.ResultSet): BlockRow = BlockRow(
        blockerAccountId = rs.getString("blocker_account_id"),
        blockedAccountId = rs.getString("blocked_account_id"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    // ---------- 本地备注（FR-PRO-009 / C40：owner 私有，不影响他人） ----------

    /** 设置本地备注；[remark] 为空白时删除备注（清除）。 */
    fun setRemark(ownerAccountId: String, targetRef: String, remark: String?, now: String = UtcClock.now()) {
        val localServerId = AccountRef.localServerId(db)
        val target = AccountRef.resolveLocal(targetRef, localServerId, targetRef)
        if (target == ownerAccountId) {
            throw RelationFieldException("不能为自己设置备注")
        }
        if (remark.isNullOrBlank()) {
            db.connection.prepareStatement(
                "DELETE FROM account_remark WHERE owner_account_id = ? AND target_account_id = ?",
            ).use { statement ->
                statement.setString(1, ownerAccountId)
                statement.setString(2, target)
                statement.executeUpdate()
            }
            return
        }
        db.connection.prepareStatement(
            "INSERT INTO account_remark (owner_account_id, target_account_id, remark, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?) ON CONFLICT(owner_account_id, target_account_id) " +
                "DO UPDATE SET remark = excluded.remark, updated_at = excluded.updated_at, " +
                "row_version = row_version + 1",
        ).use { statement ->
            statement.setString(1, ownerAccountId)
            statement.setString(2, target)
            statement.setString(3, remark)
            statement.setString(4, now)
            statement.setString(5, now)
            statement.executeUpdate()
        }
    }

    /** owner 视角的本地备注；未设置返回 null。他人视角不可达（OCH-3001 鉴权在 API 层）。 */
    fun remarkFor(ownerAccountId: String, targetRef: String): String? {
        val localServerId = AccountRef.localServerId(db)
        val target = AccountRef.resolveLocal(targetRef, localServerId, targetRef)
        db.connection.prepareStatement(
            "SELECT remark FROM account_remark WHERE owner_account_id = ? AND target_account_id = ?",
        ).use { statement ->
            statement.setString(1, ownerAccountId)
            statement.setString(2, target)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return rs.getString(1)
            }
        }
    }

    companion object {
        /** 无序对规范化：UUID v7 字符串字典序（时间戳前缀保证稳定）。 */
        fun canonical(accountIdA: String, accountIdB: String): Pair<String, String> =
            if (accountIdA < accountIdB) accountIdA to accountIdB else accountIdB to accountIdA
    }
}
