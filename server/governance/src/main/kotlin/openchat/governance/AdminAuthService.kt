package openchat.governance

import openchat.core.account.AccountService
import openchat.core.account.AccountStatus
import openchat.core.auth.PasswordCredentialService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 管理员鉴权（CFG-05 `OCH_ADMIN_INITIAL_ACCOUNT` / H08 / SEC-021 / 手册 2.8）。
 *
 * 判据锚点：
 * - **管理员身份与账号凭证完全分离**（H08）：唯一入口是「CFG-05 登记的账号名 + 该账号的口令」。
 *   账号名不等于登记值一律与「账号不存在」同形拒绝（[GovernanceAdminAuthException] → OCH-2001），
 *   不区分「账号名错」与「口令错」，也不提供任何账号凭证提权路径；
 * - **零新增配置变量**（附录 I 字典封闭）：只读既有的 CFG-05；口令校验复用既有
 *   [PasswordCredentialService]（M011 强 KDF），不新建凭证表；
 * - **令牌不落库**：无状态 HMAC-SHA256（`base64url(payload).base64url(mac)`），密钥取服务器身份
 *   私钥字节（CFG-04，本体不进备份 / 不进数据目录明文），因此令牌无法被离线伪造，也不需要
 *   额外的会话表或清理任务；
 * - **TTL 常量**：900 秒（不入配置字典；启动日志打印生效值），过期须重新登录。
 */
class AdminAuthService(
    db: SqliteDatabase,
    private val adminAccountName: String,
    private val hmacKey: ByteArray,
    val tokenTtlSeconds: Long = DEFAULT_TTL_SECONDS,
) {

    private val accounts = AccountService(db)
    private val passwords = PasswordCredentialService(db)

    /**
     * 校验管理员身份并签发令牌。
     *
     * **顺序强制**：先比对账号名（不比对就查口令表会泄漏「某用户名是否存在」），再验口令。
     * 两步任一失败都返回同一种异常（OCH-2001 同形）。
     */
    fun issueToken(username: String, password: String, now: String = UtcClock.now()): Pair<String, String> {
        val configured = adminAccountName.trim()
        if (configured.isEmpty()) {
            throw GovernanceAdminAuthException("未配置管理员账号（CFG-05 OCH_ADMIN_INITIAL_ACCOUNT），管理面不可用")
        }
        if (!constantTimeEquals(configured, username.trim())) {
            throw GovernanceAdminAuthException("管理员凭据无效")
        }
        val accountId = try {
            passwords.verify(username.trim(), password)
        } catch (exc: RuntimeException) {
            // 口令错误 / 账号不存在 / 账号已注销：统一折叠为同一拒绝（不泄漏哪一种）
            throw GovernanceAdminAuthException("管理员凭据无效")
        }
        val account = accounts.byId(accountId)
        if (account.status != AccountStatus.ACTIVE) {
            throw GovernanceAdminAuthException("管理员凭据无效")
        }
        val expiresAt = Instant.parse(now).plus(Duration.ofSeconds(tokenTtlSeconds)).toString()
        val payload = "$accountId|$expiresAt"
        return encode(payload) to expiresAt
    }

    /**
     * 校验管理员令牌，返回管理员账号 ID。
     *
     * 校验项：格式 → HMAC（恒定时间）→ 过期。任一失败同形 OCH-2001，不区分原因。
     */
    fun verifyToken(token: String?, now: String = UtcClock.now()): AdminPrincipal {
        val value = normalizeBearer(token)
        if (value.isEmpty()) throw GovernanceAdminAuthException("缺少管理员凭证")
        val dot = value.indexOf('.')
        if (dot <= 0 || dot == value.lastIndex) throw GovernanceAdminAuthException("管理员凭据无效")
        val payloadB64 = value.substring(0, dot)
        val macB64 = value.substring(dot + 1)
        val expectedMac = mac(payloadB64)
        if (!constantTimeEquals(expectedMac, macB64)) {
            throw GovernanceAdminAuthException("管理员凭据无效")
        }
        val payload = try {
            String(Base64.getUrlDecoder().decode(payloadB64), Charsets.UTF_8)
        } catch (exc: IllegalArgumentException) {
            throw GovernanceAdminAuthException("管理员凭据无效")
        }
        val sep = payload.lastIndexOf('|')
        if (sep <= 0) throw GovernanceAdminAuthException("管理员凭据无效")
        val accountId = payload.substring(0, sep)
        val expiresAt = payload.substring(sep + 1)
        val expiry = try {
            Instant.parse(expiresAt)
        } catch (exc: RuntimeException) {
            throw GovernanceAdminAuthException("管理员凭据无效")
        }
        if (!expiry.isAfter(Instant.parse(now))) {
            throw GovernanceAdminAuthException("管理员凭据已过期")
        }
        return AdminPrincipal(accountId = accountId, credentialRef = "admin-token:$accountId", expiresAt = expiresAt)
    }

    /**
     * Authorization 头归一化：契约 securitySchemes 登记 `scheme: bearer`（RFC 6750 标准形态
     * `Bearer <token>`），与 [openchat.core.infra.CallerAuthResolver.normalizeBearer] 同口径；
     * 裸令牌同样接受（openchatctl / 测试既有形态）。剥离只影响解析，认证判定不变。
     */
    private fun normalizeBearer(headerValue: String?): String {
        val trimmed = headerValue?.trim().orEmpty()
        val space = trimmed.indexOf(' ')
        if (space <= 0) return trimmed
        val scheme = trimmed.substring(0, space)
        if (!scheme.equals("Bearer", ignoreCase = true)) return trimmed
        return trimmed.substring(space + 1).trim()
    }

    private fun encode(payload: String): String {
        val payloadB64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8))
        return "$payloadB64.${mac(payloadB64)}"
    }

    private fun mac(payloadB64: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal(payloadB64.toByteArray(Charsets.UTF_8)))
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    companion object {
        /** 管理员令牌有效期（秒）；不入配置字典（附录 I 无管理面 TTL 变量），启动日志打印。 */
        const val DEFAULT_TTL_SECONDS: Long = 900L
    }
}

/** 已认证的管理员主体（`accountId` 只用于绑定账号审计口径，管理能力与账号凭证无关）。 */
data class AdminPrincipal(
    val accountId: String,
    val credentialRef: String,
    val expiresAt: String,
)
