package openchat.core.auth

import openchat.persistence.SqliteDatabase

/**
 * 校验账号当前是否处于生效中的平台封禁（`governance_account_ban.lifted_at IS NULL`）。
 *
 * AC-13 / FR-GOV-005：封禁期间禁止通过密码重登、设备会话签发/刷新或 Agent 凭证签发/校验绕过，
 * 统一以已登记 `OCH-2004`（[CredentialDeactivatedException]）拒绝；管理员解封后即刻恢复。
 */
internal fun requireAccountNotBanned(db: SqliteDatabase, accountId: String) {
    val banned = db.withConnectionLock { conn ->
        conn.prepareStatement(
            "SELECT 1 FROM governance_account_ban WHERE account_id = ? AND lifted_at IS NULL LIMIT 1",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs -> rs.next() }
        }
    }
    if (banned) {
        throw CredentialDeactivatedException("账号已被封禁，认证与签发已拒绝: $accountId")
    }
}
