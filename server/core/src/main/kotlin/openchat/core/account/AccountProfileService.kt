package openchat.core.account

import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.sql.SQLException

/**
 * 账号资料领域服务（规格 11：仅账号自身可改；每次变更记录 source）。
 *
 * - 每次变更 `profile_version` 单调递增（一致性判断）并刷新 `row_version`（并发控制）；
 * - `source`（app / agent / web / admin）与 `credential_id` 随每次变更登记（FR-ACC-013；
 *   CFG-34 关闭时 source 可空的要求在 API 层体现，领域层始终完整记录，审计不丢）。
 */
class AccountProfileService(private val db: SqliteDatabase) {

    private val accounts = AccountService(db)

    fun byId(accountId: String): AccountProfile {
        db.connection.prepareStatement(
            "SELECT account_id, display_name, avatar_media_id, signature, bio, profile_version, " +
                "source, credential_id, created_at, updated_at, row_version " +
                "FROM account_profile WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw AccountNotFoundException(accountId)
                return AccountProfile(
                    accountId = rs.getString("account_id"),
                    displayName = rs.getString("display_name"),
                    avatarMediaId = rs.getString("avatar_media_id"),
                    signature = rs.getString("signature"),
                    bio = rs.getString("bio"),
                    profileVersion = rs.getLong("profile_version"),
                    source = rs.getString("source"),
                    credentialId = rs.getString("credential_id"),
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }
    }

    /**
     * 更新资料（全字段替换，未提供的字段按请求语义处理由 API 层决定）。
     * [expectedRowVersion] 非空时执行乐观并发校验：不匹配即 [ProfileVersionConflictException]。
     */
    fun update(
        accountId: String,
        displayName: String? = null,
        avatarMediaId: String? = null,
        signature: String? = null,
        bio: String? = null,
        source: String,
        credentialId: String?,
        expectedRowVersion: Long? = null,
        now: String = UtcClock.now(),
    ): AccountProfile {
        if (source !in AccountService.SOURCE_ENUM) {
            throw AccountFieldException("source 取值非法（契约登记枚举）: $source")
        }
        displayName?.let { if (it.isBlank()) throw AccountFieldException("display_name 不能为空（OCH-1007）") }
        val current = byId(accountId)
        if (expectedRowVersion != null && expectedRowVersion != current.rowVersion) {
            throw ProfileVersionConflictException(
                "资料并发冲突：期望 row_version=$expectedRowVersion，实际=${current.rowVersion}")
        }
        val connection = db.connection
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            connection.prepareStatement(
                "UPDATE account_profile SET " +
                    "display_name = ?, avatar_media_id = ?, signature = ?, bio = ?, " +
                    "profile_version = profile_version + 1, source = ?, credential_id = ?, " +
                    "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
            ).use { statement ->
                statement.setString(1, displayName ?: current.displayName)
                statement.setString(2, avatarMediaId ?: current.avatarMediaId)
                statement.setString(3, signature ?: current.signature)
                statement.setString(4, bio ?: current.bio)
                statement.setString(5, source)
                statement.setString(6, credentialId)
                statement.setString(7, now)
                statement.setString(8, accountId)
                statement.executeUpdate()
            }
            connection.commit()
        } catch (exc: SQLException) {
            connection.rollback()
            throw exc
        } finally {
            connection.autoCommit = previousAutoCommit
        }
        return byId(accountId)
    }
}
