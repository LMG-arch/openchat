package openchat.server

import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.error.OchErrorCode
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.ConversationListReadModel
import openchat.core.conversation.ConversationService
import openchat.core.event.AgentEventPullService
import openchat.core.event.AgentSubscriptionService
import openchat.core.event.EventService
import openchat.core.event.WebhookDeliveryService
import openchat.core.event.WebhookTransportResult
import openchat.core.event.WsConnectionRegistry
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.message.ConversationSyncService
import openchat.core.message.MessageLifecycleService
import openchat.core.message.MessageService
import openchat.core.message.ReadPositionService
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration.Companion.seconds

/**
 * 开放接口契约测试集（T-P2-12 / 计划书第 7.3 节：契约测试 CT-08 / CT-09 / CT-15 / CT-16 /
 * CT-21；规格 1105 行「开放接口契约测试：新旧版本、未知字段、错误格式、限流和兼容」）。
 *
 * 五个维度的判据锚点（此前各 T 任务只在其路由测试内逐点覆盖，本测试集把跨面的契约纪律
 * 收拢为独立验收面，任一面漂移即在此失败）：
 * - **新旧版本**（手册 2.3）：`X-Openchat-Api-Version` 头缺失或与路径主版本不一致 →
 *   OCH-4003 拒绝，不静默降级（App / Agent 两面同口径）；契约演进本身（additive /
 *   breaking 判定）由 tests/contract DiffTest 守卫；
 * - **未知字段**（手册 2.9 / OpenchatJson ignoreUnknownKeys）：请求体携带未来版本新字段
 *   必须接受（接收方永不为新字段失败，前向兼容强制）；缺必填字段 → OCH-1007 统一封装；
 * - **错误格式**（手册 2.4 / 2.5）：一切失败响应 = data 恒 JSON null + meta（request_id /
 *   api_version）+ error（OCH- 编码 / 稳定文案 / doc_url）三段结构字段恒在场，HTTP 状态
 *   与错误码登记映射一致；成功响应 error 恒 null；
 * - **双通道同一性**（CT-15 / CT-16 / H20 / 手册 2.11）：同一事件经 Webhook 投递与 WS
 *   推送到达同一接收账号，event_id / event_type / event_version / server_cursor 完全
 *   一致（接收方按 event_id 去重的契约前提）；
 * - **能力对等**（CT-21 / R06 / 手册 2.12）：同一领域操作经 App 面与 Agent 面调用，成功
 *   响应模型字段一致（仅 source 标注按真实调用面取值）、历史读完全一致、同一违规的
 *   错误码一致；唯一登记的不对称是入口认证类别（Agent 面不回退设备会话，D-A-056）。
 */
class OpenInterfaceContractTest {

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
     * 双入口测试环境：关系已建立的甲（设备会话走 App 面）与乙（Agent 凭证走 Agent 面 +
     * Webhook 订阅），装配 = 生产装配形态（D-A-056 双管线：共享幂等 / 审计 / 限流口径，
     * 差异只在认证适配层）。
     */
    private inner class Stack {
        val db: SqliteDatabase
        val bus = CredentialInvalidationBus()
        val credentials: AgentCredentialService
        val deviceToken: String
        val agentToken: String
        val accountA: String
        val accountB: String
        /** Webhook 传输捕获（双通道同一性用：dispatchDue 后投递体落在此处）。 */
        val webhookBodies = ConcurrentLinkedQueue<String>()
        val deliveries: WebhookDeliveryService

        init {
            val dir = Path.of("build", "test-data", "contract-${System.nanoTime()}").toAbsolutePath()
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
            // 真实时钟签发（认证校验用当前时间，固定 t0 会即刻过期——KI-006 同类纪律）
            deviceToken = DeviceSessionService(db).issue(
                accountA, deviceId = "contract-test-device", sessionTtlSeconds = 3_600, now = UtcClock.now(),
            ).accessToken
            credentials = AgentCredentialService(db, bus)
            agentToken = credentials.issue(
                accountB, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            deliveries = WebhookDeliveryService(
                db = db,
                transport = { _, body ->
                    webhookBodies.add(body)
                    WebhookTransportResult(true, "")
                },
                signer = { _, _ -> "test-signature" },
                backoffBaseSeconds = 30,
            )
        }

        /** 乙的 Webhook 订阅（只订阅 message.created，CK-04 封闭清单内）。 */
        fun subscribeWebhook() {
            AgentSubscriptionService(db).create(
                accountId = accountB,
                channel = "webhook",
                targetConfig = """{"url":"https://callback.test/callback"}""",
                eventTypes = listOf("message.created"),
                now = t0,
            )
        }

        /** 双入口装配（共享幂等 / 审计 / 限流口径，D-A-056 双管线生产形态）。 */
        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val fullResolver = CallerAuthResolver(credentials, DeviceSessionService(db))
            val agentResolver = CallerAuthResolver(credentials, DeviceSessionService(db), agentOnly = true)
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
                routing {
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
                }
            }
            return test.createClient { }
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.postJson(
        path: String,
        token: String,
        body: String,
        idempotencyKey: String = "ct-${System.nanoTime()}",
        version: String = "v1",
        bearerForm: Boolean = false,
    ): HttpResponse = post(path) {
        // bearerForm = true 时按契约 securitySchemes 标准形态传头（RFC 6750），
        // 同时锁定 D-A-060 的前缀剥离契约；缺省裸令牌（既有调用面口径）
        header(HttpHeaders.Authorization, if (bearerForm) "Bearer $token" else token)
        header("X-Openchat-Api-Version", version)
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.getJson(
        path: String,
        token: String,
        version: String = "v1",
        bearerForm: Boolean = false,
    ): HttpResponse = get(path) {
        header(HttpHeaders.Authorization, if (bearerForm) "Bearer $token" else token)
        if (version.isNotEmpty()) header("X-Openchat-Api-Version", version)
    }

    private fun rootOf(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    private fun errorOf(body: String): JsonObject = rootOf(body)["error"]!!.jsonObject

    private fun messageBody(toAccountId: String, content: String, extra: String = "") =
        """{"to_account_id":"$toAccountId","content":"$content"$extra}"""

    // ---------- 维度一：新旧版本（手册 2.3 版本门，App / Agent 两面同口径） ----------

    @Test
    fun `version header mismatch or missing is rejected och 4003 on both faces`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 头与路径主版本不一致（v2）：两面同样拒绝
            for (path in listOf("/api/app/v1/conversations", "/api/agent/v1/conversations")) {
                val mismatched = client.getJson(path, stack.deviceToken, version = "v2")
                errorOf(mismatched.bodyAsText())["code"]!!.jsonPrimitive.content shouldBe "OCH-4003"
            }
            // 头缺失：同样拒绝（不静默降级到任何「缺省版本」）
            val missing = client.get("/api/app/v1/conversations") {
                header(HttpHeaders.Authorization, stack.deviceToken)
            }
            errorOf(missing.bodyAsText())["code"]!!.jsonPrimitive.content shouldBe "OCH-4003"
        }
    }

    // ---------- 维度二：未知字段（手册 2.9 前向兼容强制） ----------

    @Test
    fun `unknown request fields are accepted and missing required fields rejected with unified envelope`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 未来版本新增的请求字段必须被接收方忽略（接收方永不为新字段失败，手册 2.9）
            val withFutureField = client.postJson(
                "/api/app/v1/messages",
                stack.deviceToken,
                messageBody(stack.accountB, "带未来字段的消息", extra = ""","unknown_future_field":123"""),
            )
            withClue(withFutureField.bodyAsText()) { withFutureField.status.value shouldBe 200 }
            val data = rootOf(withFutureField.bodyAsText())["data"]!!.jsonObject
            data["source"]!!.jsonPrimitive.content shouldBe "app"

            // 缺必填字段：统一三段封装 OCH-1001（parseJsonBody：缺失 / 畸形 / 类型不符
            // 映射 OCH-1001 / OCH-1007，输入门在认证之前，D-A-037 口径）
            val missing = client.postJson(
                "/api/app/v1/messages",
                stack.deviceToken,
                """{"to_account_id":"${stack.accountB}"}""",
            )
            errorOf(missing.bodyAsText())["code"]!!.jsonPrimitive.content shouldBe "OCH-1001"
        }
    }

    // ---------- 维度三：错误格式（手册 2.4 / 2.5 统一三段封装） ----------

    @Test
    fun `every error response carries the unified three segment envelope with registered codes`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 五类登记错误：认证 / 查询白名单 / 游标验签 / 版本门 / 输入结构。
            // 统一断言三段结构与错误码字典单点映射（HTTP 状态不逐路由漂移）。
            val cases: List<Pair<HttpResponse, String>> = listOf(
                // 无凭证读（App 面，缺 Authorization，OCH-2001）
                client.get("/api/app/v1/conversations") {
                    header("X-Openchat-Api-Version", "v1")
                } to "OCH-2001",
                // 未登记查询参数（OCH-1005）
                client.getJson("/api/app/v1/conversations?bogus_filter=1", stack.deviceToken)
                    to "OCH-1005",
                // 伪造游标（HMAC 验签失败 OCH-4004）
                client.getJson("/api/app/v1/conversations?cursor=forger-made-this", stack.deviceToken)
                    to "OCH-4004",
                // 版本门（头与路径主版本不一致 OCH-4003）
                client.getJson("/api/agent/v1/conversations", stack.agentToken, version = "v9")
                    to "OCH-4003",
            )
            for ((response, expectedCode) in cases) {
                val root = rootOf(response.bodyAsText())
                val error = root["error"]!!.jsonObject
                // 三段结构字段恒在场：data 恒 JSON null、meta、error
                root["data"] shouldBe JsonNull
                root["meta"]!!.jsonObject["request_id"]!!.jsonPrimitive.content shouldMatch
                    "[0-9a-f-]{36}"
                root["meta"]!!.jsonObject["api_version"]!!.jsonPrimitive.content shouldBe "v1"
                error["code"]!!.jsonPrimitive.content shouldBe expectedCode
                error["message"]!!.jsonPrimitive.content.isNotBlank() shouldBe true
                error["doc_url"]!!.jsonPrimitive.content shouldBe
                    "contracts/generated/docs/api/errors.md#${expectedCode.lowercase()}"
                // HTTP 状态与错误码登记映射一致
                response.status.value shouldBe OchErrorCode.valueOf(
                    expectedCode.replace("-", "_"),
                ).httpStatus
            }
        }
    }

    @Test
    fun `success envelope keeps error as json null and data present`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val sent = client.postJson(
                "/api/app/v1/messages", stack.deviceToken, messageBody(stack.accountB, "三段封装"),
            )
            withClue(sent.bodyAsText()) { sent.status.value shouldBe 200 }
            val root = rootOf(sent.bodyAsText())
            // 三段结构字段恒在场：data 承载资源对象、error 恒 JSON null（手册 2.4）
            root["error"] shouldBe JsonNull
            root["data"]!!.jsonObject.keys.containsAll(setOf("message_id", "conversation_id", "source"))
            root["meta"]!!.jsonObject["api_version"]!!.jsonPrimitive.content shouldBe "v1"
        }
    }

    // ---------- 维度四：双通道同一性（CT-15 / CT-16 / H20 / 手册 2.11） ----------

    @Test
    fun `same event reaches webhook and ws channels with identical envelope identity`() {
        val stack = Stack()
        stack.subscribeWebhook()
        val events = EventService(stack.db)
        testApplication {
            install(ServerWebSockets) {
                pingPeriod = 30.seconds
                timeout = 60.seconds
            }
            routing {
                agentWebSocketRoutes(
                    agentCredentials = stack.credentials,
                    registry = WsConnectionRegistry(2, stack.bus),
                    pullService = AgentEventPullService(events, pullMaxCount = 50),
                    events = events,
                    signer = { _, _ -> "test-signature" },
                    retryAfterSeconds = 10,
                    livePollMillis = 50,
                    protectionBus = ResourceProtectionBus(),
                )
            }
            val client = stack.install(this)
            val wsClient = createClient { install(WebSockets) }

            // 乙的 Agent 经 WS 连接（先 pull 同步到当前位点，同步点后均为实时推送）
            var wsEnvelope: JsonObject? = null
            wsClient.webSocket(
                path = "/ws/agent/v1",
                request = { header(HttpHeaders.Authorization, "Bearer ${stack.agentToken}") },
            ) {
                send(Frame.Text("""{"kind":"pull","cursor":0}"""))
                while (true) {
                    val frame = withTimeout(5_000) { incoming.receive() }
                    if (frame !is Frame.Text) continue
                    if (!frame.readText().contains("event_id")) break // pull_complete
                }
                // 甲发送（App 面，真实写管线；事件 fanout 给甲乙双方，乙有 Webhook 订阅行）
                val sent = client.postJson(
                    "/api/app/v1/messages", stack.deviceToken,
                    messageBody(stack.accountB, "双通道同一性"),
                )
                withClue(sent.bodyAsText()) { sent.status.value shouldBe 200 }

                // WS 实时推送帧（at-least-once）
                while (wsEnvelope == null) {
                    val frame = withTimeout(5_000) { incoming.receive() }
                    if (frame is Frame.Text && frame.readText().contains("event_id")) {
                        val obj = Json.parseToJsonElement(frame.readText()).jsonObject
                        if (obj["event_type"]!!.jsonPrimitive.content == "message.created") {
                            wsEnvelope = obj
                        }
                    }
                }
            }

            // Webhook 通道：投递行由同一写事务 fanout 产生，dispatchDue 推进投递并捕获信封
            stack.deliveries.dispatchDue(now = UtcClock.now())
            stack.webhookBodies.isNotEmpty() shouldBe true
            val webhookEnvelope =
                Json.parseToJsonElement(stack.webhookBodies.poll()).jsonObject

            // H20 / 手册 2.11：双通道同一事件的身份字段完全一致（接收方按 event_id 去重的契约前提）
            val ws = wsEnvelope.shouldNotBeNull()
            ws["event_id"]!!.jsonPrimitive.content shouldBe
                webhookEnvelope["event_id"]!!.jsonPrimitive.content
            ws["event_type"]!!.jsonPrimitive.content shouldBe
                webhookEnvelope["event_type"]!!.jsonPrimitive.content
            ws["event_version"]!!.jsonPrimitive.content.toLong() shouldBe
                webhookEnvelope["event_version"]!!.jsonPrimitive.content.toLong()
            ws["server_cursor"]!!.jsonPrimitive.content.toLong() shouldBe
                webhookEnvelope["server_cursor"]!!.jsonPrimitive.content.toLong()
            ws["actor_account_id"]!!.jsonPrimitive.content shouldBe
                webhookEnvelope["actor_account_id"]!!.jsonPrimitive.content
        }
    }

    // ---------- 维度五：能力对等差分（CT-21 / R06 / 手册 2.12） ----------

    @Test
    fun `agent face and app face share domain results error codes and read models`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 同一会话两条消息：甲走 App 面（设备会话）、乙走 Agent 面（Agent 凭证，
            // Bearer 标准形态头——同时锁定 D-A-060 前缀剥离）
            val appSend = client.postJson(
                "/api/app/v1/messages", stack.deviceToken, messageBody(stack.accountB, "来自 App 面"),
            )
            withClue(appSend.bodyAsText()) { appSend.status.value shouldBe 200 }
            val agentSend = client.postJson(
                "/api/agent/v1/messages", stack.agentToken, messageBody(stack.accountA, "来自 Agent 面"),
                bearerForm = true,
            )
            withClue(agentSend.bodyAsText()) { agentSend.status.value shouldBe 200 }
            val agentSource =
                rootOf(agentSend.bodyAsText())["data"]!!.jsonObject["source"]!!.jsonPrimitive.content
            agentSource shouldBe "agent"

            // 双面历史读完全一致（同一领域服务同一读模型，差异只在入口认证）——以服务端序号排序
            val conversationId = conversationIdOf(stack)
            val appHistory = client.getJson(
                "/api/app/v1/conversations/$conversationId/messages?limit=50", stack.deviceToken,
            )
            val agentHistory = client.getJson(
                "/api/agent/v1/conversations/$conversationId/messages?limit=50", stack.agentToken,
                bearerForm = true,
            )
            appHistory.status.value shouldBe 200
            agentHistory.status.value shouldBe 200
            fun items(body: String) = rootOf(body)["data"]!!.jsonObject["items"]!!.jsonArray
                .map { it.jsonObject }
                .map { it["server_seq"]!!.jsonPrimitive.content to it["content"]!!.jsonPrimitive.content }
            items(appHistory.bodyAsText()) shouldBe items(agentHistory.bodyAsText())
            items(appHistory.bodyAsText()).size shouldBe 2

            // 同一违规 → 同一登记错误码（双面同一错误码字典）：未登记查询参数 OCH-1005
            val appViolation = client.getJson("/api/app/v1/conversations?bogus=1", stack.deviceToken)
            val agentViolation = client.getJson("/api/agent/v1/conversations?bogus=1", stack.agentToken)
            errorOf(appViolation.bodyAsText())["code"]!!.jsonPrimitive.content shouldBe "OCH-1005"
            errorOf(agentViolation.bodyAsText())["code"]!!.jsonPrimitive.content shouldBe "OCH-1005"
        }
    }

    /** 会话 ID：direct_created 事件的 resourceId（事件流来自真实调用路径，不做额外播种）。 */
    private fun conversationIdOf(stack: Stack): String =
        EventService(stack.db).eventsAfter(stack.accountA, 0L, 100)
            .first { it.eventType == "conversation.direct_created" }.resourceId
}
