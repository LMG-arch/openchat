package openchat.core.event

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Agent 订阅领域测试（T-P2-05 / 附录 F AgentSubscription）。
 *
 * 判据：订阅绑定账号（附录 F）；channel 只允许登记通道（webhook / websocket）；
 * event_types 必须全部是登记事件 id（CK-04，过滤清单只收窄投递面，不改变可发射集合）；
 * 状态 active / paused / removed，removed 是终态不可复活（D-A-045，配置变更走重新创建、
 * 可审计）。
 */
class AgentSubscriptionServiceTest {

    private val roots = mutableListOf<Path>()
    private val t0 = "2026-11-14T09:30:00.000Z"

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "subscription-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { SubscriptionTestDirs.delete(it) }
    }

    private fun account(db: SqliteDatabase): String =
        AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号${System.nanoTime()}").accountId

    @Test
    fun `create persists subscription bound to account with registered channel and types`() {
        openDb().use { db ->
            val accountId = account(db)
            val subscriptions = AgentSubscriptionService(db)
            val row = subscriptions.create(
                accountId, "webhook", "{\"url\":\"https://example.test/hook\"}",
                listOf("message.created", "message.recalled"), now = t0,
            )
            row.accountId shouldBeEqual accountId
            row.channel shouldBeEqual "webhook"
            row.status shouldBeEqual "active"
            row.version shouldBeEqual 1L
            row.rowVersion shouldBeEqual 0L
            row.createdAt shouldBeEqual t0
            row.eventTypes shouldContainExactlyInAnyOrder listOf("message.created", "message.recalled")
            // 过滤清单为 null / 空数组 = 全部登记类型（存储 NULL，读取同为 null）
            val unfiltered = subscriptions.create(accountId, "websocket", "{\"mode\":\"cursor\"}", null, now = t0)
            unfiltered.eventTypes.shouldBeNull()
            val emptyFilter = subscriptions.create(accountId, "websocket", "{}", emptyList(), now = t0)
            emptyFilter.eventTypes.shouldBeNull()
            // 同一账号可有多份订阅（附录 F：订阅绑定账号，账号可有多份凭证同口径）
            subscriptions.activeFor(accountId, "websocket") shouldHaveSize 2
        }
    }

    @Test
    fun `create rejects unregistered channel, bad version and unregistered event types`() {
        openDb().use { db ->
            val accountId = account(db)
            val subscriptions = AgentSubscriptionService(db)
            // 通道枚举封闭（首版登记 webhook / websocket，sms 未登记）
            shouldThrow<IllegalArgumentException> {
                subscriptions.create(accountId, "sms", "{}", null, now = t0)
            }
            shouldThrow<IllegalArgumentException> {
                subscriptions.create(accountId, "webhook", "{}", null, version = 0, now = t0)
            }
            // CK-04：event_types 只允许登记事件 id（events.yaml 封闭清单）；
            // 订阅输入面拒绝（OCH-1007），发射面守卫另有 UnregisteredEventTypeException
            shouldThrow<SubscriptionEventTypeInvalidException> {
                subscriptions.create(
                    accountId, "webhook", "{\"url\":\"https://example.test/hook\"}",
                    listOf("message.created", "message.not_registered"), now = t0,
                )
            }
            // 目标配置必须是 JSON 对象（DB CHECK json_valid + object）
            shouldThrow<Exception> {
                subscriptions.create(accountId, "webhook", "[1,2]", null, now = t0)
            }
            // D-A-050（T-P2-09 创建侧补齐）：webhook 目标 url 必填且必须 https（OCH-1007）
            shouldThrow<WebhookTargetInvalidException> {
                subscriptions.create(accountId, "webhook", "{}", null, now = t0)
            }
            shouldThrow<WebhookTargetInvalidException> {
                subscriptions.create(accountId, "webhook", "{\"url\":\"http://example.test/hook\"}", null, now = t0)
            }
            shouldThrow<WebhookTargetInvalidException> {
                subscriptions.create(accountId, "webhook", "{\"url\":\"https:/broken\"}", null, now = t0)
            }
            // 非 webhook 通道不受 url 约束（websocket 连接驱动直读事件表，D-A-054）
            subscriptions.create(accountId, "websocket", "{}", null, now = t0)
        }
    }

    @Test
    fun `forAccount returns all own subscriptions in creation order regardless of status`() {
        openDb().use { db ->
            val accountId = account(db)
            val otherId = account(db)
            val subscriptions = AgentSubscriptionService(db)
            val first = subscriptions.create(accountId, "webhook", "{\"url\":\"https://a.test/1\"}", null, now = t0)
            val second = subscriptions.create(
                accountId, "websocket", "{}", null, now = "2026-11-14T09:30:01.000Z",
            )
            subscriptions.create(otherId, "webhook", "{\"url\":\"https://a.test/other\"}", null, now = t0)
            // 暂停与移除的订阅仍在查询面（管理查询按创建时间升序全量返回）
            subscriptions.setStatus(second.subscriptionId, "paused", now = t0)
            subscriptions.setStatus(first.subscriptionId, "removed", now = t0)

            val rows = subscriptions.forAccount(accountId)
            rows.map { it.subscriptionId } shouldBeEqual listOf(first.subscriptionId, second.subscriptionId)
            rows.map { it.status } shouldBeEqual listOf("removed", "paused")
            // 服务端过滤：他人订阅不出现（手册 2.13 查询面）
            (rows.all { it.accountId == accountId }) shouldBe true
        }
    }

    @Test
    fun `status transitions are active-paused roundtrip and removed is terminal`() {
        openDb().use { db ->
            val accountId = account(db)
            val subscriptions = AgentSubscriptionService(db)
            val row = subscriptions.create(accountId, "webhook", "{\"url\":\"https://example.test/hook\"}", null, now = t0)
            val paused = subscriptions.setStatus(row.subscriptionId, "paused", now = t0)
            paused.status shouldBeEqual "paused"
            paused.rowVersion shouldBeEqual 1L
            subscriptions.activeFor(accountId, "webhook") shouldHaveSize 0
            val resumed = subscriptions.setStatus(row.subscriptionId, "active", now = t0)
            resumed.status shouldBeEqual "active"
            resumed.rowVersion shouldBeEqual 2L
            subscriptions.activeFor(accountId, "webhook") shouldHaveSize 1
            // removed 是终态：移除后任何状态变更被拒绝（D-A-045，重新创建走新订阅）
            subscriptions.setStatus(row.subscriptionId, "removed", now = t0)
            shouldThrow<SubscriptionRemovedException> {
                subscriptions.setStatus(row.subscriptionId, "active", now = t0)
            }
            // removed 订阅不进投递面
            subscriptions.activeFor(accountId, "webhook") shouldHaveSize 0
            // 状态枚举封闭
            shouldThrow<IllegalArgumentException> {
                subscriptions.setStatus(row.subscriptionId, "archived", now = t0)
            }
            shouldThrow<SubscriptionNotFoundException> {
                subscriptions.byId("01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e")
            }
        }
    }
}

/** 与 persistence / relation 测试相同口径：只允许清理 build/test-data 之下的目录。 */
private object SubscriptionTestDirs {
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
