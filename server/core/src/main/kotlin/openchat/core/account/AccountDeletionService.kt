package openchat.core.account

import openchat.contracts.OpenchatJson
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 账号自助注销领域服务（FR-STS-003 / FR-STS-004 / FR-ACC-016 / CFG-29 / H15 / 13.7 /
 * T-P6-07 / D-A-112—116）。
 *
 * 判据锚点：
 * - **不强制真人二次确认**（FR-STS-003）：二次确认落成**一次性确认凭证**（[issueConfirmation]），
 *   不是人工审批，也不替 Agent 判断是否应注销；凭证明文只在签发响应中返回一次，库内只存
 *   SHA-256 摘要，绑定签发账号，过期 / 已用 / 跨账号一律拒绝（SEC-020 防凭证被盗后一键毁号）；
 * - **冷却期可撤销**（CFG-29 / AC-36）：[requestDeletion] 时账号保持 `active`，仅写入
 *   `account_deletion` 冷却行（D-A-116：「注销中」由 `account_deletion.status='cooling'`
 *   这一机器可读事实表达，不改 `account.status`——否则撤销时需回退 `deactivating→active`，
 *   与 [AccountService.setStatus] 的单调性（13.7 deactivated 终态）冲突）；[cancel] 在冷却期
 *   删除该行回到「无进行中注销」；
 * - **到期未撤销即完成**（D-A-113）：[completeDue] 幂等，[complete] 单事务执行「状态终态 +
 *   凭证 / 会话全吊销 + 按 D-A-114 清理账号自有数据 + 发射 `account.deletion_completed`」，
 *   任一步失败整体回滚，不留半注销状态；
 * - **强审计留痕**（FR-STS-004）：两表都带 source / credential_id；注销开始与完成各自发射
 *   契约既有登记的 `account.deletion_started` / `account.deletion_completed`（零新增事件类型）。
 */
class AccountDeletionService(
    private val db: SqliteDatabase,
    /** CFG-29 取值（秒）；申请时快照进注销记录，改动只影响新申请（D-A-115）。 */
    private val cooldownSeconds: Long,
    /** D-A-532：与 WebSocket 连接表共享同一失效总线，注销完成时即刻踢断活跃 WS 连接。 */
    private val agentCredentials: openchat.core.auth.AgentCredentialService =
        openchat.core.auth.AgentCredentialService(db),
) {

    private val accounts = AccountService(db)

    /**
     * 签发幂等二次确认凭证（FR-STS-004 / H15）：返回 (明文凭证, 过期时刻)。
     * 同一账号重复签发覆盖旧凭证——旧明文立即失效（单行承载，不留多份可重放凭证）。
     */
    fun issueConfirmation(
        connection: java.sql.Connection,
        accountId: String,
        source: Source,
        credentialId: String?,
        now: String,
        ttlSeconds: Long = DEFAULT_CONFIRMATION_TTL_SECONDS,
    ): IssuedConfirmation {
        val account = accounts.byId(accountId)
        if (account.status == AccountStatus.DEACTIVATED) {
            throw AccountStateException("账号已注销（终态），不得再次申请注销: $accountId")
        }
        val plaintext = randomToken()
        val tokenHash = sha256Hex(plaintext)
        val expiresAt = UtcClock.plusSeconds(now, ttlSeconds)
        connection.prepareStatement(
            "INSERT INTO account_deletion_confirmation " +
                "(account_id, token_hash, issued_at, expires_at, consumed_at, source, credential_id, " +
                "created_at, updated_at, row_version) VALUES (?, ?, ?, ?, NULL, ?, ?, ?, ?, 1) " +
                "ON CONFLICT (account_id) DO UPDATE SET token_hash = excluded.token_hash, " +
                "issued_at = excluded.issued_at, expires_at = excluded.expires_at, " +
                "consumed_at = NULL, source = excluded.source, credential_id = excluded.credential_id, " +
                "updated_at = excluded.updated_at, row_version = account_deletion_confirmation.row_version + 1",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, tokenHash)
            statement.setString(3, now)
            statement.setString(4, expiresAt)
            statement.setString(5, source.wire())
            statement.setString(6, credentialId)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.executeUpdate()
        }
        return IssuedConfirmation(confirmationToken = plaintext, expiresAt = expiresAt)
    }

    /**
     * 校验并消费确认凭证（一次性）：过期 / 已用 / 不匹配 / 不存在的账号一律同形拒绝
     * （OCH-1007 字段范围，不新增错误码），且**不暴露**是哪一种不匹配。
     */
    fun consumeConfirmation(
        connection: java.sql.Connection,
        accountId: String,
        confirmationToken: String,
        now: String,
    ) {
        val tokenHash = sha256Hex(confirmationToken)
        connection.prepareStatement(
            "SELECT token_hash, expires_at, consumed_at FROM account_deletion_confirmation " +
                "WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) {
                    throw AccountStateException("确认凭证无效或已过期（请重新签发）")
                }
                val stored = rs.getString("token_hash")
                val expiresAt = rs.getString("expires_at")
                val consumedAt = rs.getString("consumed_at")
                if (consumedAt != null || stored != tokenHash || now >= expiresAt) {
                    throw AccountStateException("确认凭证无效或已过期（请重新签发）")
                }
            }
        }
        connection.prepareStatement(
            "UPDATE account_deletion_confirmation SET consumed_at = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, now)
            statement.setString(3, accountId)
            statement.executeUpdate()
        }
    }

    /**
     * 正式申请注销：消费确认凭证 → 写入冷却行（CFG-29 快照）→ 发射 `account.deletion_started`。
     * 重复申请（冷却中）抛 [DeletionCooldownActiveException]（OCH-4002，契约既有码）。
     */
    fun requestDeletion(
        connection: java.sql.Connection,
        accountId: String,
        confirmationToken: String,
        source: Source,
        credentialId: String?,
        writeServerSeq: Long,
        traceId: String,
        now: String,
    ): AccountDeletion {
        val account = accounts.byId(accountId)
        if (account.status == AccountStatus.DEACTIVATED) {
            throw AccountStateException("账号已注销（终态），不得重复申请: $accountId")
        }
        existing(accountId)?.let { current ->
            if (current.status == DeletionStatus.COOLING) {
                throw DeletionCooldownActiveException(
                    "账号处于注销冷却期，不可重复申请（可撤销）: 剩余至 ${current.cooldownEndsAt}")
            }
            throw AccountStateException("账号已完成注销: $accountId")
        }
        consumeConfirmation(connection, accountId, confirmationToken, now)
        val endsAt = UtcClock.plusSeconds(now, cooldownSeconds)
        connection.prepareStatement(
            "INSERT INTO account_deletion (account_id, status, confirmation_token_hash, " +
                "cooldown_seconds, started_at, cooldown_ends_at, completed_at, source, credential_id, " +
                "created_at, updated_at, row_version) " +
                "VALUES (?, 'cooling', ?, ?, ?, ?, NULL, ?, ?, ?, ?, 1)",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, sha256Hex(confirmationToken))
            statement.setLong(3, cooldownSeconds)
            statement.setString(4, now)
            statement.setString(5, endsAt)
            statement.setString(6, source.wire())
            statement.setString(7, credentialId)
            statement.setString(8, now)
            statement.setString(9, now)
            statement.executeUpdate()
        }
        EventService(db).append(
            connection = connection,
            type = EventType.ACCOUNT_DELETION_STARTED,
            actorAccountId = accountId,
            source = source,
            resourceType = "account",
            resourceId = accountId,
            recipientAccountIds = listOf(accountId),
            traceId = traceId,
            serverSeq = writeServerSeq,
            payload = OpenchatJson.encodeToString(
                AccountDeletionStartedPayload.serializer(),
                AccountDeletionStartedPayload(
                    accountId = accountId,
                    startedAt = now,
                    cooldownEndsAt = endsAt,
                    cooldownSeconds = cooldownSeconds,
                    source = source.wire(),
                ),
            ),
            now = now,
        )
        return byId(accountId)
    }

    /** 读取当前注销申请；无进行中申请返回 null（读面据此给出「可申请」形态）。 */
    fun findByAccount(accountId: String): AccountDeletion? = existing(accountId)

    fun byId(accountId: String): AccountDeletion {
        val row = existing(accountId) ?: throw AccountDeletionNotFoundException(accountId)
        return row
    }

    /**
     * 撤销注销申请（冷却期内，AC-36「冷却期可撤销」）：删除冷却行回到「无进行中注销」。
     * 已完成注销不可撤销（`deactivated` 是终态，13.7）。
     */
    fun cancel(
        connection: java.sql.Connection,
        accountId: String,
        source: Source,
        credentialId: String?,
        now: String,
    ): AccountDeletion {
        val current = existing(accountId)
            ?: throw AccountDeletionNotFoundException(accountId)
        if (current.status == DeletionStatus.COMPLETED) {
            throw AccountStateException("注销已完成，不可撤销（终态）: $accountId")
        }
        connection.prepareStatement(
            "DELETE FROM account_deletion WHERE account_id = ? AND status = 'cooling'",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeUpdate()
        }
        // 撤销后确认凭证同步作废：冷却行删除即代表「无进行中注销」，旧明文不得再次生效
        connection.prepareStatement(
            "DELETE FROM account_deletion_confirmation WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeUpdate()
        }
        return current
    }

    /**
     * 冷却到期推进（D-A-113 双通道之一：后台轮次 + 读路径惰性调用），返回本轮完成数。
     * 逐账号独立事务：单个账号失败不影响其他账号（同 Webhook 逐轮隔离口径）。
     */
    fun completeDue(now: String = UtcClock.now()): Int {
        val due = mutableListOf<String>()
        db.connection.prepareStatement(
            "SELECT account_id FROM account_deletion WHERE status = 'cooling' AND cooldown_ends_at <= ? " +
                "ORDER BY cooldown_ends_at, account_id LIMIT 100",
        ).use { statement ->
            statement.setString(1, now)
            statement.executeQuery().use { rs ->
                while (rs.next()) due.add(rs.getString("account_id"))
            }
        }
        var completed = 0
        for (accountId in due) {
            // 受控存储文件在**事务提交之后**才删除：提交失败时媒体行仍在库，文件不先一步消失
            val storageKeys = mutableListOf<String>()
            val done = runCatching {
                db.transaction { connection ->
                    complete(connection, accountId, now, mediaFiles = storageKeys)
                }
            }.isSuccess
            if (done) {
                deleteMediaFiles(storageKeys)
                completed += 1
            }
        }
        return completed
    }

    /**
     * 完成注销（幂等）：`account.status` → `deactivated` 终态、凭证与会话全吊销、
     * 按 D-A-114 清理账号自有数据、发射 `account.deletion_completed`——全部同一事务。
     */
    fun complete(
        connection: java.sql.Connection,
        accountId: String,
        now: String,
        source: Source = Source.ADMIN,
        /** 受控存储待删文件键（available 媒体）；由调用方在**事务提交后**删除（见 [completeDue]）。 */
        mediaFiles: MutableList<String> = mutableListOf(),
    ): AccountDeletion {
        val current = existing(accountId)
            ?: throw AccountDeletionNotFoundException(accountId)
        if (current.status == DeletionStatus.COMPLETED) return current // 幂等

        // 1) 账号终态（AccountService 单调性保证 active → deactivating → deactivated）
        accounts.setStatus(accountId, AccountStatus.DEACTIVATING, now)
        accounts.setStatus(accountId, AccountStatus.DEACTIVATED, now)
        // 2) 在线状态对外同形于离线（不暴露「已注销」这一事实，T-P6-06 同口径）
        connection.prepareStatement(
            "UPDATE account_presence SET presence_state = 'offline', source = ?, credential_id = NULL, " +
                "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, source.wire())
            statement.setString(2, now)
            statement.setString(3, accountId)
            statement.executeUpdate()
        }
        // 3) 凭证与会话全吊销（FR-STS-004 / 13.7「注销必须吊销全部凭证与设备会话」）
        agentCredentials.revokeAllForAccount(accountId, now)
        openchat.core.auth.DeviceSessionService(db).revokeAllForAccount(accountId, now)
        // 推送令牌同口径撤销（D-A-208）：令牌是「设备侧持有凭证」，注销后通知通道不得继续活跃；
        // 撤销保留行不删除（M034 撤销语义），与恢复备份时的撤销口径一致（D-A-207）。
        PushTokenService(db).revokeAllForAccount(connection, accountId, now)
        // 4) 数据删除规则（D-A-114）：删账号自有、留他人历史与不可变事件行
        purgeOwnedData(connection, accountId, mediaFiles)
        // 5) 冷却行转终态 + 发射完成事件
        connection.prepareStatement(
            "UPDATE account_deletion SET status = 'completed', completed_at = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, now)
            statement.setString(3, accountId)
            statement.executeUpdate()
        }
        EventService(db).append(
            connection = connection,
            type = EventType.ACCOUNT_DELETION_COMPLETED,
            actorAccountId = accountId,
            source = source,
            resourceType = "account",
            resourceId = accountId,
            recipientAccountIds = listOf(accountId),
            payload = OpenchatJson.encodeToString(
                AccountDeletionCompletedPayload.serializer(),
                AccountDeletionCompletedPayload(accountId = accountId, completedAt = now),
            ),
            now = now,
        )
        return byId(accountId)
    }

    /**
     * D-A-114 的落地：删「账号自身所有、移除后不损害他人历史」的行，按外键依赖从叶到根。
     *
     * 保留：`account` 行（墓碑，他人消息 / 事件仍可解析发送方）、他人发出的消息、
     * `event` 不可变事件行、`api_request` 审计行（强审计留痕）。
     */
    private fun purgeOwnedData(
        connection: java.sql.Connection,
        accountId: String,
        mediaFiles: MutableList<String>,
    ) {
        // 动态及其派生（叶 → 根）
        exec(connection, "DELETE FROM moment_like WHERE account_id = ?", accountId)
        exec(connection, "DELETE FROM moment_comment WHERE author_account_id = ?", accountId)
        exec(
            connection,
            "DELETE FROM moment_media WHERE moment_id IN (SELECT moment_id FROM moment WHERE author_account_id = ?)",
            accountId,
        )
        exec(
            connection,
            "DELETE FROM moment_audience WHERE moment_id IN (SELECT moment_id FROM moment WHERE author_account_id = ?)",
            accountId,
        )
        exec(
            connection,
            "DELETE FROM moment_audience WHERE target_account_id = ? " +
                "AND moment_id NOT IN (SELECT moment_id FROM moment WHERE author_account_id = ?)",
            accountId, accountId,
        )
        exec(connection, "DELETE FROM moment WHERE author_account_id = ?", accountId)
        exec(connection, "DELETE FROM moment_draft WHERE owner_account_id = ?", accountId)
        // 媒体：转写任务 → 引用行 → 资产行（先收集受控存储文件键，提交后再删文件）
        collectMediaFiles(connection, accountId, mediaFiles)
        exec(
            connection,
            "DELETE FROM media_transcription WHERE media_id IN " +
                "(SELECT media_id FROM media_asset WHERE owner_account_id = ?)",
            accountId,
        )
        exec(
            connection,
            "DELETE FROM message_media_ref WHERE media_id IN " +
                "(SELECT media_id FROM media_asset WHERE owner_account_id = ?)",
            accountId,
        )
        exec(connection, "DELETE FROM media_asset WHERE owner_account_id = ?", accountId)
        // 群成员资格（群消息保留，授权随成员行消失——AC-20 同口径）
        exec(connection, "DELETE FROM group_member WHERE account_id = ?", accountId)
        // 关系与申请 / 屏蔽 / 备注
        exec(connection, "DELETE FROM relation_block WHERE blocker_account_id = ?", accountId)
        exec(connection, "DELETE FROM relation_request WHERE requester_account_id = ? OR recipient_account_id = ?", accountId, accountId)
        exec(connection, "DELETE FROM account_remark WHERE owner_account_id = ?", accountId)
        exec(connection, "DELETE FROM relation WHERE account_a_id = ? OR account_b_id = ?", accountId, accountId)
        // 资料（账号行本身保留为墓碑，D-A-114；资料不再有归属主体，随注销清理）
        exec(connection, "DELETE FROM account_profile WHERE account_id = ?", accountId)
        // 已读位置 / 订阅 / 注册与口令凭证
        exec(connection, "DELETE FROM message_read_position WHERE account_id = ?", accountId)
        exec(connection, "DELETE FROM agent_subscription WHERE account_id = ?", accountId)
        exec(connection, "DELETE FROM self_registration WHERE account_id = ?", accountId)
        exec(connection, "DELETE FROM password_credential WHERE account_id = ?", accountId)
    }

    /** 收集账号自有 available 媒体的受控存储键（`originals/<media_id>`），供提交后删文件。 */
    private fun collectMediaFiles(
        connection: java.sql.Connection,
        accountId: String,
        into: MutableList<String>,
    ) {
        connection.prepareStatement(
            "SELECT storage_key FROM media_asset WHERE owner_account_id = ? AND status = 'available'",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                while (rs.next()) into.add(rs.getString("storage_key"))
            }
        }
    }

    /**
     * 删除受控存储文件（D-A-114：媒体文件随资产行一起清理）。
     * 由 [completeDue] 在事务提交**之后**调用——提交失败时行仍在库，文件不得先一步消失。
     * 文件缺失视为已清理（幂等），任何异常不外溢（`runCatching`），因为业务事实已提交。
     */
    fun deleteMediaFiles(storageKeys: List<String>) {
        if (storageKeys.isEmpty()) return
        val mediaDir = db.dataRoot.mediaDir
        storageKeys.forEach { key ->
            runCatching { java.nio.file.Files.deleteIfExists(openchat.core.media.MediaStorageKey.resolveWithin(mediaDir, key)) }
        }
    }

    private fun exec(connection: java.sql.Connection, sql: String, vararg params: String) {
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeUpdate()
        }
    }

    private fun existing(accountId: String): AccountDeletion? =
        db.connection.prepareStatement(
            "SELECT account_id, status, cooldown_seconds, started_at, cooldown_ends_at, " +
                "completed_at, source, credential_id, updated_at, row_version " +
                "FROM account_deletion WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                AccountDeletion(
                    accountId = rs.getString("account_id"),
                    status = DeletionStatus.fromWire(rs.getString("status"))
                        ?: throw AccountFieldException("account_deletion.status 非法"),
                    cooldownSeconds = rs.getLong("cooldown_seconds"),
                    startedAt = rs.getString("started_at"),
                    cooldownEndsAt = rs.getString("cooldown_ends_at"),
                    completedAt = rs.getString("completed_at"),
                    source = rs.getString("source"),
                    credentialId = rs.getString("credential_id"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }

    companion object {
        /**
         * 确认凭证有效期：注销是高危动作，凭证只保留足够完成一次两步流程的时间。
         * CFG 字典无对应变量 → 以常量给出（与 GroupLimits 先例一致，不发明配置变量）。
         */
        const val DEFAULT_CONFIRMATION_TTL_SECONDS: Long = 900L

        private val random = SecureRandom()

        fun sha256Hex(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        fun randomToken(): String {
            val bytes = ByteArray(32)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

enum class DeletionStatus(val wire: String) {
    COOLING("cooling"),
    COMPLETED("completed"),
    ;

    companion object {
        fun fromWire(value: String): DeletionStatus? = entries.firstOrNull { it.wire == value }
    }
}

/** 注销申请行（`account_deletion`）。 */
data class AccountDeletion(
    val accountId: String,
    val status: DeletionStatus,
    val cooldownSeconds: Long,
    val startedAt: String,
    val cooldownEndsAt: String,
    val completedAt: String?,
    val source: String,
    val credentialId: String?,
    val updatedAt: String,
    val rowVersion: Long,
) {
    /** 冷却剩余秒数（已到期返回 0；只经服务端时间判定，客户端不得自述）。 */
    fun remainingSeconds(now: String): Long {
        if (status != DeletionStatus.COOLING) return 0
        val remaining = java.time.Duration.between(
            java.time.Instant.parse(now), java.time.Instant.parse(cooldownEndsAt),
        ).seconds
        return maxOf(0, remaining)
    }
}

/** 签发结果：明文凭证只在此处出现一次（库内只有摘要）。 */
data class IssuedConfirmation(val confirmationToken: String, val expiresAt: String)

/** 冷却期内重复申请（OCH-4002，契约既有登记码）。 */
class DeletionCooldownActiveException(message: String) : RuntimeException(message) {
    val errorCode = openchat.contracts.error.OchErrorCode.OCH_4002
}

/** 无进行中注销申请（对外与「不存在」同形，不暴露账号是否申请过）。 */
class AccountDeletionNotFoundException(message: String) : RuntimeException(message) {
    val errorCode = openchat.contracts.error.OchErrorCode.OCH_3001
}

@kotlinx.serialization.Serializable
data class AccountDeletionStartedPayload(
    @kotlinx.serialization.SerialName("account_id") val accountId: String,
    @kotlinx.serialization.SerialName("started_at") val startedAt: String,
    @kotlinx.serialization.SerialName("cooldown_ends_at") val cooldownEndsAt: String,
    @kotlinx.serialization.SerialName("cooldown_seconds") val cooldownSeconds: Long,
    @kotlinx.serialization.SerialName("source") val source: String,
)

@kotlinx.serialization.Serializable
data class AccountDeletionCompletedPayload(
    @kotlinx.serialization.SerialName("account_id") val accountId: String,
    @kotlinx.serialization.SerialName("completed_at") val completedAt: String,
)
