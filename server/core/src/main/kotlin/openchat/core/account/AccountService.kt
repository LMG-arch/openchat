package openchat.core.account

import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.SQLException

/**
 * 账号领域服务（规格 11 / T-P1-01）：统一账号实体的创建、查询、状态与类型变更。
 *
 * H02 判据的领域层落实：
 * - 本服务（及 AccountProfileService / AccountPresenceService）没有任何以
 *   `actorType` 为条件的分支——创建资料、切换在线状态、变更状态对所有
 *   actor_type 完全一致，由 `AccountActorTypeParityTest` 用例真实断言；
 * - `actorType` 只能通过 [updateActorType] 修改，修改只影响展示字段本身。
 */
class AccountService(private val db: SqliteDatabase) {

    fun create(
        actorType: ActorType,
        registerChannel: RegisterChannel,
        displayName: String,
        source: String = "admin",
        now: String = UtcClock.now(),
        accountId: String = UuidV7.generate(),
    ): Account {
        if (displayName.isBlank()) {
            throw AccountFieldException("display_name 不能为空（OCH-1007）")
        }
        if (source !in SOURCE_ENUM) {
            throw AccountFieldException("source 取值非法（契约登记枚举）: $source")
        }
        val connection = db.connection
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            insertAccount(connection, accountId, actorType, registerChannel, now)
            // 资料行与在线状态行和账号同事务创建：账号自诞生起即有可展示身份与初始 offline 状态。
            insertProfile(connection, accountId, displayName, source, now)
            insertPresence(connection, accountId, now)
            connection.commit()
            return Account(
                accountId = accountId,
                actorType = actorType,
                status = AccountStatus.ACTIVE,
                registerChannel = registerChannel,
                createdAt = now,
                updatedAt = now,
                rowVersion = 1,
            )
        } catch (exc: SQLException) {
            connection.rollback()
            throw exc
        } finally {
            connection.autoCommit = previousAutoCommit
        }
    }

    fun byId(accountId: String): Account {
        db.connection.prepareStatement(
            "SELECT account_id, actor_type, status, register_channel, created_at, updated_at, row_version " +
                "FROM account WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw AccountNotFoundException(accountId)
                return Account(
                    accountId = rs.getString("account_id"),
                    actorType = requireActorType(rs.getString("actor_type")),
                    status = requireStatus(rs.getString("status")),
                    registerChannel = requireChannel(rs.getString("register_channel")),
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }
    }

    /**
     * 变更账号状态（active / deactivating / deactivated）。注销状态机本身
     * （冷却期 CFG-29、凭证全部吊销、数据删除）属 T-P6-07；本服务只维护状态字段
     * 的合法取值与单调性：active → deactivating → deactivated，deactivated 为终态。
     */
    fun setStatus(accountId: String, target: AccountStatus, now: String = UtcClock.now()): Account {
        val current = byId(accountId)
        if (current.status == AccountStatus.DEACTIVATED) {
            throw AccountStateException("账号已注销（终态），不得再变更状态: $accountId")
        }
        val order = listOf(AccountStatus.ACTIVE, AccountStatus.DEACTIVATING, AccountStatus.DEACTIVATED)
        if (order.indexOf(target) < order.indexOf(current.status)) {
            throw AccountStateException(
                "账号状态不得回退（${current.status.wire} -> ${target.wire}）: $accountId")
        }
        if (target == current.status) return current
        db.connection.prepareStatement(
            "UPDATE account SET status = ?, updated_at = ?, row_version = row_version + 1 " +
                "WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, target.wire)
            statement.setString(2, now)
            statement.setString(3, accountId)
            statement.executeUpdate()
        }
        return byId(accountId)
    }

    /** H02：类型可改且只影响展示。任何账号（真人或 AI）可改为任一类型，无权限分支。 */
    fun updateActorType(accountId: String, target: ActorType, now: String = UtcClock.now()): Account {
        byId(accountId) // 存在性校验
        db.connection.prepareStatement(
            "UPDATE account SET actor_type = ?, updated_at = ?, row_version = row_version + 1 " +
                "WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, target.wire)
            statement.setString(2, now)
            statement.setString(3, accountId)
            statement.executeUpdate()
        }
        return byId(accountId)
    }

    private fun insertAccount(
        connection: java.sql.Connection,
        accountId: String,
        actorType: ActorType,
        registerChannel: RegisterChannel,
        now: String,
    ) {
        connection.prepareStatement(
            "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, updated_at) " +
                "VALUES (?, ?, 'active', ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, actorType.wire)
            statement.setString(3, registerChannel.wire)
            statement.setString(4, now)
            statement.setString(5, now)
            statement.executeUpdate()
        }
    }

    private fun insertProfile(
        connection: java.sql.Connection,
        accountId: String,
        displayName: String,
        source: String,
        now: String,
    ) {
        connection.prepareStatement(
            "INSERT INTO account_profile " +
                "(account_id, display_name, profile_version, source, credential_id, created_at, updated_at) " +
                "VALUES (?, ?, 1, ?, NULL, ?, ?)",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, displayName)
            statement.setString(3, source)
            statement.setString(4, now)
            statement.setString(5, now)
            statement.executeUpdate()
        }
    }

    private fun insertPresence(connection: java.sql.Connection, accountId: String, now: String) {
        connection.prepareStatement(
            "INSERT INTO account_presence (account_id, presence_state, source, credential_id, created_at, updated_at) " +
                "VALUES (?, 'offline', 'admin', NULL, ?, ?)",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, now)
            statement.setString(3, now)
            statement.executeUpdate()
        }
    }

    companion object {
        val SOURCE_ENUM = setOf("app", "agent", "web", "admin")

        fun requireActorType(value: String): ActorType =
            ActorType.fromWire(value) ?: throw AccountFieldException("actor_type 非法: $value")

        fun requireStatus(value: String): AccountStatus =
            AccountStatus.fromWire(value) ?: throw AccountFieldException("status 非法: $value")

        fun requireChannel(value: String): RegisterChannel =
            RegisterChannel.fromWire(value) ?: throw AccountFieldException("register_channel 非法: $value")
    }
}
