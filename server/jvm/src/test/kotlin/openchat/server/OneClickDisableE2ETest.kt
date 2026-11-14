package openchat.server

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.ConversationListReadModel
import openchat.core.conversation.ConversationService
import openchat.core.message.ConversationSyncService
import openchat.core.message.MessageLifecycleService
import openchat.core.message.MessageService
import openchat.core.message.ReadPositionService
import openchat.core.event.AgentEventPullService
import openchat.core.event.AgentSubscriptionService
import openchat.core.event.EventService
import openchat.core.event.WebhookDeliveryService
import openchat.core.event.WebhookEnvelopeSigner
import openchat.core.event.WebhookSignature
import openchat.core.event.WebhookTransportResult
import openchat.core.event.WsConnectionRegistry
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.relation.RelationRequestService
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

/**
 * 一键停用凭证端到端（T-P5-01 / H06 / H07 / FR-ACC-014 / SEC-019）。
 *
 * 判据锚点（计划书 T-P5-01：「并发写入与停用后立即断链可测」；H07：吊销后立即断
 * WebSocket、停 Webhook、拒绝新写）：
 * - **停用即时断链**：连接中的 WS 经失效总线立即 4403 断开（与 T-P1-03 单凭证吊销
 *   断链同判据，此处为一键停用全部凭证的端到端面）；
 * - **停 Webhook**：凭证全停用后 dispatchDue 不再选取任何投递（H07 投递选取前提）；
 * - **拒绝新写**：同账号其余已停用凭证经标准写管线 OCH-2004 拒绝（T-P2-04 双控制
 *   同判据，此处经真实 HTTP 路由面）；
 * - **并发写入**：停用与写入并发竞争时恰一种结局——写入先提交则已完成结果不回滚
 *   （T-P1-03 判据），停用先提交则写入被拒；两种结局审计行都保留全部来源；
 * - **真人不受影响**：设备会话写路径与 Agent 凭证作用域隔离（T-P2-04 先例），一键
 *   停用只作用于 Agent 凭证。
 */
class OneClickDisableE2ETest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val t0 = "2026-11-14T09:00:00.000Z"

    @AfterEach
    fun cleanup() {
        dbs.forEach { runCatching { it.close() } }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    /** 测试环境：甲—乙已建立关系并同会话；甲持两份 Agent 凭证与一份设备会话（共用失效总线）。 */
    private inner class Stack {
        val db: SqliteDatabase
        val bus = CredentialInvalidationBus()
        val credentials: AgentCredentialService
        val events: EventService
        val accountA: String
        val accountB: String
        val conversationId: String
        val tokenA1: String
        val tokenA2: String
        val credentialIdA1: String
        val deviceTokenA: String
        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val signer: WebhookEnvelopeSigner = WebhookSignature.signerFor(keyPair.private)

        init {
            val dir = Path.of("build", "test-data", "disablee2e-${System.nanoTime()}").toAbsolutePath()
            Files.createDirectories(dir)
            roots.add(dir)
            db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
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
            accountA = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            accountB = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "乙").accountId
            val requests = RelationRequestService(db)
            val request = requests.send(accountA, accountB, idempotencyKey = "rel-key", now = t0)
            requests.accept(request.requestId, accountB, now = t0)
            conversationId = ConversationService(db).ensureDirect(accountA, accountB, now = t0)
                .conversationId
            credentials = AgentCredentialService(db, bus)
            events = EventService(db)
            // 以真实时钟签发（认证校验用当前时间，固定 t0 会即刻过期）
            val issued1 = credentials.issue(accountA, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now())
            credentialIdA1 = issued1.credential.credentialId
            tokenA1 = issued1.token
            tokenA2 = credentials.issue(accountA, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now()).token
            deviceTokenA = DeviceSessionService(db).issue(
                accountA, deviceId = "device-disable-e2e", sessionTtlSeconds = 3_600, now = UtcClock.now(),
            ).accessToken
        }

        fun install(test: ApplicationTestBuilder, livePollMillis: Long = 50): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val agentResolver = CallerAuthResolver(credentials, DeviceSessionService(db), agentOnly = true)
            val fullResolver = CallerAuthResolver(credentials, DeviceSessionService(db))
            val pipelineFor = { resolver: CallerAuthResolver ->
                WritePipeline(
                    db = db,
                    authResolver = resolver,
                    idempotency = WriteIdempotencyService(db),
                    audit = ApiRequestAuditWriter(),
                    rateLimiter = rateLimiter,
                    protectionBus = ResourceProtectionBus(),
                    idempotencyTtlSeconds = 1800,
                    retryAfterSeconds = 30,
                    sourceTagEnabled = true,
                )
            }
            test.application {
                install(ServerWebSockets) {
                    pingPeriod = 30.seconds
                    timeout = 60.seconds
                }
                routing {
                    agentWebSocketRoutes(
                        agentCredentials = credentials,
                        registry = WsConnectionRegistry(2, bus),
                        pullService = AgentEventPullService(events, pullMaxCount = 2),
                        events = events,
                        signer = signer,
                        retryAfterSeconds = 10,
                        livePollMillis = livePollMillis,
                        protectionBus = ResourceProtectionBus(),
                    )
                    agentV1(
                        pipeline = pipelineFor(agentResolver),
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        conversations = ConversationService(db),
                        messages = MessageService(db),
                        readPositions = ReadPositionService(db),
                        conversationList = ConversationListReadModel(db),
                        syncService = ConversationSyncService(db),
                        lifecycle = MessageLifecycleService(db),
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        sessionDefaultLimit = 30,
                        searchDefaultLimit = 30,
                        maxLimit = 50,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = true,
                    )
                    appV1(
                        pipeline = pipelineFor(fullResolver),
                        rateLimiter = rateLimiter,
                        authResolver = fullResolver,
                        conversations = ConversationService(db),
                        messages = MessageService(db),
                        readPositions = ReadPositionService(db),
                        conversationList = ConversationListReadModel(db),
                        syncService = ConversationSyncService(db),
                        lifecycle = MessageLifecycleService(db),
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        sessionDefaultLimit = 30,
                        searchDefaultLimit = 30,
                        maxLimit = 50,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = true,
                    )
                }
            }
            return test.createClient { install(WebSockets) }
        }

        /** 甲的 webhook 订阅 + 一条待投递事件（投递行 pending，供停用后选取断言）。 */
        fun pendingWebhookDelivery(): String {
            val subscriptionId = AgentSubscriptionService(db)
                .create(accountA, "webhook", """{"url": "https://agent.example/callback"}""", null, now = t0)
                .subscriptionId
            db.transaction { connection ->
                events.append(
                    connection, EventType.MESSAGE_CREATED, accountB, Source.AGENT,
                    "message", UuidV7.generate(), listOf(accountA), payload = null, now = t0,
                )
            }
            return subscriptionId
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.sendAgentMessage(
        token: String,
        to: String,
        idempotencyKey: String = "disable-${System.nanoTime()}",
    ) = post("/api/agent/v1/messages") {
        header(HttpHeaders.Authorization, "Bearer $token")
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"to_account_id":"$to","content":"并发写入"}""")
    }

    private suspend fun HttpClient.sendAppMessage(
        token: String,
        to: String,
        idempotencyKey: String = "disable-app-${System.nanoTime()}",
    ) = post("/api/app/v1/messages") {
        header(HttpHeaders.Authorization, "Bearer $token")
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"to_account_id":"$to","content":"真人不受影响"}""")
    }

    private suspend fun DefaultWebSocketSession.syncProbe(): JsonObject {
        send(Frame.Text("""{"kind":"pull","cursor":0}"""))
        return withTimeout(5_000) {
            var text: String? = null
            while (text == null) {
                val frame = incoming.receive()
                if (frame is Frame.Text && !frame.readText().contains("event_id")) text = frame.readText()
            }
            Json.parseToJsonElement(text).jsonObject
        }
    }

    private suspend fun DefaultWebSocketSession.awaitCloseCode(): Int {
        try {
            kotlinx.coroutines.withTimeout(10_000) {
                for (frame in incoming) { /* 消费直至服务端关闭 */ }
            }
        } catch (_: Exception) { }
        val reason = closeReason.await()
        reason.shouldNotBeNull()
        return reason.code.toInt()
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    // ---------- H07 端到端：一键停用 → 断 WS / 停 Webhook / 拒新写 / 已完成不回滚 ----------

    @Test
    fun `one click disable cuts ws stops webhook rejects writes and keeps completed results`() = runBlocking {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 待投递事件先落（投递行 pending）；WS 连接建立并同步
            stack.pendingWebhookDelivery()
            var closed = 0
            client.webSocket(
                path = "/ws/agent/v1",
                request = { header(HttpHeaders.Authorization, "Bearer ${stack.tokenA1}") },
            ) {
                syncProbe()

                // 并发竞争：线程 T1 经真实 HTTP 路由用凭证 1 写消息，主线程一键停用全部凭证
                var outcome: Pair<Int, String>? = null
                val writer = Thread {
                    kotlinx.coroutines.runBlocking {
                        val response = client.sendAgentMessage(stack.tokenA1, stack.accountB)
                        outcome = response.status.value to response.bodyAsText()
                    }
                }
                writer.start()
                val disabledCount = stack.credentials.disableAllForAccount(stack.accountA, now = UtcClock.now())
                writer.join()

                // 停用即时断链（H07）：WS 经失效总线立即 4403
                closed = awaitCloseCode()
                disabledCount shouldBe 2

                // 并发写入恰一种结局：先提交则已完成结果不回滚（200），先停用则 OCH-2004 拒绝
                val (status, body) = outcome!!
                val writeCompleted = status == HttpStatusCode.OK.value
                if (!writeCompleted) {
                    status shouldBe HttpStatusCode.Unauthorized.value
                    errorCode(body) shouldBe "OCH-2004"
                }

                // 拒绝新写：同账号另一份已停用凭证经标准写管线 OCH-2004
                val rejected = client.sendAgentMessage(stack.tokenA2, stack.accountB)
                rejected.status shouldBe HttpStatusCode.Unauthorized
                errorCode(rejected.bodyAsText()) shouldBe "OCH-2004"

                // 停 Webhook：凭证全停用后 dispatchDue 不选取任何投递（H07 选取前提）
                val dispatchService = WebhookDeliveryService(
                    db = stack.db,
                    transport = { _, _ -> WebhookTransportResult(true) },
                    signer = stack.signer,
                    backoffBaseSeconds = 30,
                )
                dispatchService.dispatchDue(UtcClock.now()) shouldBe 0

                // 真人不受影响：设备会话写路径照常（凭证作用域隔离，T-P2-04 先例）
                val deviceWrite = client.sendAppMessage(stack.deviceTokenA, stack.accountB)
                deviceWrite.status shouldBe HttpStatusCode.OK

                // 审计保留全部来源（H06）：全部审计行的 source 与凭证 ID 均非空；认证阶段的
                // 停用拒绝无已认证身份，按 D-A-026 不产生审计行（不会出现 OCH-2004 审计行）
                stack.db.connection.prepareStatement(
                    "SELECT endpoint, result, source, credential_id FROM api_request " +
                        "ORDER BY occurred_at, rowid",
                ).use { statement ->
                    statement.executeQuery().use { rs ->
                        val rows = mutableListOf<Triple<String, String, String>>()
                        while (rs.next()) {
                            rs.getString("credential_id").shouldNotBeNull()
                            rs.getString("source").shouldNotBeNull()
                            rows.add(Triple(rs.getString("endpoint"), rs.getString("result"), rs.getString("source")))
                        }
                        rows.none { it.second == "OCH-2004" } shouldBe true
                        // 并发写入先提交则恰一行 ok 审计（凭证 ID 落库）；先停用则无此行
                        (rows.count { it.first == "POST /api/agent/v1/messages" && it.second == "ok" } ==
                            (if (writeCompleted) 1 else 0)) shouldBe true
                        // 设备会话写入审计行：ok 且 source=app
                        rows.any {
                            it.first == "POST /api/app/v1/messages" && it.second == "ok" && it.third == "app"
                        } shouldBe true
                    }
                }

                // 已完成结果不回滚：若并发写入先提交，消息行保留且 source/credential 落库
                if (writeCompleted) {
                    stack.db.connection.prepareStatement(
                        "SELECT COUNT(*) FROM message WHERE source = 'agent' AND credential_id IS NOT NULL",
                    ).use { statement ->
                        statement.executeQuery().use { rs ->
                            rs.next()
                            (rs.getLong(1) >= 1L) shouldBe true
                        }
                    }
                }
            }
            closed shouldBe 4403
        }
    }
}
