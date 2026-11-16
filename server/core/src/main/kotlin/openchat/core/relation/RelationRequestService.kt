package openchat.core.relation

import openchat.core.account.AccountService
import openchat.core.account.AccountStatus
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.event.EventService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7

/**
 * 好友申请领域服务（规格 11 RelationRequest / FR-CON-002 / 007 / 008 / 014 / T-P1-05）。
 *
 * - FR-CON-007：申请含申请 ID、发起账号、接收账号、状态、附言、幂等 ID、时间；
 *   幂等键唯一，重用同键同参返回既有申请（幂等），同键异参拒绝（OCH-4001）；
 * - OCH-4005 / 申请状态互斥：同一双方存在未完结申请或已建立关系时拒绝新申请
 *   （数据库底线为 M016 的 pending 无序对部分唯一索引）；
 * - FR-CON-008：只有接收方可接受 / 拒绝，只有发起方可取消（OCH-3001 守卫）；
 * - FR-CON-014：目标必须属于本实例（[AccountRef.resolveLocal]，跨服标识 OCH-3003）；
 * - 注销中 / 已注销账号不得收发申请（账号状态守卫）。
 *
 * 过期（expired）状态提供显式状态迁移入口；过期触发策略（TTL 配置）未在附录 I 登记，
 * 不在本层发明数值——触发接线随 API / 事件层任务按登记流程补齐（worklog T-P1-05）。
 */
class RelationRequestService(private val db: SqliteDatabase) {

    private val events = EventService(db)

    private val accounts = AccountService(db)
    private val relations = RelationService(db)

    /**
     * 发起好友申请。幂等：同键同参返回既有申请；同键异参抛
     * [RelationIdempotencyConflictException]（OCH-4001）。
     */
    fun send(
        requesterRef: String,
        recipientRef: String,
        idempotencyKey: String,
        message: String? = null,
        now: String = UtcClock.now(),
        source: Source = Source.APP,
        traceId: String = UuidV7.generate(),
    ): RelationRequest {
        require(idempotencyKey.isNotBlank()) { "幂等键不能为空（OCH-1002 语义）" }
        if (message != null && message.isBlank()) {
            throw RelationFieldException("附言为空时必须传 null（OCH-1007）")
        }
        val localServerId = AccountRef.localServerId(db)
        val requesterId = AccountRef.resolveLocal(requesterRef, localServerId, requesterRef)
        val recipientId = AccountRef.resolveLocal(recipientRef, localServerId, recipientRef)
        if (requesterId == recipientId) {
            throw RelationFieldException("不能向自己发起好友申请")
        }
        requireInteractiveAccount(requesterId, now)
        requireInteractiveAccount(recipientId, now)

        // 幂等键先判：同键同参幂等返回，同键异参 OCH-4001（不执行第二次写入）
        byIdempotencyKey(requesterId, idempotencyKey)?.let { existing ->
            val same = existing.requesterAccountId == requesterId &&
                existing.recipientAccountId == recipientId &&
                existing.message == message
            if (!same) {
                throw RelationIdempotencyConflictException(
                    "幂等键重用但请求参数不同（OCH-4001）: $idempotencyKey")
            }
            return existing
        }

        // OCH-4005：已建立关系或任一方向存在未完结申请，拒绝并保持状态互斥
        relations.relationBetween(requesterId, recipientId)?.let { relation ->
            if (relation.status == "established") {
                throw DuplicateRelationRequestException("双方已建立关系（OCH-4005）")
            }
        }
        findPendingBetween(requesterId, recipientId)?.let { pending ->
            throw DuplicateRelationRequestException(
                "同一双方存在未完结申请（OCH-4005）: ${pending.requestId}")
        }
        // 屏蔽守卫（FR-GOV-004：屏蔽阻止被屏蔽方主动行为；发起方屏蔽接收方同样拒绝）
        if (relations.isBlocked(requesterId, recipientId) || relations.isBlocked(recipientId, requesterId)) {
            throw RelationBlockedException("双方存在屏蔽，好友申请不可发起（FR-GOV-004）")
        }

        db.connection.prepareStatement(
            "INSERT INTO relation_request (request_id, requester_account_id, recipient_account_id, " +
                "status, message, idempotency_key, created_at, updated_at) VALUES (?, ?, ?, 'pending', ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, UuidV7.generate())
            statement.setString(2, requesterId)
            statement.setString(3, recipientId)
            statement.setString(4, message)
            statement.setString(5, idempotencyKey)
            statement.setString(6, now)
            statement.setString(7, now)
            statement.executeUpdate()
        }
        return byIdempotencyKey(requesterId, idempotencyKey)!!.also { created ->
            // KI-008 / D-A-188：接收方得一行申请创建事件（发起方自己发起，不需自收）
            events.append(
                connection = db.connection,
                type = EventType.RELATION_REQUEST_CREATED,
                actorAccountId = requesterId,
                source = source,
                resourceType = "relation_request",
                resourceId = created.requestId,
                recipientAccountIds = listOf(recipientId),
                traceId = traceId,
                now = now,
            )
        }
    }

    /** 接受申请（仅接收方）：pending → accepted，并建立 / 恢复双方关系。 */
    fun accept(
        requestId: String,
        byAccountId: String,
        now: String = UtcClock.now(),
        source: Source = Source.APP,
        traceId: String = UuidV7.generate(),
    ): RelationRequest {
        val request = requirePending(requestId, byAccountId, mustBeRecipient = true)
        resolve(requestId, RelationRequestStatus.ACCEPTED, now)
        relations.establish(request.requesterAccountId, request.recipientAccountId, now)
        // KI-008：接受方即动作发起者，事件通知发起方
        emitRequestResolution(
            EventType.RELATION_REQUEST_ACCEPTED, request, byAccountId, source, traceId, now,
        )
        return byId(requestId)
    }

    /** 拒绝申请（仅接收方）：pending → rejected。 */
    fun reject(
        requestId: String,
        byAccountId: String,
        now: String = UtcClock.now(),
        source: Source = Source.APP,
        traceId: String = UuidV7.generate(),
    ): RelationRequest {
        val request = requirePending(requestId, byAccountId, mustBeRecipient = true)
        resolve(requestId, RelationRequestStatus.REJECTED, now)
        emitRequestResolution(
            EventType.RELATION_REQUEST_REJECTED, request, byAccountId, source, traceId, now,
        )
        return byId(requestId)
    }

    /** 取消申请（仅发起方，接受前）：pending → cancelled（FR-CON-008）。 */
    fun cancel(
        requestId: String,
        byAccountId: String,
        now: String = UtcClock.now(),
        source: Source = Source.APP,
        traceId: String = UuidV7.generate(),
    ): RelationRequest {
        val request = requirePending(requestId, byAccountId, mustBeRecipient = false)
        resolve(requestId, RelationRequestStatus.CANCELLED, now)
        // 取消方向相反：发起方取消，事件通知接收方
        emitRequestResolution(
            EventType.RELATION_REQUEST_CANCELLED, request, byAccountId, source, traceId, now,
        )
        return byId(requestId)
    }

    /**
     * 申请状态迁移的事件发射（KI-008 / D-A-188）：接收面恒为**对方**账号
     * （接受 / 拒绝 → 发起方；取消 → 接收方），动作发起者即 [actorAccountId]。
     * 状态迁移失败时 `resolve` 已抛出并回滚，事件不落。
     */
    private fun emitRequestResolution(
        type: EventType,
        request: RelationRequest,
        actorAccountId: String,
        source: Source,
        traceId: String,
        now: String,
    ) {
        val counterpart = when (type) {
            EventType.RELATION_REQUEST_CANCELLED -> request.recipientAccountId
            else -> request.requesterAccountId
        }
        events.append(
            connection = db.connection,
            type = type,
            actorAccountId = actorAccountId,
            source = source,
            resourceType = "relation_request",
            resourceId = request.requestId,
            recipientAccountIds = listOf(counterpart),
            traceId = traceId,
            now = now,
        )
    }

    /** 标记过期（pending → expired）；触发策略（TTL）未登记配置，由调用方显式触发。 */
    fun expire(requestId: String, now: String = UtcClock.now()): RelationRequest {
        val request = byId(requestId)
        if (request.status != RelationRequestStatus.PENDING) {
            throw RelationRequestStateException("申请已完结（${request.status.wire}），不得再过期: $requestId")
        }
        resolve(requestId, RelationRequestStatus.EXPIRED, now)
        return byId(requestId)
    }

    fun byId(requestId: String): RelationRequest = findByColumn("request_id", requestId)
        ?: throw RelationRequestNotFoundException(requestId)

    /**
     * 按「**发起人 + 幂等键**」解析已提交的申请（D-A-212 / KI-016）。
     *
     * M037 之后唯一性是 `(requester_account_id, idempotency_key)` 复合唯一：幂等的正确作用域是
     * 「同一调用者的同一操作」，不是「全库同一字符串」。M016 的全局唯一曾导致 **A 用某幂等键
     * 发起申请后，B 用同一个键发起申请被 409 拒绝**（B 从未发起过任何申请）——幂等键是客户端
     * 自选的请求头，按请求体摘要派生很常见，等于两个账号互相顶掉。
     *
     * 因此本方法**必须**带发起人过滤；跨账号同键互不可见。
     */
    fun byIdempotencyKey(requesterAccountId: String, idempotencyKey: String): RelationRequest? =
        db.connection.prepareStatement(
            "SELECT request_id FROM relation_request WHERE requester_account_id = ? " +
                "AND idempotency_key = ?",
        ).use { statement ->
            statement.setString(1, requesterAccountId)
            statement.setString(2, idempotencyKey)
            statement.executeQuery().use { rs ->
                if (rs.next()) findByColumn("request_id", rs.getString(1)) else null
            }
        }

    /** 收到的申请（接收方视角，FR-CON-008）。 */
    fun listForRecipient(recipientAccountId: String, status: RelationRequestStatus? = null): List<RelationRequest> =
        listByColumn("recipient_account_id", recipientAccountId, status)

    /** 发出的申请（发起方视角）。 */
    fun listForRequester(requesterAccountId: String, status: RelationRequestStatus? = null): List<RelationRequest> =
        listByColumn("requester_account_id", requesterAccountId, status)

    /** 同一双方（无序对）的 pending 申请（OCH-4005 判定与 M016 部分唯一索引同口径）。 */
    fun findPendingBetween(accountIdA: String, accountIdB: String): RelationRequest? {
        db.connection.prepareStatement(
            "SELECT request_id FROM relation_request WHERE status = 'pending' AND (" +
                "(requester_account_id = ? AND recipient_account_id = ?) OR " +
                "(requester_account_id = ? AND recipient_account_id = ?))",
        ).use { statement ->
            statement.setString(1, accountIdA)
            statement.setString(2, accountIdB)
            statement.setString(3, accountIdB)
            statement.setString(4, accountIdA)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return byId(rs.getString(1))
            }
        }
    }

    private fun requireInteractiveAccount(accountId: String, now: String) {
        val account = try {
            accounts.byId(accountId)
        } catch (exc: openchat.core.account.AccountNotFoundException) {
            throw RelationAccountUnavailableException(
                "账号不存在于本实例（FR-CON-014：关系与申请限定本服务器实例）: $accountId")
        }
        if (account.status != AccountStatus.ACTIVE) {
            throw RelationAccountUnavailableException(
                "账号不在可交互状态（${account.status.wire}）: $accountId")
        }
    }

    private fun requirePending(requestId: String, byAccountId: String, mustBeRecipient: Boolean): RelationRequest {
        val request = byId(requestId)
        val participant = if (mustBeRecipient) request.recipientAccountId else request.requesterAccountId
        if (byAccountId != participant) {
            throw RelationPermissionException(
                "只有${if (mustBeRecipient) "接收方" else "发起方"}可以${if (mustBeRecipient) "处理" else "取消"}该申请（OCH-3001）")
        }
        if (request.status != RelationRequestStatus.PENDING) {
            throw RelationRequestStateException("申请已完结（${request.status.wire}）: $requestId")
        }
        return request
    }

    private fun resolve(requestId: String, target: RelationRequestStatus, now: String) {
        db.connection.prepareStatement(
            "UPDATE relation_request SET status = ?, resolved_at = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE request_id = ? AND status = 'pending'",
        ).use { statement ->
            statement.setString(1, target.wire)
            statement.setString(2, now)
            statement.setString(3, now)
            statement.setString(4, requestId)
            val updated = statement.executeUpdate()
            if (updated == 0) {
                // 并发守卫：pending 判定与更新之间被其他终结操作抢先
                throw RelationRequestStateException("申请状态已变化，不得重复终结: $requestId")
            }
        }
    }

    private fun findByColumn(column: String, value: String): RelationRequest? {
        require(column in LOOKUP_COLUMNS) { "未登记的申请查询列: $column" }
        db.connection.prepareStatement(
            "SELECT request_id, requester_account_id, recipient_account_id, status, message, " +
                "idempotency_key, resolved_at, created_at, updated_at, row_version " +
                "FROM relation_request WHERE $column = ?",
        ).use { statement ->
            statement.setString(1, value)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                return mapRow(rs)
            }
        }
    }

    private fun listByColumn(
        column: String,
        value: String,
        status: RelationRequestStatus?,
    ): List<RelationRequest> {
        require(column in setOf("requester_account_id", "recipient_account_id")) {
            "未登记的申请列表列: $column"
        }
        val sql = buildString {
            append("SELECT request_id, requester_account_id, recipient_account_id, status, message, ")
            append("idempotency_key, resolved_at, created_at, updated_at, row_version ")
            append("FROM relation_request WHERE $column = ?")
            if (status != null) append(" AND status = ?")
            append(" ORDER BY created_at, request_id")
        }
        return db.connection.prepareStatement(sql).use { statement ->
            statement.setString(1, value)
            if (status != null) statement.setString(2, status.wire)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<RelationRequest>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }
    }

    private fun mapRow(rs: java.sql.ResultSet): RelationRequest = RelationRequest(
        requestId = rs.getString("request_id"),
        requesterAccountId = rs.getString("requester_account_id"),
        recipientAccountId = rs.getString("recipient_account_id"),
        status = RelationRequestStatus.fromWire(rs.getString("status"))
            ?: throw IllegalStateException("申请状态超出登记枚举: ${rs.getString("status")}"),
        message = rs.getString("message"),
        idempotencyKey = rs.getString("idempotency_key"),
        resolvedAt = rs.getString("resolved_at"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    companion object {
        private val LOOKUP_COLUMNS = setOf("request_id", "idempotency_key")
    }
}
