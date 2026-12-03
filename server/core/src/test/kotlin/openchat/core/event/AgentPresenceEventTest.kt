package openchat.core.event

import io.kotest.matchers.shouldBe
import openchat.contracts.event.EventType
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.auth.CredentialInvalidation
import openchat.core.auth.CredentialInvalidationReason
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Agent 在线状态事件（KI-003 清偿 / D-A-190 / D-A-191）。
 *
 * `contracts/events.yaml` 62—63 行登记了 `agent.offline` / `agent.recovered`，此前只有
 * `agent.webhook_status_changed` 有生产者，这两个从未发射（KI-003）。本类断言连接注册表
 * 是唯一在线信号源，且只按「零连接 ↔ 有连接」的真实迁移发射：
 *
 * - 0 → 正：`agent.recovered`，接收面 = 账号自身（自收先例 D-A-110）；
 * - 正 → 0：`agent.offline`，同一账号多条连接时**只在最后一条注销**才判离线；
 * - 重复登记 / 重复注销不产生第二行（在线状态不是计数流水）；
 * - **凭证吊销断链不发 `agent.offline`**（D-A-191）：凭证失效已由
 *   `account.credential_revoked` 与审计行承载，再报离线会把「被停用」误报成「网络离线」；
 * - 载荷留空（契约未声明 `payload_ref`），信封 `resource_id` = 账号 ID。
 */
class AgentPresenceEventTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val account = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0001"

    @AfterEach
    fun cleanup() {
        dbs.forEach { it.close() }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "presence-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        dbs.add(db)
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
                "'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999")
            statement.setString(2, t0)
            statement.setString(3, t0)
            statement.executeUpdate()
        }
        // 事件信封的接收账号受外键约束，先建真实账号行
        AccountService(db).create(
            actorType = ActorType.AI,
            registerChannel = RegisterChannel.AGENT,
            displayName = "在线状态测试 Agent",
            now = t0,
            accountId = account,
        )
        return db
    }

    private fun presenceEvents(db: SqliteDatabase, type: EventType) =
        EventService(db).eventsAfter(account, 0L, 100).filter { it.eventType == type.id }

    @Test
    fun `first connection emits recovered and the last disconnect emits offline`() {
        openDb().use { db ->
            val registry = WsConnectionRegistry(4, CredentialInvalidationBus(), AgentPresenceEventWriter(db))
            registry.register(account, "cred-1", "conn-1") { }
            registry.register(account, "cred-1", "conn-2") { }

            // 0 → 正 只发一次 recovered（第二条连接不重复发射）
            val recovered = presenceEvents(db, EventType.AGENT_RECOVERED)
            recovered.size shouldBe 1
            recovered.first().recipientAccountId shouldBe account
            recovered.first().actorAccountId shouldBe account
            recovered.first().resourceType shouldBe "account"
            recovered.first().resourceId shouldBe account
            (recovered.first().payload == null) shouldBe true

            // 正 → 0：第一条注销不算离线（仍有连接），最后一条才发 offline
            registry.unregister("conn-1")
            presenceEvents(db, EventType.AGENT_OFFLINE).size shouldBe 0
            registry.unregister("conn-2")
            val offline = presenceEvents(db, EventType.AGENT_OFFLINE)
            offline.size shouldBe 1
            offline.first().recipientAccountId shouldBe account
            (offline.first().payload == null) shouldBe true

            // 重复注销（连接已不存在）不产生第二行
            registry.unregister("conn-2")
            presenceEvents(db, EventType.AGENT_OFFLINE).size shouldBe 1
            registry.close()
        }
    }

    @Test
    fun `duplicate registrations and reconnection cycles stay one event per real transition`() {
        openDb().use { db ->
            val registry = WsConnectionRegistry(4, CredentialInvalidationBus(), AgentPresenceEventWriter(db))

            // 连接 → 断开 → 再连接 → 再断开：每段真实迁移恰一行
            registry.register(account, "cred-1", "conn-1") { }
            registry.unregister("conn-1")
            registry.register(account, "cred-1", "conn-2") { }
            registry.unregister("conn-2")

            presenceEvents(db, EventType.AGENT_RECOVERED).size shouldBe 2
            presenceEvents(db, EventType.AGENT_OFFLINE).size shouldBe 2

            // 事件与业务写共用同一全局序号（D-A-044）：四行事件序号严格递增且互不相同
            val seqs = EventService(db).eventsAfter(account, 0L, 100)
                .filter { it.eventType == EventType.AGENT_RECOVERED.id || it.eventType == EventType.AGENT_OFFLINE.id }
                .map { it.serverSeq }
            seqs.size shouldBe 4
            seqs shouldBe seqs.sorted()
            seqs.toSet().size shouldBe 4
            registry.close()
        }
    }

    @Test
    fun `credential invalidation disconnect does not report the agent as offline`() {
        openDb().use { db ->
            val bus = CredentialInvalidationBus()
            val registry = WsConnectionRegistry(4, bus, AgentPresenceEventWriter(db))
            var closed = 0
            registry.register(account, "cred-x", "conn-1") { closed += 1 }

            // 凭证吊销走失效总线：连接被断开，但这是凭证事实而非在线状态事实（D-A-191）
            bus.publish(
                CredentialInvalidation(
                    credentialId = "cred-x",
                    accountId = account,
                    reason = CredentialInvalidationReason.REVOKED,
                    occurredAt = UtcClock.now(),
                ),
            )
            closed shouldBe 1
            presenceEvents(db, EventType.AGENT_OFFLINE).size shouldBe 0
            // 恢复事件仍在（首次连接），不因吊销被追加
            presenceEvents(db, EventType.AGENT_RECOVERED).size shouldBe 1

            // D-A-527: 吊销断链虽不发 offline（D-A-191），但必须清理 onlineAccounts，
            // 否则后续使用新凭证重连（0 → 正）将永久丢失 agent.recovered 事件。
            registry.register(account, "cred-new", "conn-2") { }
            presenceEvents(db, EventType.AGENT_RECOVERED).size shouldBe 2
            presenceEvents(db, EventType.AGENT_OFFLINE).size shouldBe 0
            registry.close()
        }
    }

    @Test
    fun `registry without a presence listener keeps legacy behaviour unchanged`() {
        openDb().use { db ->
            // 缺省 null：既有装配（含全部既有测试）零行为变化，不落任何事件
            val registry = WsConnectionRegistry(4, CredentialInvalidationBus())
            registry.register(account, "cred-1", "conn-1") { }
            registry.unregister("conn-1")
            EventService(db).eventsAfter(account, 0L, 100).size shouldBe 0
            registry.close()
        }
    }
}
