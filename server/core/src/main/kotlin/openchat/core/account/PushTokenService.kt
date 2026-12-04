package openchat.core.account

import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import openchat.persistence.UtcClock

/**
 * 设备推送令牌领域服务（KI-011 / 规格 C26、637、1117、1937 行 / CFG-45、CFG-46）。
 *
 * 判据锚点：
 * - **令牌是通知渠道的目标，不是业务主数据**（规格 637 行）：本服务只回答「给哪个账号的哪些设备
 *   发系统通知」，不参与消息入库、事件投递、授权判定与同步游标；登记 / 撤销令牌**不改变任何
 *   业务事实**，也不发射任何业务事件（通知不是业务事实，D-A-203）；
 * - **令牌必须绑定唯一账号**（SEC-012 / SEC-015）：同一 `(provider, token)` 只允许一个账号登记
 *   （M034 唯一索引），跨账号抢用抛 [PushTokenConflictException]（OCH-4001），**绝不静默迁移归属**
 *   ——否则等于把别人的设备变成自己的通知出口；
 * - **令牌本体只写不读**（SEC-010 / SEC-018）：任何读面都不返回 `token`，对外只以 `token_id` 引用；
 *   [PushToken] 的 `toString` 也不含令牌本体；
 * - **撤销保留行、不删除**（与 M030 / M031 / M033 同口径的审计可追溯）：`revoked_at` 非空即可用性
 *   为假，行永久保留；重复撤销幂等成功（返回同一行），不报 404；
 * - **水平越权同形**：他人令牌与不存在一律抛 [PushTokenNotFoundException]（OCH-3001），
 *   不暴露资源是否存在（D-A-067 先例）。
 *
 * 写面（登记 / 撤销）由路由层在标准写管线事务内调用 [registerInWrite] / [revokeInWrite]，
 * 与 api_request 审计行同事务提交（H06）；追溯链由审计行承担，令牌表不重复存 traceId。
 */
class PushTokenService(private val db: SqliteDatabase) {

    /** 令牌登记行（**不含令牌本体**：只写不读，SEC-010 / SEC-018）。 */
    data class PushToken(
        val tokenId: String,
        val accountId: String,
        val platform: String,
        val provider: String,
        val deviceId: String?,
        val registeredAt: String,
        val revokedAt: String?,
        val rowVersion: Long,
    ) {
        override fun toString(): String =
            "PushToken(tokenId=$tokenId, accountId=$accountId, platform=$platform, " +
                "provider=$provider, revoked=${revokedAt != null})"
    }

    /** 通知投递目标（活跃令牌的最小必要信息；仅适配器内部使用，不对外暴露）。 */
    data class PushTarget(val tokenId: String, val provider: String, val platform: String, val token: String) {
        override fun toString(): String = "PushTarget(tokenId=$tokenId, provider=$provider, platform=$platform)"
    }

    /**
     * 登记一个令牌（写管线事务内调用）。
     *
     * 幂等口径（M034 唯一索引 `(provider, token)` 决定一行一令牌）：
     * - 同一账号重复登记同一 `(provider, token)` 且该行活跃 → 返回既有行，不产生新行（天然可重放）；
     * - 同一账号重新登记自己**已撤销**的同一令牌（登出后再登入的真实场景）→ **复活该行**
     *   （`revoked_at` 清空、`registered_at` 刷新、`row_version` 自增），不新增行也不报错；
     * - 同令牌已被**他人**登记 → [PushTokenConflictException]（OCH-4001），绝不静默迁移归属。
     */
    fun registerInWrite(
        connection: java.sql.Connection,
        accountId: String,
        token: String,
        platform: String,
        provider: String,
        deviceId: String?,
        source: Source,
        credentialId: String?,
        now: String = UtcClock.now(),
        tokenId: String = UuidV7.generate(),
    ): PushToken {
        requireValid(platform = platform, provider = provider, token = token, deviceId = deviceId)

        // 跨账号抢占守卫：先看 (provider, token) 当前**活跃**归属谁（M035 部分唯一索引兜底）
        val owner = ownerOf(connection, provider, token)
        if (owner != null) {
            if (owner != accountId) throw PushTokenConflictException(
                "该推送令牌已由其他账号登记（OCH-4001，不静默迁移归属）")
            // 本人已登记的活跃行：幂等 upsert 直接返回既有行
            return activeRowOf(connection, accountId, provider, token)!!
        }
        // 全局无活跃行。若本人有该令牌的**已撤销历史行**则复活它（一账号一令牌恒一行，
        // 历史由审计行与 row_version 承担，D-A-210）；他人已撤销的历史行不影响本次登记。
        val rowId = revokedRowIdOf(connection, accountId, provider, token)
        if (rowId != null) {
            connection.prepareStatement(
                "UPDATE push_token SET revoked_at = NULL, registered_at = ?, updated_at = ?, " +
                    "source = ?, credential_id = ?, row_version = row_version + 1 " +
                    "WHERE token_id = ? AND revoked_at IS NOT NULL",
            ).use { statement ->
                statement.setString(1, now)
                statement.setString(2, now)
                statement.setString(3, source.name.lowercase())
                if (credentialId == null) statement.setNull(4, java.sql.Types.VARCHAR)
                else statement.setString(4, credentialId)
                statement.setString(5, rowId)
                statement.executeUpdate()
            }
            return byId(connection, rowId)
        }

        connection.prepareStatement(
            "INSERT INTO push_token (token_id, account_id, provider, platform, token, device_id, " +
                "registered_at, revoked_at, source, credential_id, created_at, updated_at, row_version) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, 1)",
        ).use { statement ->
            statement.setString(1, tokenId)
            statement.setString(2, accountId)
            statement.setString(3, provider)
            statement.setString(4, platform)
            statement.setString(5, token)
            if (deviceId == null) statement.setNull(6, java.sql.Types.VARCHAR) else statement.setString(6, deviceId)
            statement.setString(7, now)
            statement.setString(8, source.name.lowercase())
            if (credentialId == null) statement.setNull(9, java.sql.Types.VARCHAR)
            else statement.setString(9, credentialId)
            statement.setString(10, now)
            statement.setString(11, now)
            statement.executeUpdate()
        }
        return byId(connection, tokenId)
    }

    /**
     * 撤销一个令牌（写管线事务内调用）。
     *
     * 只允许撤销**自身账号**的令牌：他人令牌与不存在同形 [PushTokenNotFoundException]（OCH-3001）。
     * 重复撤销幂等成功（返回已撤销的同一行，`revoked_at` 不被覆盖）。
     */
    fun revokeInWrite(
        connection: java.sql.Connection,
        accountId: String,
        tokenId: String,
        now: String = UtcClock.now(),
    ): PushToken {
        val row = byIdOrNull(connection, tokenId)
        if (row == null || row.accountId != accountId) {
            throw PushTokenNotFoundException("推送令牌不可访问: $tokenId")
        }
        if (row.revokedAt != null) return row // 重复撤销幂等：不覆盖原撤销时刻
        connection.prepareStatement(
            "UPDATE push_token SET revoked_at = ?, updated_at = ?, row_version = row_version + 1 " +
                "WHERE token_id = ? AND revoked_at IS NULL",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, now)
            statement.setString(3, tokenId)
            statement.executeUpdate()
        }
        return byId(connection, tokenId)
    }

    /** 读取一条令牌登记行（不含令牌本体）；不存在抛 [PushTokenNotFoundException]。 */
    fun byId(tokenId: String): PushToken = byId(db.connection, tokenId)

    fun byIdOrNull(tokenId: String): PushToken? = byIdOrNull(db.connection, tokenId)

    /** 列出调用者自身账号的全部令牌（活跃优先，按登记时间倒序；不含令牌本体）。 */
    fun listForAccount(accountId: String): List<PushToken> = listForAccount(db.connection, accountId)

    fun listForAccount(connection: java.sql.Connection, accountId: String): List<PushToken> =
        queryRows(
            connection,
            "SELECT $COLUMNS FROM push_token WHERE account_id = ? " +
                "ORDER BY (revoked_at IS NULL) DESC, registered_at DESC, token_id DESC",
            accountId,
        )

    /**
     * 通知投递目标解析：账号当前**全部活跃令牌**（`revoked_at IS NULL`）。
     *
     * 推送未配置时调用方（[openchat.server.MessagePushNotifier]）不会走到这里（零查表，D-A-088(c)）。
     * 令牌失效自愈（适配器报 Rejected 后标记撤销）由调用方在投递结果处理中回写。
     */
    fun activeTargets(accountId: String): List<PushTarget> =
        db.connection.prepareStatement(
            "SELECT token_id, provider, platform, token FROM push_token " +
                "WHERE account_id = ? AND revoked_at IS NULL ORDER BY registered_at ASC, token_id ASC",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<PushTarget>()
                while (rs.next()) {
                    out += PushTarget(
                        tokenId = rs.getString("token_id"),
                        provider = rs.getString("provider"),
                        platform = rs.getString("platform"),
                        token = rs.getString("token"),
                    )
                }
                out
            }
        }

    /**
     * 撤销账号名下**全部活跃令牌**（注销 / 封禁等「设备侧持有凭证必须全失效」的场景，D-A-208）。
     *
     * 与 [openchat.core.auth.DeviceSessionService.revokeAllForAccount] 同形同口径：
     * - **撤销保留行、不删除**（M034 撤销语义）：`revoked_at` 置位后行永久保留，可追溯；
     * - **幂等**：只命中 `revoked_at IS NULL` 的行，重复调用返回 0；
     * - **不恢复**：反向操作（解封 / 恢复备份）不自动复活通知通道，需设备重新登记（D-A-207 同口径）。
     *
     * 调用方必须在**与业务事实同一事务**内调用（注销完成 / 封禁置位同事务），不留中间态。
     */
    fun revokeAllForAccount(
        connection: java.sql.Connection,
        accountId: String,
        now: String = UtcClock.now(),
    ): Int = connection.prepareStatement(
        "UPDATE push_token SET revoked_at = ?, updated_at = ?, row_version = row_version + 1 " +
            "WHERE account_id = ? AND revoked_at IS NULL",
    ).use { statement ->
        statement.setString(1, now)
        statement.setString(2, now)
        statement.setString(3, accountId)
        statement.executeUpdate()
    }

    /** 令牌失效自愈：适配器报不可重试失败后把该令牌标记撤销（保留行可追溯）。 */
    fun markRejected(tokenId: String, now: String = UtcClock.now()): Boolean =
        db.withConnectionLock { conn ->
            conn.prepareStatement(
                "UPDATE push_token SET revoked_at = ?, updated_at = ?, row_version = row_version + 1 " +
                    "WHERE token_id = ? AND revoked_at IS NULL",
            ).use { statement ->
                statement.setString(1, now)
                statement.setString(2, now)
                statement.setString(3, tokenId)
                statement.executeUpdate() > 0
            }
        }

    // ---- 内部 ----

    /**
     * 解析 `(provider, token)` 的**当前活跃**归属账号（D-A-210）。
     *
     * M035 之后唯一索引是**部分唯一**（只约束 `revoked_at IS NULL`），同一令牌可以同时存在多条
     * **已撤销**历史行（不同账号各一条）。抢占判定只认活跃行——历史行不代表当前归属，
     * 否则「A 撤销后 B 永远无法登记同一设备令牌」的原缺陷会换个形态复发。
     */
    private fun ownerOf(connection: java.sql.Connection, provider: String, token: String): String? =
        connection.prepareStatement(
            "SELECT account_id FROM push_token WHERE provider = ? AND token = ? AND revoked_at IS NULL",
        ).use { statement ->
            statement.setString(1, provider)
            statement.setString(2, token)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString("account_id") else null }
        }

    private fun revokedRowIdOf(
        connection: java.sql.Connection,
        accountId: String,
        provider: String,
        token: String,
    ): String? = connection.prepareStatement(
        "SELECT token_id FROM push_token WHERE account_id = ? AND provider = ? AND token = ?",
    ).use { statement ->
        statement.setString(1, accountId)
        statement.setString(2, provider)
        statement.setString(3, token)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getString("token_id") else null }
    }

    private fun activeRowOf(
        connection: java.sql.Connection,
        accountId: String,
        provider: String,
        token: String,
    ): PushToken? = queryRows(
        connection,
        "SELECT $COLUMNS FROM push_token WHERE account_id = ? AND provider = ? AND token = ? " +
            "AND revoked_at IS NULL",
        accountId, provider, token,
    ).firstOrNull()

    private fun byId(connection: java.sql.Connection, tokenId: String): PushToken =
        byIdOrNull(connection, tokenId) ?: throw PushTokenNotFoundException("推送令牌不可访问: $tokenId")

    private fun byIdOrNull(connection: java.sql.Connection, tokenId: String): PushToken? =
        queryRows(connection, "SELECT $COLUMNS FROM push_token WHERE token_id = ?", tokenId).firstOrNull()

    private fun queryRows(connection: java.sql.Connection, sql: String, vararg args: String): List<PushToken> =
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rs ->
                val out = mutableListOf<PushToken>()
                while (rs.next()) {
                    out += PushToken(
                        tokenId = rs.getString("token_id"),
                        accountId = rs.getString("account_id"),
                        platform = rs.getString("platform"),
                        provider = rs.getString("provider"),
                        deviceId = rs.getString("device_id"),
                        registeredAt = rs.getString("registered_at"),
                        revokedAt = rs.getString("revoked_at"),
                        rowVersion = rs.getLong("row_version"),
                    )
                }
                out
            }
        }

    /** 字段形状守卫（契约登记值域；未登记取值 OCH-1007，不静默回落）。 */
    private fun requireValid(platform: String, provider: String, token: String, deviceId: String?) {
        if (platform !in PLATFORMS) throw AccountFieldException("platform 取值非法（契约登记枚举）: $platform")
        if (provider !in PROVIDERS) throw AccountFieldException("provider 取值非法（契约登记枚举）: $provider")
        if (token.length !in 8..4096) throw AccountFieldException("推送令牌长度非法（8—4096）")
        if (deviceId != null && deviceId.length !in 1..128) {
            throw AccountFieldException("device_id 长度非法（1—128）")
        }
    }

    companion object {
        /** 契约登记的平台枚举（push-token.schema.json#/$defs/PushTokenPlatform）。 */
        val PLATFORMS: Set<String> = setOf("android", "ios", "web")

        /** 契约登记的厂商枚举（push-token.schema.json#/$defs/PushTokenProvider）。 */
        val PROVIDERS: Set<String> = setOf("fcm", "vendor")

        private const val COLUMNS =
            "token_id, account_id, platform, provider, device_id, registered_at, revoked_at, row_version"
    }
}

/** 令牌不可访问（不存在 / 属于他人）：HTTP 层同形 OCH-3001，不暴露资源存在性（D-A-067 先例）。 */
class PushTokenNotFoundException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/** 令牌归属冲突：同一厂商令牌已被其他账号登记（或本账号已撤销后复用）。 */
class PushTokenConflictException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4001
}
