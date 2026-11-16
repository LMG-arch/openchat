package openchat.governance

import openchat.contracts.model.Source
import openchat.core.relation.RelationService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7

/**
 * 屏蔽服务（FR-GOV-004 / FR-CON-009 / H17 / AC-37）。
 *
 * 判据锚点：
 * - **零重复实现**：屏蔽的真实判定与行维护完全复用既有 [RelationService]
 *   （`relation_block` 方向性行 + `PairState.BLOCKED` 双向判定，已由 T-P1-05 与
 *   SecurityTest 断言「双方任一方向屏蔽即阻断全部新交互」）。本服务只补 HTTP 面需要的
 *   「幂等语义 + 不通知被屏蔽方 + 只返回本人视角」三件外壳；
 * - **不通知被屏蔽方**（FR-GOV-004）：屏蔽事件（`relation.blocked`，KI-008 / D-A-188）
 *   的接收面恒为屏蔽发起者本人，被屏蔽方不获得任何事件，无法感知处置细节；
 * - **四种主体组合同一判定**（SEC-023 / H11）：不分支账号类型，不读 `actor_type`；
 * - **同形拒绝**（SEC-009）：目标不存在与「不可屏蔽」同形 [GovernanceNotFoundException]。
 */
class BlockService(private val db: SqliteDatabase) {

    private val relations = RelationService(db)

    /** 屏蔽（幂等）：重复屏蔽返回现状，不新增行、不发事件。 */
    fun block(
        blockerAccountId: String,
        targetAccountId: String,
        now: String = UtcClock.now(),
        source: Source = Source.APP,
        traceId: String = UuidV7.generate(),
    ): BlockResult {
        if (!UuidV7.isValid(targetAccountId)) {
            throw GovernanceFieldException("account_id 必须为 UUID v7: $targetAccountId")
        }
        if (targetAccountId == blockerAccountId) {
            throw GovernanceFieldException("不能屏蔽自己")
        }
        if (!accountExists(targetAccountId)) {
            throw GovernanceNotFoundException("账号不存在: $targetAccountId")
        }
        val row = relations.block(
            blockerAccountId = blockerAccountId,
            blockedRef = targetAccountId,
            now = now,
            source = source,
            traceId = traceId,
        )
        return BlockResult(accountId = targetAccountId, blocked = true, blockedAt = row.createdAt)
    }

    /** 解除屏蔽（幂等）：未屏蔽时返回 blocked=false，不抛错（HTTP 面幂等语义）。 */
    fun unblock(blockerAccountId: String, targetAccountId: String, now: String = UtcClock.now()): BlockResult {
        if (!UuidV7.isValid(targetAccountId)) {
            throw GovernanceFieldException("account_id 必须为 UUID v7: $targetAccountId")
        }
        val existing = blockRow(blockerAccountId, targetAccountId)
            ?: return BlockResult(accountId = targetAccountId, blocked = false, blockedAt = null)
        relations.unblock(blockerAccountId, targetAccountId, now)
        return BlockResult(accountId = targetAccountId, blocked = false, blockedAt = existing)
    }

    /** 我屏蔽的账号（只返回本人视角：不返回谁屏蔽了自己，FR-GOV-004 不暴露处置细节）。 */
    fun listMine(blockerAccountId: String, limit: Int, after: CursorKey? = null): List<BlockResult> {
        val sql = buildString {
            append("SELECT blocked_account_id, created_at FROM relation_block WHERE blocker_account_id = ?")
            if (after != null) append(" AND (created_at < ? OR (created_at = ? AND blocked_account_id < ?))")
            append(" ORDER BY created_at DESC, blocked_account_id DESC LIMIT ?")
        }
        db.connection.prepareStatement(sql).use { statement ->
            var i = 1
            statement.setString(i++, blockerAccountId)
            if (after != null) {
                statement.setString(i++, after.createdAt)
                statement.setString(i++, after.createdAt)
                statement.setString(i++, after.id)
            }
            statement.setInt(i, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<BlockResult>()
                while (rs.next()) {
                    out.add(BlockResult(rs.getString(1), blocked = true, blockedAt = rs.getString(2)))
                }
                return out
            }
        }
    }

    private fun blockRow(blocker: String, blocked: String): String? =
        db.connection.prepareStatement(
            "SELECT created_at FROM relation_block WHERE blocker_account_id = ? AND blocked_account_id = ?",
        ).use { statement ->
            statement.setString(1, blocker)
            statement.setString(2, blocked)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    private fun accountExists(accountId: String): Boolean =
        db.connection.prepareStatement("SELECT 1 FROM account WHERE account_id = ?").use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs -> rs.next() }
        }
}

/** 屏蔽回执（`blocked=false` 表示当前未屏蔽）。 */
data class BlockResult(
    val accountId: String,
    val blocked: Boolean,
    val blockedAt: String?,
)
