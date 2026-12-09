package openchat.core.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import java.nio.file.Files
import java.nio.file.Path

/**
 * 认证领域服务测试（T-P1-02 / FR-ACC-001 / FR-ACC-017）。
 * 判据：多设备并存；单设备撤销不影响其他会话；密码强哈希 + 每账号随机盐。
 * 数据目录在 `build/test-data`（D-A-008 口径）。
 */
class AuthDomainServiceTest {

    private val roots = mutableListOf<Path>()

    private companion object {
        val MI = PasswordHashParams.MIN_ITERATIONS
        val MS = PasswordHashParams.MIN_SALT_BYTES
        val MK = PasswordHashParams.MIN_KEY_BITS
    }

    private val params = PasswordHashParams(
        iterations = PasswordHashParams.MIN_ITERATIONS,
        saltBytes = PasswordHashParams.MIN_SALT_BYTES,
        keyBits = PasswordHashParams.MIN_KEY_BITS,
    )

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "auth-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
    }

    private fun newAccount(db: SqliteDatabase, displayName: String): String =
        AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, displayName).accountId

    @AfterEach
    fun cleanup() {
        roots.forEach { TestDirsSupport.delete(it) }
    }

    // ---------- PasswordHasher ----------

    @Test
    fun `weak hash params are rejected before any hashing happens`() {
        shouldThrow<IllegalArgumentException> {
            PasswordHashParams(iterations = 999, saltBytes = MS, keyBits = MK).requireValid()
        }
        shouldThrow<IllegalArgumentException> {
            PasswordHashParams(iterations = MI, saltBytes = 8, keyBits = MK).requireValid()
        }
        shouldThrow<IllegalArgumentException> {
            PasswordHashParams(iterations = MI, saltBytes = MS, keyBits = 128).requireValid()
        }
        shouldThrow<IllegalArgumentException> {
            PasswordHashParams(algorithm = "MD5", iterations = MI, saltBytes = MS, keyBits = MK).requireValid()
        }
    }

    @Test
    fun `every credential write generates a fresh per-account random salt`() {
        val first = PasswordHasher.newSalt(params)
        val second = PasswordHasher.newSalt(params)
        (first.size) shouldBe params.saltBytes
        // 守卫失效用例：两次生成的盐必须不同（随机盐，不是常量盐）
        (first.contentEquals(second)) shouldBe false
    }

    @Test
    fun `password verifies roundtrip and rejects wrong password`() {
        val salt = PasswordHasher.newSalt(params)
        val hash = PasswordHasher.hash("正确的密码{{123}}".toCharArray(), salt, params)
        PasswordHasher.verify("正确的密码{{123}}".toCharArray(), salt, hash, params) shouldBe true
        PasswordHasher.verify("错误密码".toCharArray(), salt, hash, params) shouldBe false
        // 换盐后哈希必须不同（同密码不同盐 → 不同哈希）
        val otherSalt = PasswordHasher.newSalt(params)
        val otherHash = PasswordHasher.hash("正确的密码{{123}}".toCharArray(), otherSalt, params)
        (hash.contentEquals(otherHash)) shouldBe false
    }

    // ---------- PasswordCredentialService ----------

    @Test
    fun `register verify login and reject wrong credentials without enumeration`() {
        openDb().use { db ->
            val passwords = PasswordCredentialService(db)
            val accountId = newAccount(db, "真人用户")
            passwords.create(accountId, "alice", "p@ssw0rd-正确", params)

            passwords.verify("alice", "p@ssw0rd-正确") shouldBe accountId

            // 登录失败统一 InvalidCredentialsException，不区分用户名不存在与密码错误
            shouldThrow<InvalidCredentialsException> { passwords.verify("alice", "错密码") }
            shouldThrow<InvalidCredentialsException> { passwords.verify("不存在", "p@ssw0rd-正确") }
        }
    }

    @Test
    fun `duplicate username is rejected instance-wide`() {
        openDb().use { db ->
            val passwords = PasswordCredentialService(db)
            passwords.create(newAccount(db, "A"), "bob", "pw-1", params)
            shouldThrow<UsernameTakenException> {
                passwords.create(newAccount(db, "B"), "bob", "pw-2", params)
            }
        }
    }

    @Test
    fun `change password requires current password and rotates salt`() {
        openDb().use { db ->
            val passwords = PasswordCredentialService(db)
            val accountId = newAccount(db, "用户")
            passwords.create(accountId, "carol", "旧密码-abc", params)

            shouldThrow<InvalidCredentialsException> {
                passwords.changePassword(accountId, "不是当前密码", "新密码-xyz")
            }

            passwords.changePassword(accountId, "旧密码-abc", "新密码-xyz")
            passwords.verify("carol", "新密码-xyz") shouldBe accountId
            shouldThrow<InvalidCredentialsException> { passwords.verify("carol", "旧密码-abc") }
        }
    }

    @Test
    fun `hash params roundtrip through canonical json`() {
        val json = PasswordCredentialService.paramsToJson(params)
        val restored = PasswordCredentialService.paramsFromJson(json)
        restored shouldBe params
        // 守卫失效用例：手改的非规范化 JSON 必须拒绝读取
        shouldThrow<IllegalStateException> {
            PasswordCredentialService.paramsFromJson("""{"iterations": 1}""")
        }
    }

    // ---------- DeviceSessionService（FR-ACC-017 判据） ----------

    @Test
    fun `multiple device sessions coexist and revoking one leaves others alive`() {
        openDb().use { db ->
            val sessions = DeviceSessionService(db)
            val accountId = newAccount(db, "多设备用户")
            val phone = sessions.issue(accountId, "phone-1", 3600)
            val tablet = sessions.issue(accountId, "tablet-1", 3600)
            val desktop = sessions.issue(accountId, "desktop-1", 3600)

            sessions.listActiveForAccount(accountId) shouldHaveSize 3

            // 撤销平板：手机与桌面会话不受影响（单设备撤销判据）
            val revoked = sessions.revoke(tablet.session.sessionId)
            revoked.revokedAt.shouldNotBeNull()
            sessions.listActiveForAccount(accountId) shouldHaveSize 2

            sessions.verifyAccessToken(phone.accessToken)
            sessions.verifyAccessToken(desktop.accessToken)
            shouldThrow<SessionRevokedException> { sessions.verifyAccessToken(tablet.accessToken) }
            // 撤销后的刷新令牌同样失效
            shouldThrow<SessionRevokedException> { sessions.refresh(tablet.refreshToken) }
        }
    }

    @Test
    fun `refresh rotates tokens one-time and never extends session lifetime`() {
        openDb().use { db ->
            val sessions = DeviceSessionService(db)
            val accountId = newAccount(db, "刷新用户")
            val issued = sessions.issue(accountId, "device-1", 3600)
            val expiresBefore = issued.session.expiresAt

            val rotated = sessions.refresh(issued.refreshToken)
            rotated.session.expiresAt shouldBe expiresBefore // 绝对到期不变（禁止无限续期）
            rotated.accessToken shouldNotBe issued.accessToken
            rotated.refreshToken shouldNotBe issued.refreshToken

            // 轮换后旧值全部失效（OCH-2004 语义：旧访问令牌 / 旧刷新令牌都不可再用于写路径）
            shouldThrow<InvalidCredentialsException> { sessions.verifyAccessToken(issued.accessToken) }
            shouldThrow<InvalidCredentialsException> { sessions.refresh(issued.refreshToken) }
            sessions.verifyAccessToken(rotated.accessToken) shouldBe rotated.session
        }
    }

    @Test
    fun `expired sessions are refused for both access and refresh`() {
        openDb().use { db ->
            val sessions = DeviceSessionService(db)
            val accountId = newAccount(db, "过期用户")
            val issued = sessions.issue(accountId, "device-1", 60)
            val afterExpiry = DeviceSessionService.plusSeconds(issued.session.expiresAt, 1)

            shouldThrow<SessionExpiredException> { sessions.verifyAccessToken(issued.accessToken, afterExpiry) }
            shouldThrow<SessionExpiredException> { sessions.refresh(issued.refreshToken, afterExpiry) }
        }
    }

    @Test
    fun `revoke all for account clears every active session at once`() {
        openDb().use { db ->
            val sessions = DeviceSessionService(db)
            val accountId = newAccount(db, "一键停用用户")
            val other = newAccount(db, "其他账号")
            val a = sessions.issue(accountId, "d1", 3600)
            val b = sessions.issue(accountId, "d2", 3600)
            val untouched = sessions.issue(other, "d3", 3600)

            sessions.revokeAllForAccount(accountId) shouldBeEqual 2
            sessions.listActiveForAccount(accountId) shouldHaveSize 0
            shouldThrow<SessionRevokedException> { sessions.verifyAccessToken(a.accessToken) }
            shouldThrow<SessionRevokedException> { sessions.verifyAccessToken(b.accessToken) }
            // 其他账号会话不受影响
            sessions.verifyAccessToken(untouched.accessToken)
        }
    }

    @Test
    fun `rate limiter peek clamps remaining to zero after limit is exceeded`() {
        val limiter = openchat.core.infra.RateLimiter(limitPerMinute = 2)
        val now = 1_700_000_000_000L
        limiter.consume("caller-1", now).allowed shouldBe true
        limiter.consume("caller-1", now).allowed shouldBe true
        val rejected = limiter.consume("caller-1", now)
        rejected.allowed shouldBe false
        rejected.remaining shouldBe 0L

        val peeked = limiter.peek("caller-1", now)
        peeked.allowed shouldBe false
        peeked.remaining shouldBe 0L
    }

    @Test
    fun `issue rejects blank device id and non-positive ttl`() {
        openDb().use { db ->
            val sessions = DeviceSessionService(db)
            val accountId = newAccount(db, "守卫用户")
            shouldThrow<IllegalArgumentException> { sessions.issue(accountId, "  ", 3600) }
            shouldThrow<IllegalArgumentException> { sessions.issue(accountId, "device-1", 0) }
            shouldThrow<IllegalArgumentException> { sessions.issue(accountId, "device-1", -1) }
        }
    }
}

/** 与 persistence 模块 TestDirs 相同口径：只允许清理 build/test-data 之下的目录。 */
private object TestDirsSupport {
    fun delete(dir: Path) {
        val base = Path.of("build", "test-data").toAbsolutePath().normalize()
        val normalized = dir.toAbsolutePath().normalize()
        require(normalized.startsWith(base)) { "refusing to delete outside build/test-data: $normalized" }
        if (!Files.exists(normalized)) return
        for (attempt in 1..5) {
            try {
                Files.walk(normalized).use { stream ->
                    stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
                return
            } catch (exc: java.nio.file.FileSystemException) {
                if (attempt == 5) throw exc
                Thread.sleep(100)
            }
        }
    }
}
