package openchat.core.auth

import openchat.core.account.AccountNotFoundException
import openchat.core.account.AccountService
import openchat.core.account.AccountStatus
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.util.Base64

/**
 * 真人账号用户名密码凭据领域服务（规格 11 / FR-ACC-001 / T-P1-02）。
 *
 * - 密码只存 PBKDF2 哈希与每账号随机盐（H23；CFG-06 参数显式传入并存 hash_params）；
 * - 登录失败统一 OCH-2001 语义，不区分「用户名不存在」与「密码错误」；
 * - 改密必须先校验当前密码，随后以全新盐与新参数重写（调高强度只影响新哈希）。
 */
class PasswordCredentialService(private val db: SqliteDatabase) {

    fun create(
        accountId: String,
        username: String,
        password: String,
        params: PasswordHashParams,
        now: String = UtcClock.now(),
    ): PasswordCredential {
        require(username.isNotBlank()) { "username 不能为空（OCH-1007）" }
        require(password.isNotEmpty()) { "password 不能为空（OCH-1007）" }
        params.requireValid()
        val salt = PasswordHasher.newSalt(params)
        val hash = PasswordHasher.hash(password.toCharArray(), salt, params)
        val hashJson = paramsToJson(params)
        try {
            db.connection.prepareStatement(
                "INSERT INTO password_credential " +
                    "(account_id, username, password_hash, password_salt, hash_params, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, accountId)
                statement.setString(2, username)
                statement.setString(3, b64(hash))
                statement.setString(4, b64(salt))
                statement.setString(5, hashJson)
                statement.setString(6, now)
                statement.setString(7, now)
                statement.executeUpdate()
            }
        } catch (exc: java.sql.SQLException) {
            // 唯一索引冲突 = 用户名已被占用（服务器实例内唯一，FR-ACC-008）
            if (exc.message?.contains("UNIQUE", ignoreCase = true) == true ||
                exc.errorCode == SQLITE_CONSTRAINT_UNIQUE
            ) {
                throw UsernameTakenException(username)
            }
            throw exc
        }
        return byAccount(accountId)
    }

    /** 登录校验：成功返回账号 ID；失败一律 [InvalidCredentialsException]（OCH-2001 语义）。 */
    fun verify(username: String, password: String): String {
        val row = readCredentialsByUsername(username) ?: throw InvalidCredentialsException()
        val (hash, salt, params) = row.second
        if (!PasswordHasher.verify(password.toCharArray(), salt, hash, params)) {
            throw InvalidCredentialsException()
        }
        val accountId = row.first
        val account = AccountService(db).byId(accountId)
        if (account.status == AccountStatus.DEACTIVATED) {
            throw CredentialDeactivatedException("账号已注销，登录拒绝: $accountId")
        }
        requireAccountNotBanned(db, accountId)
        return accountId
    }

    /**
     * 改密：先校验当前密码（错误即 OCH-2001 语义），再以全新盐重写哈希。
     * [newParams] 缺省沿用原参数；传入调高强度时按 CFG-06 渐进升级规则只影响本次新哈希。
     */
    fun changePassword(
        accountId: String,
        currentPassword: String,
        newPassword: String,
        newParams: PasswordHashParams? = null,
        now: String = UtcClock.now(),
    ): PasswordCredential {
        require(newPassword.isNotEmpty()) { "password 不能为空（OCH-1007）" }
        val current = readByAccount(accountId) ?: throw AccountNotFoundException(accountId)
        val username = current.username
        val storedHash = current.hash
        val storedSalt = current.salt
        val storedParams = current.params
        val storedParamsJson = current.paramsJson
        if (!PasswordHasher.verify(currentPassword.toCharArray(), storedSalt, storedHash, storedParams)) {
            throw InvalidCredentialsException()
        }
        val params = newParams ?: paramsFromJson(storedParamsJson)
        val salt = PasswordHasher.newSalt(params)
        val hash = PasswordHasher.hash(newPassword.toCharArray(), salt, params)
        db.connection.prepareStatement(
            "UPDATE password_credential SET password_hash = ?, password_salt = ?, hash_params = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, b64(hash))
            statement.setString(2, b64(salt))
            statement.setString(3, paramsToJson(params))
            statement.setString(4, now)
            statement.setString(5, accountId)
            statement.executeUpdate()
        }
        return byAccount(accountId)
    }

    fun byAccount(accountId: String): PasswordCredential {
        val row = readByAccount(accountId) ?: throw AccountNotFoundException(accountId)
        return PasswordCredential(
            accountId = accountId,
            username = row.username,
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
            rowVersion = row.rowVersion,
        )
    }

    fun findByUsername(username: String): PasswordCredential? =
        db.connection.prepareStatement(
            "SELECT account_id, username, created_at, updated_at, row_version " +
                "FROM password_credential WHERE username = ?",
        ).use { statement ->
            statement.setString(1, username)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                PasswordCredential(
                    accountId = rs.getString("account_id"),
                    username = rs.getString("username"),
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }

    /** 内部读取（含哈希与盐）：仅供本服务校验使用，永不外传。 */
    private fun readByAccount(accountId: String): StoredRow? =
        db.connection.prepareStatement(
            "SELECT account_id, username, password_hash, password_salt, hash_params, " +
                "created_at, updated_at, row_version FROM password_credential WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                val paramsJson = rs.getString("hash_params")
                StoredRow(
                    accountId = rs.getString("account_id"),
                    username = rs.getString("username"),
                    hash = java.util.Base64.getDecoder().decode(rs.getString("password_hash")),
                    salt = java.util.Base64.getDecoder().decode(rs.getString("password_salt")),
                    params = paramsFromJson(paramsJson),
                    paramsJson = paramsJson,
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }

    private data class StoredRow(
        val accountId: String,
        val username: String,
        val hash: ByteArray,
        val salt: ByteArray,
        val params: PasswordHashParams,
        val paramsJson: String,
        val createdAt: String,
        val updatedAt: String,
        val rowVersion: Long,
    )

    /** (username, accountId) → 校验用重载：按 username 读出校验材料。 */
    private fun readCredentialsByUsername(username: String): Pair<String, Triple<ByteArray, ByteArray, PasswordHashParams>>? =
        db.connection.prepareStatement(
            "SELECT account_id, password_hash, password_salt, hash_params " +
                "FROM password_credential WHERE username = ?",
        ).use { statement ->
            statement.setString(1, username)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                val paramsJson = rs.getString("hash_params")
                Pair(
                    rs.getString("account_id"),
                    Triple(
                        java.util.Base64.getDecoder().decode(rs.getString("password_hash")),
                        java.util.Base64.getDecoder().decode(rs.getString("password_salt")),
                        paramsFromJson(paramsJson),
                    ),
                )
            }
        }

    companion object {
        private const val SQLITE_CONSTRAINT_UNIQUE = 19

        private fun b64(bytes: ByteArray): String =
            Base64.getEncoder().withoutPadding().encodeToString(bytes)

        /** 自产自销的规范化 JSON（与迁移 CHECK json_valid / object 对齐）；解析只认本格式。 */
        fun paramsToJson(params: PasswordHashParams): String =
            """{"algorithm":"${params.algorithm}","iterations":${params.iterations},""" +
                """"saltBytes":${params.saltBytes},"keyBits":${params.keyBits}}"""

        fun paramsFromJson(json: String): PasswordHashParams {
            val match = Regex(
                "\\{\n? ?\"algorithm\":\"([A-Za-z0-9-]+)\",\"iterations\":(\\d+)," +
                    "\"saltBytes\":(\\d+),\"keyBits\":(\\d+)\\}",
            ).matchEntire(json.trim()) ?: throw IllegalStateException(
                "hash_params 不是本服务写出的规范化 JSON，拒绝读取（防手改）: $json")
            return PasswordHashParams(
                algorithm = match.groupValues[1],
                iterations = match.groupValues[2].toInt(),
                saltBytes = match.groupValues[3].toInt(),
                keyBits = match.groupValues[4].toInt(),
            )
        }
    }
}
