package openchat.backup

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import openchat.persistence.DataRoot
import openchat.persistence.IdentityClaimRegistry
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * T-P7-08（规格 10.11「恢复与迁移」796 / 799 / 807 / 808—815；10.6；AC-29）。
 *
 * 覆盖保留身份迁移向导的四类判据：
 * 1. **保身份**：目标根已有不同 `server_id` 必须拒绝（不换身份、不合并，规格 808）；
 * 2. **原实例先停用**：同机以 `server_id` 认领锁判定原实例仍活跃时拒绝（规格 807）；
 * 3. **凭证三选**：保留 / 轮换 / 冻结逐条核对哈希、停用与吊销的语义边界（规格 799）；
 * 4. **退役**：恢复成功后原实例置 `retired` + 墓碑文件，再次预检报告原实例已停。
 *
 * 失败路径统一断言「预检不通过时目标数据零改动」，与 T-P7-07 恢复的判据同口径。
 */
class MigrationWizardTest {

    private val roots = mutableListOf<Path>()

    private fun base(): Path = Path.of("build", "test-data").toAbsolutePath()

    private fun newDir(label: String): Path {
        val dir = base().resolve("$label-${System.nanoTime()}")
        Files.createDirectories(dir)
        roots.add(dir)
        return dir
    }

    private fun newDataRoot(label: String): DataRoot {
        val dir = newDir("data-$label")
        return DataRoot.of(dir, resolvedFrom = "test")
    }

    @AfterEach
    fun cleanup() {
        for (dir in roots) deleteTree(dir)
        roots.clear()
    }

    private fun deleteTree(dir: Path) {
        val normalized = dir.toAbsolutePath().normalize()
        if (!normalized.startsWith(base()) || !Files.exists(normalized)) return
        Files.walk(normalized).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    // ---------- 夹具 ----------

    private fun stamp(): String =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC).format(Instant.now())

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun openDb(root: DataRoot, serverId: String? = null): SqliteDatabase {
        root.ensureStructure()
        val db = SqliteDatabase.open(root)
        seedIdentity(db, serverId ?: UuidV7.generate())
        return db
    }

    private fun seedIdentity(db: SqliteDatabase, serverId: String) {
        val at = stamp()
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'pub', 'sha256:fp', 'active', ?, ?)",
        ).use { s ->
            s.setString(1, serverId)
            s.setString(2, at)
            s.setString(3, at)
            s.executeUpdate()
        }
    }

    private fun seedAccount(db: SqliteDatabase): String {
        val accountId = UuidV7.generate()
        val at = stamp()
        db.connection.prepareStatement(
            "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, " +
                "updated_at, row_version) VALUES (?, 'human', 'active', 'human', ?, ?, 1)",
        ).use { s ->
            s.setString(1, accountId)
            s.setString(2, at)
            s.setString(3, at)
            s.executeUpdate()
        }
        return accountId
    }

    /** 播种一条凭证；返回其 `token_hash`。 */
    private fun seedCredential(db: SqliteDatabase, accountId: String, tokenHash: String, revoked: Boolean): String {
        val at = stamp()
        db.connection.prepareStatement(
            "INSERT INTO agent_credential (credential_id, account_id, permission_set, source, " +
                "token_hash, expires_at, revoked_at, created_at, updated_at, row_version) " +
                "VALUES (?, ?, '[]', 'agent', ?, NULL, ?, ?, ?, 1)",
        ).use { s ->
            s.setString(1, UuidV7.generate())
            s.setString(2, accountId)
            s.setString(3, tokenHash)
            s.setString(4, if (revoked) at else null)
            s.setString(5, at)
            s.setString(6, at)
            s.executeUpdate()
        }
        return tokenHash
    }

    private fun writeMedia(root: DataRoot, name: String, bytes: ByteArray) {
        val target = root.mediaDir.resolve("originals").resolve(name)
        Files.createDirectories(target.parent)
        Files.write(target, bytes)
    }

    /** 源实例：一个账号 + 两条活跃凭证 + 一条已吊销凭证 + 一份媒体，打成加密备份包。 */
    private class Source(
        val root: DataRoot,
        val serverId: String,
        val accountId: String,
        val packageDir: Path,
        val liveHashes: List<String>,
        val revokedHash: String,
    )

    private fun newSource(): Source {
        val root = newDataRoot("source")
        val out = newDir("out-source")
        val db = openDb(root)
        try {
            val serverId = db.connection.prepareStatement("SELECT server_id FROM server_identity WHERE id = 1")
                .use { s -> s.executeQuery().use { rs -> rs.next(); rs.getString(1) } }
            val accountId = seedAccount(db)
            val live = (1..2).map { seedCredential(db, accountId, sha256("live-$it-${System.nanoTime()}"), revoked = false) }
            val revoked = seedCredential(db, accountId, sha256("revoked-${System.nanoTime()}"), revoked = true)
            writeMedia(root, "m1", "migrate-me".toByteArray())
            val result = BackupService(db).createBackup(
                BackupOptions(
                    outputDir = out,
                    encryptionEnabled = true,
                    passphrase = "correct horse",
                    keyEnvName = "TEST_BACKUP_KEY_ENV",
                    chunkBytes = 8,
                    appVersion = "0.1.0",
                ),
            )
            return Source(root, serverId, accountId, result.packageDir, live, revoked)
        } finally {
            db.close()
        }
    }

    private data class Cred(
        val id: String,
        val tokenHash: String,
        val previousHash: String?,
        val disabledAt: String?,
        val revokedAt: String?,
    )

    private fun credentials(root: DataRoot): List<Cred> = SqliteDatabase.open(root).use { db ->
        db.connection.prepareStatement(
            "SELECT credential_id, token_hash, previous_token_hash, disabled_at, revoked_at " +
                "FROM agent_credential ORDER BY credential_id",
        ).use { s ->
            s.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(Cred(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)))
                    }
                }
            }
        }
    }

    private fun accountCount(root: DataRoot): Int = SqliteDatabase.open(root).use { db ->
        db.connection.prepareStatement("SELECT COUNT(*) FROM account").use { s ->
            s.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }

    private fun identityStatus(root: DataRoot): String = SqliteDatabase.open(root).use { db ->
        db.connection.prepareStatement("SELECT status FROM server_identity WHERE id = 1").use { s ->
            s.executeQuery().use { rs -> rs.next(); rs.getString(1) }
        }
    }

    private fun options(
        source: Source,
        target: DataRoot,
        policy: AgentCredentialPolicy,
        sourceDataRoot: Path? = source.root.path,
        claimsDir: Path? = null,
    ) = MigrationOptions(
        packageDir = source.packageDir,
        passphrase = "correct horse",
        keyEnvName = "TEST_BACKUP_KEY_ENV",
        targetDataRoot = target.path,
        sourceDataRoot = sourceDataRoot,
        backupOutputDir = newDir("out-migrate"),
        agentCredentialPolicy = policy,
        claimsDir = claimsDir,
        appVersion = "0.1.0",
    )

    // ---------- 1) 正常迁移 + 凭证保留 ----------

    @Test
    fun `retain restores accounts and media without touching any credential`() {
        val source = newSource()
        val target = newDataRoot("target")
        val result = MigrationWizard().migrate(options(source, target, AgentCredentialPolicy.RETAIN))

        result.plan.passed shouldBe true
        result.rotatedCredentials shouldBe 0
        result.frozenCredentials shouldBe 0
        result.rotatedCredentialTokens shouldHaveSize 0
        accountCount(target) shouldBe 1
        Files.isRegularFile(target.mediaDir.resolve("originals").resolve("m1")) shouldBe true

        val after = credentials(target)
        after shouldHaveSize 3
        source.liveHashes.forEach { hash -> after.map { it.tokenHash } shouldContain hash }
        val revoked = after.single { it.tokenHash == source.revokedHash }
        revoked.disabledAt.shouldBeNull()
        revoked.revokedAt.shouldNotBeNull()
        after.forEach { it.previousHash.shouldBeNull() }
    }

    // ---------- 2) 轮换 ----------

    @Test
    fun `rotate replaces every live token and keeps the old value only as previous hash`() {
        val source = newSource()
        val target = newDataRoot("target")
        val result = MigrationWizard().migrate(options(source, target, AgentCredentialPolicy.ROTATE))

        result.rotatedCredentials shouldBe 2
        result.rotatedCredentialTokens shouldHaveSize 2
        result.rotatedCredentialTokens.forEach { it shouldContain "och_agent_" }

        val after = credentials(target)
        val newHashes = after.map { it.tokenHash }
        // 旧值立即失效：不再有任何凭证以旧哈希作为当前值
        source.liveHashes.forEach { old -> newHashes shouldNotContain old }
        // 旧值只保留一步作为 previous_token_hash，用于识别「轮换后旧值失效」（OCH-2004）
        val previousHashes = after.mapNotNull { it.previousHash }
        previousHashes shouldHaveSize 2
        source.liveHashes.forEach { old -> previousHashes shouldContain old }
        // 返回的明文只在本次出现：其哈希恰为库中当前值，且明文不落盘
        val returnedHashes = result.rotatedCredentialTokens.map { sha256(it) }
        returnedHashes.sorted() shouldBe newHashes.filter { it !in listOf(source.revokedHash) }.sorted()
        // 已吊销凭证不参与轮换
        val revoked = after.single { it.tokenHash == source.revokedHash }
        revoked.previousHash.shouldBeNull()
        revoked.revokedAt.shouldNotBeNull()
    }

    // ---------- 3) 冻结 ----------

    @Test
    fun `freeze disables live tokens but never revokes or rotates them`() {
        val source = newSource()
        val target = newDataRoot("target")
        val result = MigrationWizard().migrate(options(source, target, AgentCredentialPolicy.FREEZE))

        result.frozenCredentials shouldBe 2
        result.rotatedCredentials shouldBe 0
        result.rotatedCredentialTokens shouldHaveSize 0

        val after = credentials(target)
        val live = after.filter { it.tokenHash in source.liveHashes }
        live shouldHaveSize 2
        live.forEach { cred ->
            cred.disabledAt.shouldNotBeNull()
            // 冻结 ≠ 吊销：可再启用，不写 revoked_at
            cred.revokedAt.shouldBeNull()
            cred.previousHash.shouldBeNull()
        }
        val revoked = after.single { it.tokenHash == source.revokedHash }
        revoked.disabledAt.shouldBeNull()
        revoked.revokedAt.shouldNotBeNull()
    }

    // ---------- 4) 首版只支持保身份 ----------

    @Test
    fun `a target that already holds a different server identity is refused before any data changes`() {
        val source = newSource()
        val target = newDataRoot("target")
        openDb(target).close() // 目标已有另一个身份

        val plan = MigrationWizard().plan(options(source, target, AgentCredentialPolicy.RETAIN), target)
        plan.passed shouldBe false
        plan.targetServerId shouldNotBe source.serverId
        plan.blockers.joinToString() shouldContain "target_identity"
        plan.checks.single { it.name == "target_identity" }.detail shouldContain "首版只支持保留原服务器身份"

        val failure = shouldThrow<MigrationException> {
            MigrationWizard().migrate(options(source, target, AgentCredentialPolicy.ROTATE))
        }
        failure.rolledBack shouldBe false
        failure.message shouldContain "预检未通过"
        accountCount(target) shouldBe 0
        identityStatus(target) shouldBe "active"
    }

    @Test
    fun `a target that already holds the same identity is allowed`() {
        val source = newSource()
        val target = newDataRoot("target")
        openDb(target, source.serverId).close()

        val plan = MigrationWizard().plan(options(source, target, AgentCredentialPolicy.RETAIN), target)
        plan.passed shouldBe true
        plan.existingTargetIdentity shouldBe true
        plan.targetServerId shouldBe source.serverId
    }

    // ---------- 5) 原实例必须先停用 ----------

    @Test
    fun `plan refuses while the source instance still claims its server id`() {
        val source = newSource()
        val target = newDataRoot("target")
        val claimsDir = newDir("claims")

        IdentityClaimRegistry(claimsDir).claim(source.serverId, source.root).use {
            val plan = MigrationWizard().plan(
                options(source, target, AgentCredentialPolicy.RETAIN, claimsDir = claimsDir),
                target,
            )
            plan.sourceInstanceActive shouldBe true
            plan.passed shouldBe false
            plan.blockers.joinToString() shouldContain "source_instance_stopped"
            plan.checks.single { it.name == "source_instance_stopped" }.detail shouldContain "先停用原实例"
        }

        // 认领释放后同一份预检转为通过（原实例已停）
        val after = MigrationWizard().plan(
            options(source, target, AgentCredentialPolicy.RETAIN, claimsDir = claimsDir),
            target,
        )
        after.sourceInstanceActive shouldBe false
        after.passed shouldBe true
    }

    // ---------- 6) 退役与墓碑 ----------

    @Test
    fun `successful migration retires the source and the next preflight reports it stopped`() {
        val source = newSource()
        val target = newDataRoot("target")
        val claimsDir = newDir("claims")

        val result = MigrationWizard().migrate(
            options(source, target, AgentCredentialPolicy.RETAIN, claimsDir = claimsDir),
        )
        result.retirementMarker.shouldNotBeNull()
        identityStatus(source.root) shouldBe "retired"

        val marker = result.retirementMarker!!
        marker shouldBe source.root.path.resolve("manifests").resolve("identity-retired.json")
        val content = Files.readString(marker)
        content shouldContain source.serverId
        content shouldContain "retired"
        content shouldContain "原实例必须永久停用"

        val plan = MigrationWizard().plan(
            options(source, target, AgentCredentialPolicy.RETAIN, claimsDir = claimsDir),
            target,
        )
        plan.sourceInstanceActive shouldBe false
        plan.passed shouldBe true
    }

    // ---------- 7) 其余守卫 ----------

    @Test
    fun `migration options reject zero protection copies`() {
        val source = newSource()
        val target = newDataRoot("target")
        shouldThrow<IllegalArgumentException> {
            options(source, target, AgentCredentialPolicy.RETAIN).copy(preRestoreCopies = 0)
        }.message shouldContain "CFG-55"
    }

    @Test
    fun `plan refuses a package located inside the target data root`() {
        val source = newSource()
        val target = newDataRoot("target")
        target.ensureStructure()
        val inside = target.path.resolve("pkg")
        copyTree(source.packageDir, inside)

        val plan = MigrationWizard().plan(
            MigrationOptions(
                packageDir = inside,
                passphrase = "correct horse",
                targetDataRoot = target.path,
                sourceDataRoot = source.root.path,
                backupOutputDir = newDir("out-inside"),
                agentCredentialPolicy = AgentCredentialPolicy.RETAIN,
            ),
            target,
        )
        plan.passed shouldBe false
        plan.blockers.joinToString() shouldContain "package_outside_target_root"
    }

    private fun copyTree(from: Path, to: Path) {
        Files.walk(from).use { stream ->
            stream.forEach { path ->
                val relative = from.relativize(path)
                val target = to.resolve(relative.toString())
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }
}
