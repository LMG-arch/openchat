package openchat.core.event

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 跨通道去重与同时启用策略测试（T-P2-08 / H20 / AC-18 域层判据 / D-A-051、054）。
 *
 * 验收判据（计划书 T-P2-08：同一事件双通道不产生重复业务副作用）：
 * - 同时启用：Webhook 订阅 + WebSocket 连接消费同一 event 表行（同一事件 ID、类型、
 *   版本）；重复补拉同游标同结果（幂等），重复 dispatch 不产生新投递行；
 * - 通道消费机制（D-A-054）：投递行只服务 Webhook 通道，WS 连接驱动直读 event 表，
 *   websocket 订阅不产生永久 pending 死行；
 * - 同源豁免（D-A-051）：Webhook 转入死信 / 手工补投同事务发射 agent.webhook_status_changed，
 *   该事件不 fanout 到 Webhook 订阅（自指死信循环不可达），WS 通道（eventsAfter）可达；
 * - 死信冻结：dead 行不再是候选，状态事件不重复发射。
 */
class CrossChannelDeliveryPolicyTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val callbackUrl = "https://agent.example/callback"

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "crosschan-${System.nanoTime()}").toAbsolutePath()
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
        roots.forEach { CrossChanTestDirs.delete(it) }
        roots.clear()
    }

    private fun account(db: SqliteDatabase): String =
        AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号${System.nanoTime()}").accountId

    private fun issueCredential(db: SqliteDatabase, accountId: String) =
        AgentCredentialService(db).issue(
            accountId, maxPerAccount = 5, ttlSeconds = 3_600L * 24 * 365, now = t0,
        )

    private fun webhookSubscription(db: SqliteDatabase, accountId: String, url: String = callbackUrl): String =
        AgentSubscriptionService(db)
            .create(accountId, "webhook", """{"url": "$url"}""", null, now = t0)
            .subscriptionId

    private fun appendEvent(db: SqliteDatabase, actor: String, recipient: String = actor): EventRow =
        db.transaction { connection ->
            EventService(db)
                .append(
                    connection, EventType.MESSAGE_CREATED, actor, Source.AGENT,
                    "message", UuidV7.generate(), listOf(recipient), now = t0,
                )
                .first()
        }

    private fun service(
        db: SqliteDatabase,
        transport: WebhookTransport,
        maxAttempts: Int = 2,
    ): WebhookDeliveryService = WebhookDeliveryService(
        db = db,
        transport = transport,
        signer = WebhookEnvelopeSigner { seconds, _ -> "t=$seconds,v1=AAAA" },
        backoffBaseSeconds = 1L,
        maxAttempts = maxAttempts,
    )

    /** 状态事件 = eventsAfter 中 agent.webhook_status_changed 行（WS 通道消费路径读取）。 */
    private fun statusEvents(db: SqliteDatabase, accountId: String): List<EventRow> =
        EventService(db).eventsAfter(accountId, 0L, 1_000)
            .filter { it.eventType == EventType.AGENT_WEBHOOK_STATUS_CHANGED.id }

    // ---------- 同时启用：双通道同一事件（H20） ----------

    @Test
    fun `同时启用双通道消费同一事件行，重复补拉与重复 dispatch 不产生重复副作用`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        val subscriptionId = webhookSubscription(db, accountId)
        val events = EventService(db)

        val event = appendEvent(db, accountId)
        // Webhook 通道：恰一行投递行（订阅驱动）
        events.deliveriesFor(event.eventId).map { it.subscriptionId } shouldBe listOf(subscriptionId)
        // WebSocket 通道：连接驱动直读 event 表，同一事件 ID / 类型 / 版本（H20）
        val wsView = events.eventsAfter(accountId, 0L, 100)
        wsView.map { it.eventId } shouldBe listOf(event.eventId)
        wsView.single().eventType shouldBe event.eventType
        wsView.single().eventVersion shouldBe event.eventVersion

        // 重复补拉同游标同结果（FG-16 幂等）：不产生新行、不产生新投递行
        events.eventsAfter(accountId, 0L, 100).map { it.eventId } shouldBe listOf(event.eventId)
        events.deliveriesFor(event.eventId) shouldHaveSize 1

        // 重复 dispatch：投递行按 (event, subscription) 主键去重，不新增副作用行
        val delivery = WebhookDeliveryService(
            db, { _, _ -> WebhookTransportResult(true) },
            WebhookEnvelopeSigner { s, _ -> "t=$s,v1=OK" }, backoffBaseSeconds = 1L,
        )
        delivery.dispatchDue(now = t0)
        delivery.dispatchDue(now = t0)
        events.deliveriesFor(event.eventId).single().status shouldBe "confirmed"
    }

    @Test
    fun `websocket 订阅不产生投递行（连接驱动消费，无永久 pending 死行）`() {
        val db = openDb()
        val accountId = account(db)
        val events = EventService(db)
        // websocket 订阅登记（CK-04 两通道），全类型清单
        AgentSubscriptionService(db).create(
            accountId, "websocket", """{"mode":"cursor"}""", null, now = t0,
        )
        val event = appendEvent(db, accountId)
        // 投递行面为空（T-P2-08 D-A-054），事件仍落 event 表（WS 通道可达）
        events.deliveriesFor(event.eventId) shouldBe emptyList()
        events.eventsAfter(accountId, 0L, 100).map { it.eventId } shouldBe listOf(event.eventId)
    }

    // ---------- 同源豁免：Webhook 状态事件（D-A-051 接线） ----------

    @Test
    fun `转入死信同事务发射 webhook 状态事件且不 fanout 到 Webhook 订阅`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        val subscriptionId = webhookSubscription(db, accountId)
        val events = EventService(db)

        appendEvent(db, accountId) // 业务事件 → 投递失败
        val delivery = service(db, { _, _ -> WebhookTransportResult(false, "connection refused") }, maxAttempts = 2)
        delivery.dispatchDue(now = t0) // 第 1 次失败 → retrying
        delivery.dispatchDue(now = UtcClock.plusSeconds(t0, 600)) // 第 2 次失败 → dead

        // 状态事件已发射（WS 通道可达），载荷登记转换事实
        val status = statusEvents(db, accountId)
        status shouldHaveSize 1
        status.single().resourceType shouldBe "agent_subscription"
        val payload = Json.parseToJsonElement(status.single().payload!!).jsonObject
        payload["delivery_state"]!!.jsonPrimitive.content shouldBe "dead"
        payload["subscription_id"]!!.jsonPrimitive.content shouldBe subscriptionId

        // 同源豁免：状态事件在 Webhook 订阅上无投递行（自指死信循环不可达，D-A-051）
        events.deliveriesFor(status.single().eventId) shouldBe emptyList()
        // 原投递行冻结在 dead，下一轮 dispatch 不再处理（dead 不是候选）
        val deliveredEventId = payload["delivered_event_id"]!!.jsonPrimitive.content
        events.delivery(deliveredEventId, subscriptionId)!!.status shouldBe "dead"
        delivery.dispatchDue(now = UtcClock.plusSeconds(t0, 1_200))
        statusEvents(db, accountId) shouldHaveSize 1 // 死信冻结：状态事件不重复发射
    }

    @Test
    fun `手工补投发射 requeued 状态事件，补投成功后状态事件仍不进 Webhook 投递面`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        val subscriptionId = webhookSubscription(db, accountId)
        val events = EventService(db)

        val event = appendEvent(db, accountId)
        val failing = service(db, { _, _ -> WebhookTransportResult(false, "boom") }, maxAttempts = 1)
        failing.dispatchDue(now = t0) // 直接死信
        failing.requeue(event.eventId, subscriptionId, now = UtcClock.plusSeconds(t0, 60))

        // dead 与 requeued 是两次独立转换，各发射一次（按 server_seq 升序；确认转换不发射，
        // D-A-055 最小发射面）；两次状态事件均同源豁免
        var status = statusEvents(db, accountId)
        status.map {
            Json.parseToJsonElement(it.payload!!).jsonObject["delivery_state"]!!.jsonPrimitive.content
        } shouldBe listOf("dead", "requeued")
        status.forEach { events.deliveriesFor(it.eventId) shouldBe emptyList() }
        Json.parseToJsonElement(status.last().payload!!).jsonObject["subscription_id"]!!
            .jsonPrimitive.content shouldBe subscriptionId

        // 补投成功：原事件 confirmed，状态事件不新增（确认转换不在发射面，D-A-055）
        val succeeding = service(db, { _, _ -> WebhookTransportResult(true) }, maxAttempts = 2)
        succeeding.dispatchDue(now = UtcClock.plusSeconds(t0, 120))
        events.delivery(event.eventId, subscriptionId)!!.status shouldBe "confirmed"
        status = statusEvents(db, accountId)
        status shouldHaveSize 2
    }

    @Test
    fun `过滤清单包含状态事件的订阅同样被同源豁免，豁免不收窄普通事件投递面`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        val events = EventService(db)
        // 订阅 A：显式订阅 agent.webhook_status_changed（过滤命中也不豁免失效，D-A-051）
        val filteredSubscription = AgentSubscriptionService(db).create(
            accountId, "webhook", """{"url": "$callbackUrl"}""",
            listOf(EventType.AGENT_WEBHOOK_STATUS_CHANGED.id), now = t0,
        ).subscriptionId
        // 订阅 B：全类型清单（普通事件投递面）
        val allSubscription = webhookSubscription(db, accountId)

        val event = appendEvent(db, accountId) // message.created：只有 B 在投递面
        events.deliveriesFor(event.eventId).map { it.subscriptionId } shouldBe listOf(allSubscription)

        val delivery = service(db, { _, _ -> WebhookTransportResult(false, "boom") }, maxAttempts = 1)
        delivery.dispatchDue(now = t0) // B 的行首投即死信 → 状态事件发射

        // 状态事件对两个订阅都无投递行：B 被同源豁免（与过滤无关），A 同样豁免
        val status = statusEvents(db, accountId)
        status shouldHaveSize 1
        events.deliveriesFor(status.single().eventId) shouldBe emptyList()
    }

    // ---------- 策略单元口径 ----------

    @Test
    fun `策略白名单：仅 Webhook 状态类事件同源豁免，普通事件双通道放行`() {
        CrossChannelDeliveryPolicy.webhookDeliveryAllowed(EventType.AGENT_WEBHOOK_STATUS_CHANGED) shouldBe false
        CrossChannelDeliveryPolicy.webhookDeliveryAllowed(EventType.MESSAGE_CREATED) shouldBe true
        CrossChannelDeliveryPolicy.webhookDeliveryAllowed(EventType.MESSAGE_READ) shouldBe true
        CrossChannelDeliveryPolicy.WEBHOOK_SAME_ORIGIN_EXEMPT shouldContainExactlyInAnyOrder listOf(
            EventType.AGENT_WEBHOOK_STATUS_CHANGED,
        )
    }
}

private object CrossChanTestDirs {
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
