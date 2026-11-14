package openchat.core.auth

import openchat.contracts.error.OchErrorCode

/**
 * 认证领域模型（规格 11 / FR-ACC-001 / FR-ACC-017 / T-P1-02）。
 *
 * 令牌与密码本体绝不出现在任何持久化模型中（H23）：哈希入库，明文只在签发响应中出现一次。
 */

/** password_credential 行的可查询视图：不含哈希与盐。 */
data class PasswordCredential(
    val accountId: String,
    val username: String,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

/** device_session 行的可查询视图：不含令牌哈希本体。 */
data class DeviceSession(
    val sessionId: String,
    val accountId: String,
    val deviceId: String,
    val expiresAt: String,
    val revokedAt: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
) {
    val isActive: Boolean
        get() = revokedAt == null
}

/** 签发结果：明文令牌只在本次响应出现一次，服务端只保留 SHA-256 哈希。 */
data class IssuedDeviceSession(
    val session: DeviceSession,
    val accessToken: String,
    val refreshToken: String,
)

/** 用户名或密码错误 / 令牌无法解析：不区分「用户名不存在」与「密码错误」（OCH-2001）。 */
class InvalidCredentialsException(message: String = "用户名或密码错误") :
    RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_2001
}

/** 访问令牌或会话已超过过期时间（OCH-2002）。 */
class SessionExpiredException(sessionId: String) :
    RuntimeException("会话已过期，须重新认证: $sessionId") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_2002
}

/** 会话已被单独撤销（OCH-2003，FR-ACC-017 平台可分别禁用某台设备会话）。 */
class SessionRevokedException(sessionId: String) :
    RuntimeException("设备会话已撤销: $sessionId") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_2003
}

/** 会话或凭据已停用（轮换后旧值失效 / 账号已注销；OCH-2004）。 */
class CredentialDeactivatedException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_2004
}

/** 用户名已被本实例内其他账号占用（冲突语义；OCH-4010，T-P2-09 补登 API 错误码映射）。 */
class UsernameTakenException(username: String) :
    RuntimeException("用户名已存在: $username") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4010
}
