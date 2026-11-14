package openchat.core.event

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant

/**
 * Webhook 投递服务测试（T-P2-06 / 附录 E Webhook 投递状态机 / 手册 FG-15）。
 *
 * 验收判据（计划书 T-P2-06）：重复、乱序、超时、签名错误全部可测——
 * - 重复：投递行按 (event, subscription) 主键去重，死信补投重发同一事件 ID，
 *   已确认行不再重发（接收方按 event_id 去重，H20）；
 * - 乱序：同订阅候选按 server_seq 升序推进（事件流 = 全局全序，D-A-044）；
 * - 超时：传输异常 / 非 2xx 记失败，指数退避（CFG-35 基数）重试，预算耗尽死信；
 * - 签名错误：真实 EC 密钥对验签——篡改身份字段 / 超出防重放窗口 / 坏格式全部拒绝；
 * - H07：凭证全部停用 / 吊销立即停止投递；暂停订阅不投递；崩溃遗留 delivering 行重投；
 * - D-A-050：目标配置非法（缺 url / 非 https）直接死信不烧重试预算。
 */
class WebhookDeliveryServiceTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val callbackUrl = "https://agent.example/callback"

    /** 退避基数 10 秒（对应 CFG-35 装配值），便于断言 10 / 20 / 40… 的指数序列。 */
    private val backoffBase = 10L

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "webhook-${System.nanoTime()}").toAbsolutePath()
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
        roots.forEach { WebhookTestDirs.delete(it) }
        roots.clear()
    }

    private fun account(db: SqliteDatabase): String =
        AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号${System.nanoTime()}").accountId

    /** 凭证是投递选取前提（H07：无可用凭证即停投递）。TTL 覆盖全部测试推进的时间跨度。 */
    private fun issueCredential(db: SqliteDatabase, accountId: String) =
        AgentCredentialService(db).issue(
            accountId, maxPerAccount = 5, ttlSeconds = 3_600L * 24 * 365, now = t0,
        )

    private fun webhookSubscription(db: SqliteDatabase, accountId: String, url: String = callbackUrl): String =
        AgentSubscriptionService(db)
            .create(accountId, "webhook", """{"url": "$url"}""", null, now = t0)
            .subscriptionId

    /**
     * 直接落库一条订阅行（绕过创建侧输入校验）：只用于运行期守卫测试——构造创建侧
     * 已拒绝（D-A-050）但可能因历史数据 / 外部写入存在的非法目标配置。
     */
    private fun rawSubscription(db: SqliteDatabase, accountId: String, targetConfig: String): String {
        val subscriptionId = UuidV7.generate()
        db.connection.prepareStatement(
            "INSERT INTO agent_subscription (subscription_id, account_id, channel, target_config, " +
                "event_types, version, status, created_at, updated_at, row_version) " +
                "VALUES (?, ?, 'webhook', ?, NULL, 1, 'active', ?, ?, 0)",
        ).use { statement ->
            statement.setString(1, subscriptionId)
            statement.setString(2, accountId)
            statement.setString(3, targetConfig)
            statement.setString(4, t0)
            statement.setString(5, t0)
            statement.executeUpdate()
        }
        return subscriptionId
    }

    private fun appendEvent(
        db: SqliteDatabase,
        actor: String,
        recipient: String = actor,
        payload: String? = null,
    ): EventRow = db.transaction { connection ->
        EventService(db)
            .append(
                connection, EventType.MESSAGE_CREATED, actor, Source.AGENT,
                "message", UuidV7.generate(), listOf(recipient), payload = payload, now = t0,
            )
            .first()
    }

    private fun deliveryRow(db: SqliteDatabase, eventId: String, subscriptionId: String): DeliveryRow =
        EventService(db).delivery(eventId, subscriptionId) ?: throw IllegalStateException("投递行缺失")

    private fun service(
        db: SqliteDatabase,
        transport: WebhookTransport,
        signer: WebhookEnvelopeSigner = failingSigner(),
    ): WebhookDeliveryService = WebhookDeliveryService(
        db = db,
        transport = transport,
        signer = signer,
        backoffBaseSeconds = backoffBase,
    )

    /** 测试默认签名器（不参与传输断言的场景用；值可从信封解析追溯）。 */
    private fun failingSigner(): WebhookEnvelopeSigner =
        WebhookEnvelopeSigner { seconds, _ -> "t=$seconds,v1=AAAA" }

    private class RecordingTransport(private val result: WebhookTransportResult) : WebhookTransport {
        val urls = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        override fun post(url: String, body: String): WebhookTransportResult {
            urls.add(url)
            bodies.add(body)
            return result
        }
    }

    private fun envelope(body: String) = Json.parseToJsonElement(body).jsonObject

    private fun cursorOf(body: String): Long = envelope(body)["server_cursor"]!!.jsonPrimitive.long

    private fun eventIdOf(body: String): String = envelope(body)["event_id"]!!.jsonPrimitive.content

    private fun signatureOf(body: String): String = envelope(body)["signature"]!!.jsonPrimitive.content

    // ---------- 重复：主键去重 + 补投重发同一事件 ID + 已确认不重发 ----------

    @Test
    fun `dead letter requeue redelivers same event id without new delivery rows`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        val subscriptionId = webhookSubscription(db, accountId)
        val event = appendEvent(db, accountId)
        val service = service(db, RecordingTransport(WebhookTransportResult(false, "HTTP 503")))

        // 预算耗尽进死信（8 次尝试，时间按 next_retry_at 推进越过每轮退避）
        var now = t0
        repeat(WebhookDeliveryService.MAX_DELIVERY_ATTEMPTS) {
            service.dispatchDue(now)
            now = deliveryRow(db, event.eventId, subscriptionId).nextRetryAt
                ?.let { UtcClock.plusSeconds(it, 1) }
                ?: UtcClock.plusSeconds(now, 60)
        }
        val dead = deliveryRow(db, event.eventId, subscriptionId)
        dead.status shouldBe "dead"
        dead.attempts shouldBe WebhookDeliveryService.MAX_DELIVERY_ATTEMPTS

        // 手工补投：重置预算重新入队
        service.requeue(event.eventId, subscriptionId, now)
        val requeued = deliveryRow(db, event.eventId, subscriptionId)
        requeued.status shouldBe "requeued"
        requeued.attempts shouldBe 0
        requeued.nextRetryAt.shouldBeNull()

        // 成功通道补投：同一事件 ID 重发、不产生新投递行
        val success = RecordingTransport(WebhookTransportResult(true))
        val successService = service(db, success)
        successService.dispatchDue(now)
        val confirmed = deliveryRow(db, event.eventId, subscriptionId)
        confirmed.status shouldBe "confirmed"
        confirmed.attempts shouldBe 1
        success.bodies.map(::eventIdOf).toSet() shouldBe setOf(event.eventId)
        EventService(db).deliveriesFor(event.eventId).shouldHaveSingleRow()
        // 已确认行不再重发（重复投递不产生新业务副作用）
        val before = success.bodies.size
        successService.dispatchDue(now)
        success.bodies.size shouldBe before
    }

    @Test
    fun `requeue only applies to dead deliveries`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        val subscriptionId = webhookSubscription(db, accountId)
        val event = appendEvent(db, accountId)
        val service = service(db, RecordingTransport(WebhookTransportResult(false, "HTTP 500")))

        shouldThrow<DeliveryNotDeadException> { service.requeue(event.eventId, subscriptionId, t0) }
        shouldThrow<DeliveryNotFoundException> { service.requeue(UuidV7.generate(), subscriptionId, t0) }
        // 死信后可补投
        repeat(WebhookDeliveryService.MAX_DELIVERY_ATTEMPTS) {
            service.dispatchDue(UtcClock.plusSeconds(t0, it * 2_000L))
        }
        deliveryRow(db, event.eventId, subscriptionId).status shouldBe "dead"
        service.requeue(event.eventId, subscriptionId, t0)
        deliveryRow(db, event.eventId, subscriptionId).status shouldBe "requeued"
    }

    // ---------- T-P2-09 路由面：按调用账号补投与投递查询 ----------

    @Test
    fun `requeueOwned scopes to caller account and deliveriesForAccount lists own rows ascending`() {
        val db = openDb()
        val accountId = account(db)
        val otherId = account(db)
        issueCredential(db, accountId)
        issueCredential(db, otherId)
        val subscriptionId = webhookSubscription(db, accountId)
        val otherSubscriptionId = webhookSubscription(db, otherId)
        val ownFirst = appendEvent(db, accountId)
        val otherEvent = appendEvent(db, otherId)
        val ownSecond = appendEvent(db, accountId)
        val service = service(db, RecordingTransport(WebhookTransportResult(false, "HTTP 500")))

        // 双账号各自的投递行全部推进到死信（每轮时间推进越过每行退避）
        repeat(WebhookDeliveryService.MAX_DELIVERY_ATTEMPTS) { round ->
            service.dispatchDue(UtcClock.plusSeconds(t0, round * 2_000L))
        }

        // 服务端过滤：他人事件的投递行对本人不可补投、不出现在查询面（手册 2.13 查询面）
        shouldThrow<DeliveryNotFoundException> { service.requeueOwned(otherEvent.eventId, accountId, t0) }
        EventService(db).deliveriesForAccount(accountId, 0, 50)
            .map { it.delivery.eventId } shouldBe listOf(ownFirst.eventId, ownSecond.eventId)

        // 本人死信补投：返回本次重置为 requeued 的行（联查行携带事件类型与全局序号，出参同源）
        val requeued = service.requeueOwned(ownFirst.eventId, accountId, t0)
        requeued.size shouldBe 1
        requeued.single().delivery.status shouldBe "requeued"
        requeued.single().delivery.attempts shouldBe 0
        requeued.single().eventType shouldBe EventType.MESSAGE_CREATED.id
        requeued.single().serverSeq shouldBe ownFirst.serverSeq
        deliveryRow(db, ownFirst.eventId, subscriptionId).status shouldBe "requeued"

        // 无死信态（已重置）再补投同一事件：OCH-4005 明确拒绝
        shouldThrow<DeliveryNotDeadException> { service.requeueOwned(ownFirst.eventId, accountId, t0) }

        // 分页位点：afterServerSeq 越过首行后只剩第二行
        EventService(db).deliveriesForAccount(accountId, ownFirst.serverSeq, 50)
            .map { it.delivery.eventId } shouldBe listOf(ownSecond.eventId)
    }

    // ---------- 乱序：同订阅候选按 server_seq 升序推进 ----------

    @Test
    fun `same subscription delivers events in server seq ascending order`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        webhookSubscription(db, accountId)
        // 事件按 seq 1, 2, 3 顺序 append；断言候选按 server_seq 升序推进（与 fanout 落库顺序无关）
        val events = listOf(
            appendEvent(db, accountId),
            appendEvent(db, accountId),
            appendEvent(db, accountId),
        )
        val transport = RecordingTransport(WebhookTransportResult(true))
        val dispatched = service(db, transport).dispatchDue(t0)
        dispatched shouldBe 3
        val cursors = transport.bodies.map(::cursorOf)
        cursors shouldBe cursors.sorted()
        cursors shouldBe events.map { it.serverSeq }
    }

    // ---------- 超时 / 失败：指数退避、预算耗尽死信、未到期不重试 ----------

    @Test
    fun `transport failure backs off exponentially then dead letters`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        webhookSubscription(db, accountId)
        val event = appendEvent(db, accountId)
        val transport = RecordingTransport(WebhookTransportResult(false, "HTTP 503"))
        val service = service(db, transport)

        // 第 1 次：退避 = 基数
        service.dispatchDue(t0)
        var row = deliveryRow(db, event.eventId, webhookSubscriptionId(db, accountId))
        row.status shouldBe "retrying"
        row.attempts shouldBe 1
        row.nextRetryAt shouldBe UtcClock.plusSeconds(t0, backoffBase)
        row.error shouldBe "HTTP 503"

        // 未到期不重试（时间未越过 next_retry_at，不产生新调用）
        service.dispatchDue(UtcClock.plusSeconds(t0, backoffBase - 1))
        row = deliveryRow(db, event.eventId, webhookSubscriptionId(db, accountId))
        row.attempts shouldBe 1
        transport.bodies.size shouldBe 1

        // 第 2 次：退避 = 2 × 基数；传输超时类异常同样记失败（超时可测）
        val throwing = WebhookTransport { _, _ -> throw java.net.http.HttpTimeoutException("delivery timeout") }
        val timeoutService = service(db, throwing)
        timeoutService.dispatchDue(UtcClock.plusSeconds(t0, backoffBase * 2))
        row = deliveryRow(db, event.eventId, webhookSubscriptionId(db, accountId))
        row.status shouldBe "retrying"
        row.attempts shouldBe 2
        row.nextRetryAt shouldBe UtcClock.plusSeconds(UtcClock.plusSeconds(t0, backoffBase * 2), backoffBase * 2)
        row.error.shouldNotBeNull()

        // 预算耗尽：死信，且死信行不再被选取（attempts 冻结在预算值）
        var now = UtcClock.plusSeconds(t0, 100_000L)
        repeat(WebhookDeliveryService.MAX_DELIVERY_ATTEMPTS - 2) {
            timeoutService.dispatchDue(now)
            now = UtcClock.plusSeconds(now, WebhookDeliveryService.MAX_BACKOFF_SECONDS + 1)
        }
        row = deliveryRow(db, event.eventId, webhookSubscriptionId(db, accountId))
        row.status shouldBe "dead"
        row.attempts shouldBe WebhookDeliveryService.MAX_DELIVERY_ATTEMPTS
        row.nextRetryAt.shouldBeNull()
        row.error.shouldNotBeNull()
        timeoutService.dispatchDue(now)
        val afterDead = deliveryRow(db, event.eventId, webhookSubscriptionId(db, accountId))
        afterDead.status shouldBe "dead"
        afterDead.attempts shouldBe WebhookDeliveryService.MAX_DELIVERY_ATTEMPTS
    }

    // ---------- 签名错误全部可测（真实 EC 密钥对） ----------

    @Test
    fun `envelope signature verifies and rejects tampered stale or malformed values`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        webhookSubscription(db, accountId)
        val event = appendEvent(db, accountId, payload = """{"text":"你好"}""")

        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = generator.generateKeyPair()
        val transport = RecordingTransport(WebhookTransportResult(true))
        service(db, transport, WebhookSignature.signerFor(keyPair.private)).dispatchDue(t0)

        val body = transport.bodies.single()
        val json = envelope(body)
        // 信封字段恰为契约登记全集（additionalProperties:false；payload 在场）
        json.keys.toSet() shouldBe setOf(
            "event_id", "event_type", "event_version", "server_id", "occurred_at", "server_cursor",
            "recipient_account_id", "actor_account_id", "source", "resource_type", "resource_id",
            "signature", "trace_id", "payload",
        )
        val identity = WebhookSignature.SignedIdentity(
            eventId = json["event_id"]!!.jsonPrimitive.content,
            eventType = json["event_type"]!!.jsonPrimitive.content,
            eventVersion = json["event_version"]!!.jsonPrimitive.long,
            serverId = json["server_id"]!!.jsonPrimitive.content,
            occurredAt = json["occurred_at"]!!.jsonPrimitive.content,
            serverCursor = json["server_cursor"]!!.jsonPrimitive.long,
            recipientAccountId = json["recipient_account_id"]!!.jsonPrimitive.content,
            actorAccountId = json["actor_account_id"]!!.jsonPrimitive.content,
            source = json["source"]!!.jsonPrimitive.content,
            resourceType = json["resource_type"]!!.jsonPrimitive.content,
            resourceId = json["resource_id"]!!.jsonPrimitive.content,
            traceId = json["trace_id"]!!.jsonPrimitive.content,
        )
        val signatureField = signatureOf(body)
        val timestampSeconds = Instant.parse(t0).epochSecond
        WebhookSignature.parse(signatureField).shouldNotBeNull().first shouldBe timestampSeconds

        // 正确签名：验签通过（时间戳在防重放窗口内）
        WebhookSignature.verify(keyPair.public, identity, signatureField, nowSeconds = timestampSeconds) shouldBe true
        // 篡改身份字段（签名错误）：验签拒绝
        val tampered = identity.copy(eventType = "message.recalled")
        WebhookSignature.verify(keyPair.public, tampered, signatureField, nowSeconds = timestampSeconds) shouldBe false
        // 重放（时间戳超出防重放窗口）：拒绝
        WebhookSignature.verify(
            keyPair.public, identity, signatureField,
            nowSeconds = timestampSeconds + WebhookSignature.REPLAY_WINDOW_SECONDS + 1,
        ) shouldBe false
        // 坏格式 signature 字段：拒绝
        WebhookSignature.verify(keyPair.public, identity, "v1=AAAA", nowSeconds = timestampSeconds) shouldBe false
        // 错误密钥（伪造来源）：拒绝
        val other = generator.generateKeyPair()
        WebhookSignature.verify(other.public, identity, signatureField, nowSeconds = timestampSeconds) shouldBe false
    }

    // ---------- H07：凭证全停用立即停止投递；暂停订阅不投递 ----------

    @Test
    fun `disabled credentials and paused subscriptions stop delivery`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        val subscriptionId = webhookSubscription(db, accountId)
        val event = appendEvent(db, accountId)
        val transport = RecordingTransport(WebhookTransportResult(true))
        val service = service(db, transport)

        // 全部凭证停用（H07：立即停止 Webhook 投递——投递行留在 pending，不推进）
        AgentCredentialService(db).disableAllForAccount(accountId, t0)
        service.dispatchDue(t0)
        transport.bodies.size shouldBe 0
        deliveryRow(db, event.eventId, subscriptionId).status shouldBe "pending"

        // 恢复凭证后按正常队列续投
        issueCredential(db, accountId)
        service.dispatchDue(t0)
        deliveryRow(db, event.eventId, subscriptionId).status shouldBe "confirmed"

        // 暂停订阅（paused）：后续事件 fanout 不再产生该订阅的投递行（收窄投递面，D-A-046）
        AgentSubscriptionService(db).setStatus(subscriptionId, "paused", t0)
        val second = appendEvent(db, accountId)
        service.dispatchDue(t0)
        transport.bodies.size shouldBe 1
        EventService(db).deliveriesFor(second.eventId) shouldBe emptyList()
    }

    // ---------- D-A-050：目标配置非法直接死信，不烧重试预算 ----------

    @Test
    fun `invalid or non https target config dead letters on first attempt`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        // 创建侧已强制 https（D-A-050 补齐，T-P2-09）：非法目标改由直接落库构造，
        // 证明运行期选取时的兜底守卫（首投即死信不烧预算）仍然真实可达
        val httpSubscription = rawSubscription(db, accountId, """{"url": "http://agent.example/callback"}""")
        val missingSubscription = rawSubscription(db, accountId, """{"mode":"cursor"}""")
        val first = appendEvent(db, accountId)
        val second = appendEvent(db, accountId)
        val transport = RecordingTransport(WebhookTransportResult(true))
        service(db, transport).dispatchDue(t0)

        transport.bodies.size shouldBe 0
        val firstHttp = deliveryRow(db, first.eventId, httpSubscription)
        firstHttp.status shouldBe "dead"
        firstHttp.attempts shouldBe 1
        firstHttp.error.shouldNotBeNull()
        val secondMissing = deliveryRow(db, second.eventId, missingSubscription)
        secondMissing.status shouldBe "dead"
        secondMissing.attempts shouldBe 1
    }

    // ---------- D-A-049：崩溃遗留 delivering 行由下一轮重投 ----------

    @Test
    fun `orphaned delivering row from a crash is reclaimed by the next round`() {
        val db = openDb()
        val accountId = account(db)
        issueCredential(db, accountId)
        val subscriptionId = webhookSubscription(db, accountId)
        val event = appendEvent(db, accountId)
        // 模拟崩溃遗留：标记 delivering 后进程终止（attempts 已计一次）
        db.connection.prepareStatement(
            "UPDATE event_delivery SET status = 'delivering', attempts = 1, updated_at = ? " +
                "WHERE event_id = ? AND subscription_id = ?",
        ).use { statement ->
            statement.setString(1, t0)
            statement.setString(2, event.eventId)
            statement.setString(3, subscriptionId)
            statement.executeUpdate()
        }
        val transport = RecordingTransport(WebhookTransportResult(true))
        service(db, transport).dispatchDue(t0)
        transport.bodies.size shouldBe 1
        val row = deliveryRow(db, event.eventId, subscriptionId)
        row.status shouldBe "confirmed"
        row.attempts shouldBe 2
    }

    private fun webhookSubscriptionId(db: SqliteDatabase, accountId: String): String =
        AgentSubscriptionService(db).activeFor(accountId, "webhook").single().subscriptionId

    private fun List<DeliveryRow>.shouldHaveSingleRow(): List<DeliveryRow> {
        this.size shouldBe 1
        return this
    }}

/** 与 event / subscription 测试相同口径：只允许清理 build/test-data 之下的目录。 */
private object WebhookTestDirs {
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
