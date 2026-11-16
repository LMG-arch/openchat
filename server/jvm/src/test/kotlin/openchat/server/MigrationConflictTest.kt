package openchat.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.contracts.error.OchErrorCode
import openchat.core.relation.AccountRef
import openchat.core.relation.CrossServerNotSupportedException
import openchat.persistence.DataRoot
import openchat.persistence.IdentityClaimRegistry
import openchat.persistence.InstanceLease
import openchat.persistence.PersistenceException
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * T-P7-08（AC-29 / 规格 10.6 单实例边界 / 规格 807 原实例永久停用）。
 *
 * 三个机械判据各自的负向用例：
 * 1. `InstanceLease`：同一数据根的第二个实例被独占文件锁挡住（OCH-4006 / 409，D-A-216）；
 * 2. `IdentityClaimRegistry`：同一机器上同一 `server_id` 被另一数据根认领时挡住（OCH-4006 / 409，D-A-216）；
 * 3. `ServerIdentityBootstrap`：身份已退役时拒绝启动（OCH-7005：平台状态异常，**不是**冲突语义），
 *    使「原实例继续服务」不可能。冲突（4006）与身份异常（7005）两类各自断言，覆盖变宽。
 *
 * 另加 AC-29 后半的回归断言：跨服标识解析明确返回不支持（OCH-3003），不降级为本地匹配。
 */
class MigrationConflictTest {

    private val roots = mutableListOf<Path>()

    private fun base(): Path = Path.of("build", "test-data").toAbsolutePath()

    private fun newDir(label: String): Path {
        val dir = base().resolve("$label-${System.nanoTime()}")
        Files.createDirectories(dir)
        roots.add(dir)
        return dir
    }

    private fun newDataRoot(label: String): DataRoot {
        val root = DataRoot.of(newDir("data-$label"), resolvedFrom = "test")
        root.ensureStructure()
        return root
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

    private fun stamp(): String =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC).format(Instant.now())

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

    // ---------- ① 同一数据根 ----------

    @Test
    fun `a second instance on the same data root is refused with OCH-4006`() {
        val root = newDataRoot("lease")
        InstanceLease.acquire(root).use { first ->
            first.lockFile shouldBe InstanceLease.lockFileOf(root)
            val failure = shouldThrow<PersistenceException> { InstanceLease.acquire(root) }
            failure.errorCode shouldBe OchErrorCode.OCH_4006
            failure.message shouldContain "数据根已被另一个服务器实例占用"
        }
        // 释放后可再次取得（正常重启不误伤）
        InstanceLease.acquire(root).use { it.describe shouldContain "data_root=" }
    }

    @Test
    fun `different data roots do not block each other`() {
        val a = newDataRoot("lease-a")
        val b = newDataRoot("lease-b")
        InstanceLease.acquire(a).use {
            InstanceLease.acquire(b).use { it.dataRoot.path shouldBe b.path }
        }
    }

    // ---------- ② 同一 server_id（同机不同数据根） ----------

    @Test
    fun `a second claim of the same server id on this machine is refused with OCH-4006`() {
        val claimsDir = newDir("claims")
        val registry = IdentityClaimRegistry(claimsDir)
        val serverId = UuidV7.generate()
        val rootA = newDataRoot("claim-a")
        val rootB = newDataRoot("claim-b")

        registry.claim(serverId, rootA).use { first ->
            first.serverId shouldBe serverId
            first.claimFile shouldBe registry.claimFileOf(serverId)
            val failure = shouldThrow<PersistenceException> { registry.claim(serverId, rootB) }
            failure.errorCode shouldBe OchErrorCode.OCH_4006
            failure.message shouldContain "AC-29"
            failure.message shouldContain rootA.path.toString()
        }
    }

    @Test
    fun `a stale claim from a stopped process is taken over with its content preserved`() {
        val claimsDir = newDir("claims-stale")
        val registry = IdentityClaimRegistry(claimsDir)
        val serverId = UuidV7.generate()
        val rootA = newDataRoot("claim-stale-a")
        val rootB = newDataRoot("claim-stale-b")

        registry.claim(serverId, rootA).close() // 模拟进程退出，锁释放但认领内容留下
        registry.claim(serverId, rootB).use { taken ->
            taken.previous.shouldNotBeNull()
            taken.previous!! shouldContain rootA.path.toString()
            taken.dataRoot.path shouldBe rootB.path
        }
    }

    // ---------- ③ 退役身份拒绝启动 ----------

    @Test
    fun `an active identity is returned without regenerating anything`() {
        val root = newDataRoot("identity-active")
        val serverId = UuidV7.generate()
        val db = SqliteDatabase.open(root)
        try {
            seedIdentity(db, serverId)
            val identity = ServerIdentityBootstrap.ensure(db, "unused-key-path")
            identity.serverId shouldBe serverId
            identity.createdNow shouldBe false
            identity.retired shouldBe false
        } finally {
            db.close()
        }
    }

    @Test
    fun `a retired identity refuses to start with OCH-7005`() {
        val root = newDataRoot("identity-retired")
        val serverId = UuidV7.generate()
        val db = SqliteDatabase.open(root)
        try {
            seedIdentity(db, serverId)
            db.connection.prepareStatement("UPDATE server_identity SET status = 'retired' WHERE id = 1")
                .use { it.executeUpdate() }
            val failure = shouldThrow<PersistenceException> {
                ServerIdentityBootstrap.ensure(db, "unused-key-path")
            }
            failure.errorCode shouldBe OchErrorCode.OCH_7005
            failure.message shouldContain "已退役"
            failure.message shouldContain serverId
        } finally {
            db.close()
        }
    }

    // ---------- ④ AC-29 后半：跨服标识解析明确不支持 ----------

    @Test
    fun `foreign server representation is refused with OCH-3003 and never matched locally`() {
        val localServerId = UuidV7.generate()
        val accountId = UuidV7.generate()
        val foreign = "$accountId@${UuidV7.generate()}"

        val failure = shouldThrow<CrossServerNotSupportedException> {
            AccountRef.resolveLocal(foreign, localServerId)
        }
        failure.errorCode shouldBe OchErrorCode.OCH_3003
        failure.message shouldContain "跨服标识不支持"
        failure.message shouldContain "首版不提供联邦"

        // 本实例账号表示（裸 ID / 本服 server_id 组合）正常解析，不误伤
        AccountRef.resolveLocal(accountId, localServerId) shouldBe accountId
        AccountRef.resolveLocal("$accountId@$localServerId", localServerId) shouldBe accountId
    }
}
