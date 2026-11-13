package openchat.core.account

import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.sql.SQLException

/**
 * 账号在线状态领域服务（规格 11 / FR-ACC-015）。
 *
 * - online / offline / invisible 仅改变可见状态与推送行为，不删除任何业务数据；
 * - 注销中（deactivating）只反映账号真实状态：仅当 account.status = deactivating
 *   时可设置；已注销（deactivated）账号不得再上线上状态（一致性规则，登记进
 *   docs/data/schema.md）；
 * - 每次变更登记 source 与 credential_id（FR-ACC-013）。
 */
class AccountPresenceService(private val db: SqliteDatabase) {

    fun byId(accountId: String): AccountPresence {
        db.connection.prepareStatement(
            "SELECT account_id, presence_state, source, credential_id, updated_at, row_version " +
                "FROM account_presence WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw AccountNotFoundException(accountId)
                return AccountPresence(
                    accountId = rs.getString("account_id"),
                    presenceState = PresenceState.fromWire(rs.getString("presence_state"))
                        ?: throw AccountFieldException("presence_state 非法"),
                    source = rs.getString("source"),
                    credentialId = rs.getString("credential_id"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }
    }

    fun setPresence(
        accountId: String,
        state: PresenceState,
        source: String,
        credentialId: String?,
        now: String = UtcClock.now(),
    ): AccountPresence {
        if (source !in AccountService.SOURCE_ENUM) {
            throw AccountFieldException("source 取值非法（契约登记枚举）: $source")
        }
        val account = AccountService(db).byId(accountId)
        when {
            account.status == AccountStatus.DEACTIVATED ->
                throw AccountStateException("已注销账号不得设置在线状态: $accountId")
            state == PresenceState.DEACTIVATING && account.status != AccountStatus.DEACTIVATING ->
                throw AccountStateException(
                    "presence=deactivating 仅在账号进入注销流程时可用: $accountId")
            else -> {}
        }
        db.connection.prepareStatement(
            "UPDATE account_presence SET presence_state = ?, source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, state.wire)
            statement.setString(2, source)
            statement.setString(3, credentialId)
            statement.setString(4, now)
            statement.setString(5, accountId)
            statement.executeUpdate()
        }
        return byId(accountId)
    }
}
