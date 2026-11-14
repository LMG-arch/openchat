package openchat.core.event

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import openchat.contracts.error.OchErrorCode
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.auth.CredentialInvalidationReason
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

/**
 * Agent WebSocket 连接登记与游标补拉测试（T-P2-07 / FG-16 / CT-16）。
 *
 * 判据锚点：
 * - 连接数限制（CFG-33）：超限拒绝新连接 OCH-5003，不踢已有连接；注销释放配额；
 * - 吊销断链（H07）：吊销 / 停用 / 轮换经失效总线立即触发对应凭证连接的关闭回调；
 * - 断线恢复不丢事件：断线期间追加的事件在重连后按游标补齐（升序、游标幂等）；
 * - 补拉上限（CFG-19）：缺省取上限；显式 limit 超上限 OCH-5005，不静默截断。
 */
class AgentWebSocketGatewayTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "ws-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        dbs.add(db)
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fingerprint', " +
                "'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, testServerId)
            statement.setString(2, t0)
            statement.setString(3, t0)
            statement.executeUpdate()
        }
        return db
    }

    @AfterEach
    fun cleanup() {
        dbs.forEach { runCatching { it.close() } }
        dbs.clear()
        roots.forEach { WsTestDirs.delete(it) }
        roots.clear()
    }

    private fun account(db: SqliteDatabase): String =
        AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号${System.nanoTime()}").accountId

    private fun issueCredential(db: SqliteDatabase, accountId: String): String =
        AgentCredentialService(db).issue(
            accountId, maxPerAccount = 5, ttlSeconds = 3_600L * 24 * 365, now = t0,
        ).credential.credentialId

    private fun appendEvent(db: SqliteDatabase, actor: String, recipient: String = actor): EventRow =
        db.transaction { connection ->
            EventService(db)
                .append(
                    connection, EventType.MESSAGE_CREATED, actor, Source.AGENT,
                    "message", UuidV7.generate(), listOf(recipient), now = t0,
                )
                .first()
        }

    private fun registry(
        db: SqliteDatabase,
        maxPerAccount: Int = 2,
    ): Pair<WsConnectionRegistry, AgentCredentialService> {
        val bus = CredentialInvalidationBus()
        val credentials = AgentCredentialService(db, bus)
        val reg = WsConnectionRegistry(maxPerAccount, bus)
        registries.add(reg)
        return reg to credentials
    }

    private val registries = Collections.synchronizedList(mutableListOf<WsConnectionRegistry>())

    @AfterEach
    fun closeRegistries() {
        registries.forEach { runCatching { it.close() } }
        registries.clear()
    }

    // ---------- 连接数限制（CFG-33） ----------

    @Test
    fun `连接数上限内可登记，超限拒绝新连接且不踢已有连接`() {
        val db = openDb()
        val accountId = account(db)
        val (registry, _) = registry(db, maxPerAccount = 2)
        registry.register(accountId, "cred-a", "conn-1") {}
        registry.register(accountId, "cred-b", "conn-2") {}
        registry.size() shouldBe 2

        val exc = shouldThrow<WsConnectionLimitException> {
            registry.register(accountId, "cred-c", "conn-3") {}
        }
        exc.errorCode shouldBe OchErrorCode.OCH_5003
        exc.limit shouldBe 2
        // 已有连接不受影响（CFG-33：拒绝新连接，不踢已有连接）
        registry.size() shouldBe 2
        registry.connectionsForAccount(accountId).map { it.connectionId } shouldContainExactlyInAnyOrder
            listOf("conn-1", "conn-2")
    }

    @Test
    fun `注销释放连接配额，其他账号配额互不影响`() {
        val db = openDb()
        val accountId = account(db)
        val otherId = account(db)
        val (registry, _) = registry(db, maxPerAccount = 1)
        registry.register(accountId, "cred-a", "conn-1") {}
        shouldThrow<WsConnectionLimitException> { registry.register(accountId, "cred-a2", "conn-2") {} }
        // 其他账号仍有独立配额
        registry.register(otherId, "cred-b", "conn-3") {}

        registry.unregister("conn-1")
        registry.register(accountId, "cred-a2", "conn-4") {}
        registry.connectionsForAccount(accountId).map { it.connectionId } shouldBe listOf("conn-4")
    }

    // ---------- 吊销断链（H07） ----------

    @Test
    fun `吊销凭证立即关闭该凭证连接，其他凭证连接不受影响`() {
        val db = openDb()
        val accountId = account(db)
        val (registry, credentials) = registry(db)
        val credA = issueCredential(db, accountId)
        val credB = issueCredential(db, accountId)

        val closedA = mutableListOf<String>()
        val closedB = mutableListOf<String>()
        registry.register(accountId, credA, "conn-a") { closedA.add(it.reason.name) }
        registry.register(accountId, credB, "conn-b") { closedB.add(it.reason.name) }

        credentials.revoke(credA, now = t0)

        // 立即关闭（同步总线）：仅被吊销凭证的连接
        closedA shouldBe listOf(CredentialInvalidationReason.REVOKED.name)
        closedB shouldBe emptyList()
        registry.connectionsForAccount(accountId).map { it.connectionId } shouldBe listOf("conn-b")
    }

    @Test
    fun `轮换与一键停用同样立即断链`() {
        val db = openDb()
        val accountId = account(db)
        val (registry, credentials) = registry(db)
        val credA = issueCredential(db, accountId)
        val credB = issueCredential(db, accountId)
        val closed = mutableListOf<Pair<String, String>>()
        registry.register(accountId, credA, "conn-a") { closed.add("conn-a" to it.reason.name) }
        registry.register(accountId, credB, "conn-b") { closed.add("conn-b" to it.reason.name) }

        credentials.rotate(credA, now = t0) // ROTATED：旧凭证连接断开
        closed shouldBe listOf("conn-a" to CredentialInvalidationReason.ROTATED.name)

        credentials.disableAllForAccount(accountId, now = t0) // DEACTIVATED：剩余连接断开
        closed.map { it.first } shouldContainExactlyInAnyOrder listOf("conn-a", "conn-b")
        registry.size() shouldBe 0
    }

    // ---------- 游标补拉（断线恢复不丢事件） ----------

    @Test
    fun `断线期间追加的事件在重连后按游标补齐且游标幂等`() {
        val db = openDb()
        val accountId = account(db)
        val pull = AgentEventPullService(EventService(db), pullMaxCount = 200)

        val first = appendEvent(db, accountId)
        // 客户端收到 first 后断线（记住游标）
        val cursorAtDisconnect = first.serverSeq
        val missed1 = appendEvent(db, accountId)
        val missed2 = appendEvent(db, accountId)

        val page = pull.pull(accountId, cursorAtDisconnect)
        page.events.map { it.eventId } shouldBe listOf(missed1.eventId, missed2.eventId)
        page.events.map { it.serverSeq } shouldBe listOf(missed1.serverSeq, missed2.serverSeq)
        page.nextCursor shouldBe missed2.serverSeq

        // 同一游标重复补拉返回同一结果（补拉按游标幂等，FG-16）
        val replay = pull.pull(accountId, cursorAtDisconnect)
        replay.events.map { it.eventId } shouldBe page.events.map { it.eventId }
    }

    @Test
    fun `补拉缺省取 CFG-19 上限，显式 limit 超上限抛 OCH-5005 不静默截断`() {
        val db = openDb()
        val accountId = account(db)
        val pull = AgentEventPullService(EventService(db), pullMaxCount = 2)
        repeat(3) { appendEvent(db, accountId) }

        // 缺省 limit = CFG-19（单页 2 条，剩余用游标继续翻页）
        val page1 = pull.pull(accountId, 0L)
        page1.events.size shouldBe 2
        val page2 = pull.pull(accountId, page1.nextCursor)
        page2.events.size shouldBe 1
        page2.nextCursor shouldBe page1.nextCursor + 1

        val exc = shouldThrow<WsPullLimitException> { pull.pull(accountId, 0L, limit = 3) }
        exc.errorCode shouldBe OchErrorCode.OCH_5005
        exc.requested shouldBe 3
        exc.max shouldBe 2
        // 上限内的显式 limit 合法
        pull.pull(accountId, 0L, limit = 2).events.size shouldBe 2
    }

    // ---------- 事件保留与推送起点 ----------

    @Test
    fun `latestSeqForAccount 给出实时推送起点，无事件账号返回 0`() {
        val db = openDb()
        val accountId = account(db)
        val events = EventService(db)
        events.latestSeqForAccount(accountId) shouldBe 0L
        val row = appendEvent(db, accountId)
        events.latestSeqForAccount(accountId) shouldBe row.serverSeq
    }

    @Test
    fun `注册表 close 解除失效总线订阅，关闭后不再触发回调`() {
        val db = openDb()
        val accountId = account(db)
        val (registry, credentials) = registry(db)
        val credA = issueCredential(db, accountId)
        val closed = mutableListOf<String>()
        registry.register(accountId, credA, "conn-a") { closed.add(it.reason.name) }

        registry.close()
        credentials.revoke(credA, now = t0)
        closed shouldBe emptyList() // 已解除订阅：不再断链（停机路径专用）
    }
}

private object WsTestDirs {
    fun delete(dir: Path) {
        val base = Path.of("build", "test-data").toAbsolutePath().normalize()
        val normalized = dir.toAbsolutePath().normalize()
        require(normalized.startsWith(base)) { "refusing to delete outside build/test-data: $normalized" }
        if (!Files.exists(normalized)) return
        for (attempt in 1..5) {
            try {
                Files.walk(normalized).use { stream ->
                    stream.sorted(java.util.Comparator.reverseOrder<Path>()).forEach { Files.deleteIfExists(it) }
                }
                return
            } catch (exc: java.io.IOException) {
                Thread.sleep(50)
            }
        }
    }
}
