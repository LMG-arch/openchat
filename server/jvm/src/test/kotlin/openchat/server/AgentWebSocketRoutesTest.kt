package openchat.server

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.websocket.CloseReason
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
import openchat.contracts.model.EventEnvelope
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.event.AgentEventPullService
import openchat.core.event.EventRow
import openchat.core.event.EventService
import openchat.core.event.WebhookEnvelopeSigner
import openchat.core.event.WebhookSignature
import openchat.core.event.WsConnectionRegistry
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.wire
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
 * `/ws/agent/v1` Agent 实时事件流路由测试（T-P2-07 / FG-16 / CT-16 / CHG-006）。
 *
 * 判据锚点（计划书 T-P2-07：断线恢复不丢事件；凭证吊销立即断开）：
 * - 认证：缺凭证 / 未知令牌 4401；已吊销 / 停用令牌 4403（CHG-006 关闭码口径）；
 * - 补拉：pull 控制帧 → 升序信封帧（真实 EC 密钥逐帧验签）+ pull_complete；
 *   显式 limit 超 CFG-19 → OCH-5005 错误帧且连接保持；
 * - 连接数（CFG-33）：超限新连接 4429 关闭，已有连接不受影响；
 * - 吊销断链（H07）：连接中途吊销立即 4403 断开；
 * - 断线恢复不丢事件：断线期间追加的事件在重连 pull 后全部补齐；
 * - 在线期实时推送：连接建立后新事件按游标增量推送（at-least-once 信封帧）。
 */
class AgentWebSocketRoutesTest {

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

    /**
     * 一个已就绪的测试环境：种子身份、账号、Agent 凭证（凭证服务与路由共用同一失效总线，
     * H07 断链经总线传播）、真实 EC 签名密钥对。
     */
    private inner class Stack {
        val db: SqliteDatabase
        val bus = CredentialInvalidationBus()
        val credentials: AgentCredentialService
        val events: EventService
        val accountId: String
        val credentialId: String
        val token: String
        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val signer: WebhookEnvelopeSigner = WebhookSignature.signerFor(keyPair.private)

        init {
            val dir = Path.of("build", "test-data", "wsroutes-${System.nanoTime()}").toAbsolutePath()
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
            accountId = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            credentials = AgentCredentialService(db, bus)
            events = EventService(db)
            // 以真实时钟签发（认证校验用当前时间，固定 t0 会即刻过期）
            val issued = credentials.issue(
                accountId, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            )
            credentialId = issued.credential.credentialId
            token = issued.token
        }

        fun appendEvent(payload: String? = null): EventRow = db.transaction { connection ->
            events.append(
                connection, EventType.MESSAGE_CREATED, accountId, Source.AGENT,
                "message", UuidV7.generate(), listOf(accountId), payload = payload, now = t0,
            ).first()
        }

        /** 以测试部署装配 WS 路由（CFG-19=2 / CFG-33=2 便于断言；推送间隔可注入）。 */
        var lastRegistry: WsConnectionRegistry? = null

        fun install(test: ApplicationTestBuilder, livePollMillis: Long = 50) {
            val registry = WsConnectionRegistry(2, bus).also { lastRegistry = it }
            test.application {
                install(ServerWebSockets) {
                    pingPeriod = 30.seconds
                    timeout = 60.seconds
                }
                routing {
                    agentWebSocketRoutes(
                        agentCredentials = credentials,
                        registry = registry,
                        pullService = AgentEventPullService(events, pullMaxCount = 2),
                        events = events,
                        signer = signer,
                        retryAfterSeconds = 10,
                        livePollMillis = livePollMillis,
                        protectionBus = ResourceProtectionBus(),
                    )
                }
            }
        }
    }

    private fun Stack.client(test: ApplicationTestBuilder): HttpClient =
        test.createClient { install(WebSockets) }

    /** 发起带认证的 WS 连接（握手 Authorization: Bearer，CHG-006）。 */
    private suspend fun Stack.ws(
        client: HttpClient,
        tokenValue: String = token,
        block: suspend DefaultWebSocketSession.() -> Unit,
    ) {
        client.webSocket(
            path = "/ws/agent/v1",
            request = { header(HttpHeaders.Authorization, "Bearer $tokenValue") },
        ) { block() }
    }

    /** 已建立会话的同步标记：发一个 pull 并等待 pull_complete（服务端登记完成后才可达）。 */
    private suspend fun DefaultWebSocketSession.syncProbe(cursor: Long = 0L): JsonObject {
        send(Frame.Text("""{"kind":"pull","cursor":$cursor}"""))
        return readControlFrame()
    }

    /** 读下一个控制帧（pull_complete / error）。 */
    private suspend fun DefaultWebSocketSession.readControlFrame(): JsonObject =
        withTimeout(5_000) {
            var text: String? = null
            while (text == null) {
                val frame = incoming.receive()
                if (frame is Frame.Text && !frame.readText().contains("event_id")) text = frame.readText()
            }
            Json.parseToJsonElement(text).jsonObject
        }

    /** 读下一个事件信封帧并反序列化为契约 DTO。 */
    private suspend fun DefaultWebSocketSession.readEnvelope(): EventEnvelope =
        withTimeout(5_000) {
            var text: String? = null
            while (text == null) {
                val frame = incoming.receive()
                if (frame is Frame.Text && frame.readText().contains("event_id")) text = frame.readText()
            }
            Json.decodeFromString(EventEnvelope.serializer(), text)
        }

    /** 读到服务端关闭并取关闭码（CHG-006 关闭码口径断言）。 */
    private suspend fun DefaultWebSocketSession.awaitCloseCode(): Int {
        try {
            for (frame in incoming) { /* 消费直至服务端关闭 */ }
        } catch (_: Exception) { }
        val reason: CloseReason? = closeReason.await()
        reason.shouldNotBeNull()
        return reason.code.toInt()
    }

    private fun EventEnvelope.signedIdentity(): WebhookSignature.SignedIdentity = WebhookSignature.SignedIdentity(
        eventId = eventId, eventType = eventType, eventVersion = eventVersion, serverId = serverId,
        occurredAt = occurredAt, serverCursor = serverCursor, recipientAccountId = recipientAccountId,
        actorAccountId = actorAccountId, source = source.wire(), resourceType = resourceType,
        resourceId = resourceId, traceId = traceId,
    )

    // ---------- 认证（CHG-006 关闭码） ----------

    @Test
    fun `缺凭证与未知令牌握手以 4401 关闭`() = runBlocking {
        val stack = Stack()
        testApplication {
            stack.install(this)
            val client = stack.client(this)

            var closed1 = 0
            stack.ws(client, tokenValue = "") { closed1 = awaitCloseCode() }
            var closed2 = 0
            stack.ws(client, tokenValue = "unknown-token") { closed2 = awaitCloseCode() }
            closed1 shouldBe 4401
            closed2 shouldBe 4401
        }
    }

    @Test
    fun `已吊销令牌握手以 4403 关闭`() = runBlocking {
        val stack = Stack()
        testApplication {
            stack.install(this)
            val client = stack.client(this)

            stack.credentials.revoke(stack.credentialId, now = UtcClock.now())
            var closed = 0
            stack.ws(client) { closed = awaitCloseCode() }
            closed shouldBe 4403
        }
    }

    // ---------- 补拉（FG-16 游标恢复 + CFG-19 上限 + 验签） ----------

    @Test
    fun `pull 补拉返回升序信封帧并逐帧验签通过，pull_complete 汇报游标`() = runBlocking {
        val stack = Stack()
        val first = stack.appendEvent()
        val second = stack.appendEvent()
        testApplication {
            stack.install(this)
            val client = stack.client(this)

            stack.ws(client) {
                send(Frame.Text("""{"kind":"pull","cursor":0}"""))
                val envelope1 = readEnvelope()
                val envelope2 = readEnvelope()
                envelope1.eventId shouldBe first.eventId
                envelope1.serverCursor shouldBe first.serverSeq
                envelope2.eventId shouldBe second.eventId

                val complete = readControlFrame()
                complete["kind"]!!.jsonPrimitive.content shouldBe "pull_complete"
                complete["cursor"]!!.jsonPrimitive.content.toLong() shouldBe second.serverSeq
                complete["delivered"]!!.jsonPrimitive.content.toInt() shouldBe 2

                // 每帧信封以服务器身份私钥签名（真实 EC 密钥验签，D-A-047 同口径）
                val now = java.time.Instant.now().epochSecond
                listOf(envelope1, envelope2).forEach { envelope ->
                    WebhookSignature.verify(
                        stack.keyPair.public, envelope.signedIdentity(), envelope.signature, now,
                    ) shouldBe true
                }
            }
        }
    }

    @Test
    fun `显式 limit 超 CFG-19 返回 OCH-5005 错误帧且连接保持可用`() = runBlocking {
        val stack = Stack()
        stack.appendEvent()
        testApplication {
            stack.install(this)
            val client = stack.client(this)

            stack.ws(client) {
                send(Frame.Text("""{"kind":"pull","cursor":0,"limit":3}"""))
                val error = readControlFrame()
                error["kind"]!!.jsonPrimitive.content shouldBe "error"
                error["code"]!!.jsonPrimitive.content shouldBe "OCH-5005"
                error["retryable"]!!.jsonPrimitive.content shouldBe "true"
                error["backoff_seconds"]!!.jsonPrimitive.content.toInt() shouldBe 10

                // 连接未断开：上限内的后续 pull 正常工作
                syncProbe(cursor = 0L)["kind"]!!.jsonPrimitive.content shouldBe "pull_complete"
            }
        }
    }

    // ---------- 连接数限制（CFG-33） ----------

    @Test
    fun `连接数超限新连接以 4429 关闭且已有连接不受影响`() = runBlocking {
        val stack = Stack()
        testApplication {
            stack.install(this)
            // CFG-33 满额（2/2）：直接预填注册表——持有连接的计数 / 配额释放 / 不踢已有连接
            // 语义由 core 层 AgentWebSocketGatewayTest 端到端覆盖，路由层只证明超限拒绝路径
            stack.lastRegistry!!.register(stack.accountId, stack.credentialId, "pre-conn-1") {}
            stack.lastRegistry!!.register(stack.accountId, stack.credentialId, "pre-conn-2") {}
            val client = stack.client(this)

            var rejected = 0
            var errorDetail = ""
            stack.ws(client) {
                errorDetail = incoming.receiveCatching().getOrNull()?.let { frame ->
                    if (frame is Frame.Text) frame.readText() else ""
                } ?: ""
                rejected = awaitCloseCode()
            }
            rejected shouldBe 4429
            errorDetail.contains("OCH-5003") shouldBe true
            // 预填连接未被本次拒绝影响（不踢已有连接）
            stack.lastRegistry!!.connectionsForAccount(stack.accountId).map { it.connectionId } shouldBe
                listOf("pre-conn-1", "pre-conn-2")
        }
    }

    // ---------- 吊销断链（H07） ----------

    @Test
    fun `连接中途吊销凭证立即以 4403 断开`() = runBlocking {
        val stack = Stack()
        testApplication {
            stack.install(this)
            val client = stack.client(this)

            var closed = 0
            stack.ws(client) {
                syncProbe() // 服务端已登记连接，失效总线可达
                stack.credentials.revoke(stack.credentialId, now = UtcClock.now())
                closed = awaitCloseCode()
            }
            closed shouldBe 4403
        }
    }

    // ---------- 断线恢复不丢事件（计划书 T-P2-07 判据） ----------

    @Test
    fun `断线期间追加的事件在重连 pull 后全部补齐`() = runBlocking {
        val stack = Stack()
        val before = stack.appendEvent()
        testApplication {
            stack.install(this)
            val client = stack.client(this)

            // 第一条连接：收完存量并记录游标后主动断开
            var cursorAtDisconnect = 0L
            stack.ws(client) {
                send(Frame.Text("""{"kind":"pull","cursor":0}"""))
                val envelope = readEnvelope()
                envelope.eventId shouldBe before.eventId
                cursorAtDisconnect = readControlFrame()["cursor"]!!.jsonPrimitive.content.toLong()
            }

            // 断线期间服务端继续产生事件
            val missed1 = stack.appendEvent()
            val missed2 = stack.appendEvent()

            // 重连：从断线游标补拉，全部补齐不丢事件
            stack.ws(client) {
                send(Frame.Text("""{"kind":"pull","cursor":$cursorAtDisconnect}"""))
                readEnvelope().eventId shouldBe missed1.eventId
                readEnvelope().eventId shouldBe missed2.eventId
                readControlFrame()["delivered"]!!.jsonPrimitive.content.toInt() shouldBe 2
            }
        }
    }

    // ---------- 在线期实时推送 ----------

    @Test
    fun `在线期新事件按游标增量推送（at-least-once 信封帧）`() = runBlocking {
        val stack = Stack()
        testApplication {
            stack.install(this, livePollMillis = 50)
            val client = stack.client(this)

            stack.ws(client) {
                syncProbe() // 已登记；推送起点 = 建立时刻最大序号
                val appended = stack.appendEvent()
                val envelope = readEnvelope()
                envelope.eventId shouldBe appended.eventId
                envelope.serverCursor shouldBe appended.serverSeq
                // 信封字段集与 Webhook 同构（H20）：同一事件 ID 同一去重键
                envelope.recipientAccountId shouldBe stack.accountId
            }
        }
    }

    // ---------- 协议错误（CHG-006 关闭码 4400） ----------

    @Test
    fun `未知 kind 控制帧以 4400 关闭`() = runBlocking {
        val stack = Stack()
        testApplication {
            stack.install(this)
            val client = stack.client(this)

            var closed = 0
            stack.ws(client) {
                send(Frame.Text("""{"kind":"subscribe","topic":"x"}"""))
                val error = readControlFrame()
                error["kind"]!!.jsonPrimitive.content shouldBe "error"
                closed = awaitCloseCode()
            }
            closed shouldBe 4400
        }
    }
}
