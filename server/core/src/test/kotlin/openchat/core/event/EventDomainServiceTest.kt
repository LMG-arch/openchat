package openchat.core.event

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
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
 * 不可变事件与投递领域测试（T-P2-05 / 附录 D / 计划书 4.2 第 7 步）。
 *
 * 判据：信封字段全集且每接收账号一行（附录 D）；事件游标继承产生它的标准写全局序号、
 * 各接收账号行共享同一序号（D-A-044，唯一索引 (server_seq, recipient_account_id) 守卫）；
 * 事件与业务写同事务原子生效、回滚不留孤儿事件（计划书 4.2 第 6—7 步）；投递行按
 * 事件 × 订阅唯一、初态 pending，event_types 过滤清单只收窄 Webhook 投递面；投递行只
 * 服务 Webhook 通道（T-P2-08 跨通道策略 D-A-054），双通道共用同一事件 ID（附录 D / H20）。
 */
class EventDomainServiceTest {

    private val roots = mutableListOf<Path>()
    private val t0 = "2026-11-14T09:00:00.000Z"

    /** 本实例稳定服务器 ID（测试夹具播种；真实实例由启动任务生成，M001 单行）。 */
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "event-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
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
        roots.forEach { EventTestDirs.delete(it) }
    }

    private fun account(db: SqliteDatabase): String =
        AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号${System.nanoTime()}").accountId

    private fun eventCount(db: SqliteDatabase): Long =
        db.connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM event").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    private fun deliveryCount(db: SqliteDatabase): Long =
        db.connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM event_delivery").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    private fun sequenceValue(db: SqliteDatabase): Long =
        db.connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COALESCE(MAX(current_value), 0) FROM server_sequence").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    // ---------- 信封字段全集与每接收账号一行 ----------

    @Test
    fun `append writes one row per recipient sharing the write sequence with full envelope`() {
        openDb().use { db ->
            val actor = account(db)
            val recipientA = account(db)
            val recipientB = account(db)
            val events = EventService(db)
            val rows = db.transaction { connection ->
                events.append(
                    connection = connection,
                    type = EventType.MESSAGE_CREATED,
                    actorAccountId = actor,
                    source = Source.AGENT,
                    resourceType = "message",
                    resourceId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e",
                    recipientAccountIds = listOf(recipientA, recipientB),
                    traceId = "trace-1",
                    serverSeq = 5L,
                    now = t0,
                )
            }
            rows shouldHaveSize 2
            // 每接收账号一行，共享产生事件的标准写全局序号（D-A-044）
            rows.map { it.recipientAccountId } shouldContainExactlyInAnyOrder listOf(recipientA, recipientB)
            rows.forEach { row ->
                row.serverSeq shouldBeEqual 5L
                row.eventType shouldBeEqual "message.created"
                row.eventVersion shouldBeEqual 1
                row.serverId shouldBeEqual testServerId
                row.occurredAt shouldBeEqual t0
                row.actorAccountId shouldBeEqual actor
                row.source shouldBeEqual Source.AGENT
                row.resourceType shouldBeEqual "message"
                row.resourceId shouldBeEqual "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e"
                row.traceId shouldBeEqual "trace-1"
                // 签名或投递凭证占位在场（信封字段不缺位），Webhook 签名随 T-P2-06 填充
                row.signature shouldBeEqual ""
                row.payload.shouldBeNull()
            }
            // 每行独立事件 ID（信封按接收账号区分），类型登记封闭（CK-04 编译期保证）
            rows.map { it.eventId }.toSet() shouldHaveSize 2
        }
    }

    @Test
    fun `append without explicit sequence allocates one global sequence for the occurrence`() {
        openDb().use { db ->
            val actor = account(db)
            val recipient = account(db)
            val events = EventService(db)
            val rows = db.transaction { connection ->
                events.append(
                    connection = connection,
                    type = EventType.AGENT_OFFLINE,
                    actorAccountId = actor,
                    source = Source.APP,
                    resourceType = "agent",
                    resourceId = actor,
                    recipientAccountIds = listOf(recipient),
                    serverSeq = null,
                    now = t0,
                )
            }
            // 一次事件发射 = 一个逻辑事件事实 = 一个全局序号（不按接收账号重复分配）
            rows.single().serverSeq shouldBeEqual 1L
            sequenceValue(db) shouldBeEqual 1L
        }
    }

    @Test
    fun `duplicate write and recipient occurrence is rejected by unique guard`() {
        openDb().use { db ->
            val actor = account(db)
            val recipient = account(db)
            val events = EventService(db)
            db.transaction { connection ->
                events.append(
                    connection = connection,
                    type = EventType.MESSAGE_CREATED,
                    actorAccountId = actor,
                    source = Source.APP,
                    resourceType = "message",
                    resourceId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e",
                    recipientAccountIds = listOf(recipient),
                    serverSeq = 1L,
                    now = t0,
                )
            }
            // 唯一索引 (server_seq, recipient_account_id)：同一写对同一接收账号重复发射直接拒绝
            shouldThrow<java.sql.SQLException> {
                db.transaction { connection ->
                    events.append(
                        connection = connection,
                        type = EventType.MESSAGE_CREATED,
                        actorAccountId = actor,
                        source = Source.APP,
                        resourceType = "message",
                        resourceId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4f",
                        recipientAccountIds = listOf(recipient),
                        serverSeq = 1L,
                        now = t0,
                    )
                }
            }
        }
    }

    // ---------- 游标补拉 ----------

    @Test
    fun `eventsAfter pulls the recipient stream ascending with limit and recipient isolation`() {
        openDb().use { db ->
            val actor = account(db)
            val reader = account(db)
            val other = account(db)
            val events = EventService(db)
            db.transaction { connection ->
                repeat(3) { index ->
                    events.append(
                        connection = connection,
                        type = EventType.MESSAGE_CREATED,
                        actorAccountId = actor,
                        source = Source.APP,
                        resourceType = "message",
                        resourceId = "m-$index",
                        recipientAccountIds = listOf(reader),
                        serverSeq = (index + 1).toLong(),
                        now = t0,
                    )
                }
                // 其他接收账号的事件不得进入 reader 事件流
                events.append(
                    connection = connection,
                    type = EventType.MESSAGE_CREATED,
                    actorAccountId = actor,
                    source = Source.APP,
                    resourceType = "message",
                    resourceId = "m-other",
                    recipientAccountIds = listOf(other),
                    serverSeq = 4L,
                    now = t0,
                )
            }
            val all = events.eventsAfter(reader, 0L, 10)
            all.map { it.serverSeq } shouldBe listOf(1L, 2L, 3L)
            all.forEach { it.recipientAccountId shouldBeEqual reader }
            // 游标补拉：只取严格大于游标的行；limit 截取最早的增量
            events.eventsAfter(reader, 1L, 10).map { it.serverSeq } shouldBe listOf(2L, 3L)
            events.eventsAfter(reader, 0L, 2).map { it.serverSeq } shouldBe listOf(1L, 2L)
            events.eventsAfter(reader, 3L, 10) shouldHaveSize 0
        }
    }

    @Test
    fun `eventsAfter rejects negative cursor and non-positive limit`() {
        openDb().use { db ->
            val events = EventService(db)
            shouldThrow<IllegalArgumentException> { events.eventsAfter("a", -1L, 10) }
            shouldThrow<IllegalArgumentException> { events.eventsAfter("a", 0L, 0) }
        }
    }

    // ---------- 投递 fanout ----------

    @Test
    fun `fanout writes pending delivery per active subscription and filter narrows the surface`() {
        openDb().use { db ->
            val actor = account(db)
            val recipient = account(db)
            val subscriptions = AgentSubscriptionService(db)
            // 全部类型 + 仅 message.read 过滤 + paused（不投递）三份订阅
            val allTypes = subscriptions.create(recipient, "webhook", "{\"url\":\"https://example.test/hook\"}", null, now = t0)
            val readOnly = subscriptions.create(
                recipient, "websocket", "{\"mode\":\"cursor\"}", listOf("message.read"), now = t0,
            )
            val paused = subscriptions.create(recipient, "webhook", "{\"url\":\"https://example.test/paused\"}", null, now = t0)
            subscriptions.setStatus(paused.subscriptionId, "paused", now = t0)
            val events = EventService(db)
            val firstRows = db.transaction { connection ->
                events.append(
                    connection = connection,
                    type = EventType.MESSAGE_CREATED,
                    actorAccountId = actor,
                    source = Source.APP,
                    resourceType = "message",
                    resourceId = "m-1",
                    recipientAccountIds = listOf(recipient),
                    serverSeq = 1L,
                    now = t0,
                )
            }
            // message.created：全量订阅投递（webhook），message.read 过滤订阅与 paused 不投递
            val firstEventId = firstRows.single().eventId
            val deliveries = events.deliveriesFor(firstEventId)
            deliveries.map { it.subscriptionId to it.status } shouldContainExactlyInAnyOrder listOf(
                allTypes.subscriptionId to "pending",
            )
            deliveries.forEach {
                it.attempts shouldBeEqual 0
                it.nextRetryAt.shouldBeNull()
                it.error.shouldBeNull()
            }
            // 投递行按事件 × 订阅唯一（重复 append 同写不产生新投递行由唯一守卫兜底）
            deliveries.map { it.eventId }.toSet() shouldHaveSize 1
            val readRows = db.transaction { connection ->
                events.append(
                    connection = connection,
                    type = EventType.MESSAGE_READ,
                    actorAccountId = recipient,
                    source = Source.APP,
                    resourceType = "conversation",
                    resourceId = "c-1",
                    recipientAccountIds = listOf(recipient),
                    serverSeq = 2L,
                    now = t0,
                )
            }
            // message.read：投递行只服务 Webhook 通道（T-P2-08 跨通道策略 D-A-054——
            // WS 连接驱动直接消费 event 表，不写投递行、杜绝永久 pending 死行）；
            // WS 通道与 Webhook 共用同一事件行（附录 D / H20 同一事件 ID）
            val readEventId = readRows.single().eventId
            val readDeliveries = events.deliveriesFor(readEventId)
            readDeliveries.map { it.subscriptionId } shouldContainExactlyInAnyOrder listOf(
                allTypes.subscriptionId,
            )
            // WS 通道可达性：同一事件经 eventsAfter（连接驱动消费路径）可读，同一事件 ID
            events.eventsAfter(recipient, 1L, 10).map { it.eventId } shouldContain readEventId
            // 过滤清单不命中的事件只收窄 Webhook 投递面：message.created 不在 readOnly 过滤清单
            val secondRows = db.transaction { connection ->
                events.append(
                    connection = connection,
                    type = EventType.MESSAGE_CREATED,
                    actorAccountId = recipient,
                    source = Source.APP,
                    resourceType = "message",
                    resourceId = "m-2",
                    recipientAccountIds = listOf(recipient),
                    serverSeq = 3L,
                    now = t0,
                )
            }
            events.deliveriesFor(secondRows.single().eventId).map { it.subscriptionId } shouldContainExactlyInAnyOrder listOf(allTypes.subscriptionId)
        }
    }

    @Test
    fun `append rejects empty or duplicated recipient lists and invalid payload json`() {
        openDb().use { db ->
            val actor = account(db)
            val recipient = account(db)
            val events = EventService(db)
            shouldThrow<IllegalArgumentException> {
                db.transaction { connection ->
                    events.append(
                        connection, EventType.MESSAGE_CREATED, actor, Source.APP,
                        "message", "m-1", recipientAccountIds = emptyList(), serverSeq = 1L, now = t0,
                    )
                }
            }
            shouldThrow<IllegalArgumentException> {
                db.transaction { connection ->
                    events.append(
                        connection, EventType.MESSAGE_CREATED, actor, Source.APP,
                        "message", "m-1", listOf(recipient, recipient), serverSeq = 1L, now = t0,
                    )
                }
            }
            // 载荷必须是合法 JSON（DB CHECK json_valid）——开式载荷允许未知字段但拒绝坏 JSON
            shouldThrow<java.sql.SQLException> {
                db.transaction { connection ->
                    events.append(
                        connection, EventType.MESSAGE_CREATED, actor, Source.APP,
                        "message", "m-1", listOf(recipient), serverSeq = 1L, payload = "not-json", now = t0,
                    )
                }
            }
            // 三个失败事务整体回滚，不留部分事件
            eventCount(db) shouldBeEqual 0L
        }
    }

    // ---------- 与业务写同事务原子生效 ----------

    @Test
    fun `business rollback leaves no orphan events and no consumed sequence`() {
        openDb().use { db ->
            val actor = account(db)
            val recipient = account(db)
            val subscriptions = AgentSubscriptionService(db)
            subscriptions.create(recipient, "webhook", "{\"url\":\"https://example.test/hook\"}", null, now = t0)
            val events = EventService(db)
            shouldThrow<IllegalStateException> {
                db.transaction { connection ->
                    events.append(
                        connection = connection,
                        type = EventType.MESSAGE_CREATED,
                        actorAccountId = actor,
                        source = Source.APP,
                        resourceType = "message",
                        resourceId = "m-1",
                        recipientAccountIds = listOf(recipient),
                        serverSeq = null,
                        now = t0,
                    )
                    throw IllegalStateException("业务写失败")
                }
            }
            // 计划书 4.2 第 6—7 步：事件与业务写原子生效——回滚不留孤儿事件、
            // 不消费序号、不产生投递行
            eventCount(db) shouldBeEqual 0L
            deliveryCount(db) shouldBeEqual 0L
            sequenceValue(db) shouldBeEqual 0L
        }
    }

    @Test
    fun `domain write path emits immutable events inherited from the write sequence`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            // 建立关系后经领域服务发送消息（与标准写管线第 6—7 步同口径）
            val requests = openchat.core.relation.RelationRequestService(db)
            val request = requests.send(a, b, idempotencyKey = "rel-1", now = t0)
            requests.accept(request.requestId, b, now = t0)
            val conversations = openchat.core.conversation.ConversationService(db)
            val conversationId = db.transaction { connection ->
                conversations.ensureDirect(
                    a, b, source = Source.APP, traceId = "trace-c", now = t0,
                ).conversationId
            }
            val messages = openchat.core.message.MessageService(db)
            val message = db.transaction { connection ->
                val seq = openchat.core.infra.ServerSequenceAllocator.next(connection, t0)
                messages.sendText(
                    connection, conversationId, a, "你好", seq, Source.APP, null,
                    traceId = "trace-m", now = t0,
                )
            }
            val events = EventService(db)
            // a 的事件流：conversation.direct_created（同写事务内分配器取新序号，T-P2-10
            // 修正）+ message.created（消息写序号）——事件游标锚点见 D-A-044 及其修正
            val aRows = events.eventsAfter(a, 0L, 10)
            // 建立关系的接受事件（接收面 = 发起方，KI-008 / D-A-188）先落，再是会话与消息事件
            aRows.map { it.eventType } shouldBe listOf(
                "relation.request_accepted", "conversation.direct_created", "message.created",
            )
            aRows[0].actorAccountId shouldBeEqual b
            aRows[0].resourceId shouldBeEqual request.requestId
            val creationSeq = aRows[1].serverSeq
            aRows[1].traceId shouldBeEqual "trace-c"
            aRows[1].actorAccountId shouldBeEqual a
            aRows[2].serverSeq shouldBeEqual message.serverSeq
            aRows[2].traceId shouldBeEqual "trace-m"
            aRows[2].resourceId shouldBeEqual message.messageId
            // 接收账号隔离：b 的事件流与 a 完全对齐（同一写序号、同一事件类型），
            // 双方各一行且行内接收账号 ID 指向自己
            val bRows = events.eventsAfter(b, 0L, 10)
            // b 侧多出的是申请创建事件（接收面 = 接收方），会话与消息事件与 a 逐字段对齐
            bRows.map { it.eventType } shouldBe listOf(
                "relation.request_created", "conversation.direct_created", "message.created",
            )
            bRows[0].actorAccountId shouldBeEqual a
            bRows[0].resourceId shouldBeEqual request.requestId
            bRows.drop(1).map { it.serverSeq } shouldBe listOf(creationSeq, message.serverSeq)
            bRows.forEach { it.recipientAccountId shouldBeEqual b }
        }
    }
}

/** 与 persistence / relation 测试相同口径：只允许清理 build/test-data 之下的目录。 */
private object EventTestDirs {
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
