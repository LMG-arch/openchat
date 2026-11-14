package openchat.server

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.auth.DeviceSessionService
import openchat.core.event.AgentEventPullService
import openchat.core.event.EventService
import openchat.core.event.WsConnectionRegistry
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.ResourceProtectionEventWriter
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 资源保护限流完整实现验收（T-P5-03 / H11 / 手册 2.10）。
 *
 * 判据锚点（计划书 T-P5-03：「阈值对所有账号一致；触发返回可重试错误与退避」；
 * 手册 2.10 五类触发时必须：返回 OCH-5xxx、给出建议退避、写入资源保护事件、
 * 在 meta.rate_limit 回填限额；禁止静默丢弃、禁止按账号类型分档）：
 * - **速率（OCH-5001 / CFG-31）**：超限 429 + retryable=true + retry_after_seconds（CFG-35）
 *   + meta.rate_limit（limit / remaining / reset_after_seconds / retry_after_seconds 全量回填）
 *   + error.resource_protection_triggered 事件行恰一行（不静默丢弃）；
 * - **阈值一致性（H11）**：真人账号与 AI 账号共用同一限流配置，逐账号独立窗口但
 *   触发阈值完全一致，AI 账号触发同样落资源保护事件（无分档、不用于阻断对话链）；
 * - **媒体大小（OCH-5002 / CFG-11）与存储上限（OCH-5004 / CFG-32）**：领域异常携带
 *   登记限额，meta.rate_limit 回填该限额；按冻结契约 retryable=false（413，整改
 *   请求本身——缩小文件或清理存储——后才可成功，非时间退避可恢复），建议退避字段
 *   不出现；触发事件行 kind=media_size / storage；
 * - **WS 连接数（OCH-5003 / CFG-33）与补拉（OCH-5005 / CFG-19）**：WS 面触发源经
 *   同一资源保护总线落事件行（连接数 4429 关闭前、补拉错误帧前先落事实）；
 * - **传输层受理门（认证前触发）**：无已认证身份 → 无归属账号 → 不落事件行，
 *   与 D-A-026 认证失败不产生审计行同一口径（媒体 Content-Length 预检面）。
 */
class ResourceProtectionTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val t0 = "2026-11-14T09:00:00.000Z"

    /** 测试上限：单文件 64 KB / 语音 2 s / 单账号 128 KB（CFG-11 / CFG-12 / CFG-32）。 */
    private val limits = MediaServiceLimits(65536, 2, 131072)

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

    private inner class Stack(private val rateLimitPerMinute: Int = 1000) {
        val db: SqliteDatabase
        val bus = CredentialInvalidationBus()
        val credentials: AgentCredentialService
        val events: EventService
        val accountHuman: String
        val accountAi: String
        val deviceTokenHuman: String
        val agentTokenHuman: String
        val agentTokenAi: String
        val mediaDir: Path = Path.of("build", "test-data", "protection-${System.nanoTime()}-media")
            .toAbsolutePath().also { Files.createDirectories(it) }
        val keyPair = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        /** 生产装配口径的资源保护总线：事件写入器订阅 + 测试记录监听（Main.kt 同构）。 */
        val protectionBus = ResourceProtectionBus()
        val recordedTriggers = java.util.concurrent.CopyOnWriteArrayList<ResourceProtectionBus.ProtectionTriggered>()

        init {
            val dir = Path.of("build", "test-data", "protection-${System.nanoTime()}").toAbsolutePath()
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
            accountHuman = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            accountAi = AccountService(db).create(ActorType.AI, RegisterChannel.AGENT, "ai").accountId
            deviceTokenHuman = DeviceSessionService(db).issue(
                accountHuman, deviceId = "device-protection", sessionTtlSeconds = 3600, now = UtcClock.now(),
            ).accessToken
            credentials = AgentCredentialService(db, bus)
            events = EventService(db)
            agentTokenHuman = credentials.issue(
                accountHuman, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            agentTokenAi = credentials.issue(
                accountAi, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            protectionBus.subscribe { recordedTriggers.add(it) }
            protectionBus.subscribe(ResourceProtectionEventWriter(db, events))
        }

        /** WS 连接表（CFG-33=2；构造期即建，连接数用例直接预填名额，无时序假设）。 */
        val wsRegistry = WsConnectionRegistry(2, bus)

        /** 某账号的资源保护事件行（接收账号 = 被限流账号自身）。 */
        fun protectionRows(accountId: String, kind: String): List<Pair<String, JsonObject>> {
            val rows = mutableListOf<Pair<String, JsonObject>>()
            db.connection.prepareStatement(
                "SELECT payload FROM event WHERE event_type = 'error.resource_protection_triggered' " +
                    "AND recipient_account_id = ? AND resource_type = ? ORDER BY server_seq",
            ).use { statement ->
                statement.setString(1, accountId)
                statement.setString(2, kind)
                statement.executeQuery().use { rs ->
                    while (rs.next()) {
                        rows.add(rs.getString(1) to Json.parseToJsonElement(rs.getString(1)).jsonObject)
                    }
                }
            }
            return rows
        }

        fun install(test: ApplicationTestBuilder, livePollMillis: Long = 50): HttpClient {
            val rateLimiter = RateLimiter(rateLimitPerMinute)
            val appResolver = CallerAuthResolver(credentials, DeviceSessionService(db))
            val agentResolver = CallerAuthResolver(credentials, DeviceSessionService(db), agentOnly = true)
            val media = MediaService(db = db, mediaDir = mediaDir, limits = limits)
            val pipelineFor = { resolver: CallerAuthResolver ->
                WritePipeline(
                    db = db,
                    authResolver = resolver,
                    idempotency = WriteIdempotencyService(db),
                    audit = ApiRequestAuditWriter(),
                    rateLimiter = rateLimiter,
                    protectionBus = protectionBus,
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
                    mediaAppV1(
                        pipeline = pipelineFor(appResolver),
                        rateLimiter = rateLimiter,
                        authResolver = appResolver,
                        media = media,
                        limits = limits,
                        sourceTagEnabled = true,
                    )
                    agentWebSocketRoutes(
                        agentCredentials = credentials,
                        registry = wsRegistry,
                        pullService = AgentEventPullService(events, pullMaxCount = 2),
                        events = events,
                        signer = openchat.core.event.WebhookSignature.signerFor(keyPair.private),
                        retryAfterSeconds = 10,
                        livePollMillis = livePollMillis,
                        protectionBus = protectionBus,
                    )
                    // Agent 面写路由（H11 AI 账号触发面）：媒体入口足够，App 面已挂同实现
                    mediaAgentV1(
                        pipeline = pipelineFor(agentResolver),
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        media = media,
                        limits = limits,
                        sourceTagEnabled = true,
                    )
                }
            }
            return test.createClient { install(WebSockets) }
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.declare(
        token: String,
        byteSize: Long,
        idempotencyKey: String,
    ): io.ktor.client.statement.HttpResponse = post("/api/app/v1/media/uploads") {
        header(HttpHeaders.Authorization, "Bearer $token")
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"media_type":"image","format":"png","byte_size":$byteSize,"width":320,"height":240}""")
    }

    private fun errorOf(body: JsonObject): JsonObject = body["error"]!!.jsonObject
    private fun metaOf(body: JsonObject): JsonObject = body["meta"]!!.jsonObject

    // ---------- 速率（OCH-5001 / CFG-31 / 手册 2.10 全量回填） ----------

    @Test
    fun `速率触发返回可重试错误与退避并回填 meta rate_limit 且事件行恰一行`() = runBlocking {
        val stack = Stack(rateLimitPerMinute = 2)
        testApplication {
            val client = stack.install(this)

            // 窗口内两次写成功
            client.declare(stack.deviceTokenHuman, 100, "r1").status shouldBe HttpStatusCode.OK
            client.declare(stack.deviceTokenHuman, 100, "r2").status shouldBe HttpStatusCode.OK

            // 第三次触发资源保护（OCH-5001）
            val rejected = client.declare(stack.deviceTokenHuman, 100, "r3")
            rejected.status shouldBe HttpStatusCode.TooManyRequests
            val body = Json.parseToJsonElement(rejected.bodyAsText()).jsonObject
            val error = errorOf(body)
            error["code"]!!.jsonPrimitive.content shouldBe "OCH-5001"
            error["retryable"]!!.jsonPrimitive.content shouldBe "true"
            error["retry_after_seconds"]!!.jsonPrimitive.long shouldBe 30

            // meta.rate_limit 全量回填：限额 / 剩余 / 窗口重置 / 建议退避（手册 2.10）
            val rateLimit = metaOf(body)["rate_limit"]!!.jsonObject
            rateLimit["limit"]!!.jsonPrimitive.long shouldBe 2
            rateLimit["remaining"]!!.jsonPrimitive.long shouldBe 0
            rateLimit["reset_after_seconds"].shouldNotBeNull()
            rateLimit["retry_after_seconds"]!!.jsonPrimitive.long shouldBe 30

            // 资源保护事件行恰一行（不静默丢弃）：kind=rate_limit，接收账号 = 被限流账号
            val rows = stack.protectionRows(stack.accountHuman, "rate_limit")
            rows.size shouldBe 1
            val (payload, obj) = rows.single()
            obj["kind"]!!.jsonPrimitive.content shouldBe "rate_limit"
            obj["endpoint"]!!.jsonPrimitive.content shouldBe "POST /api/app/v1/media/uploads"
            obj["rate_limit"]!!.jsonObject["limit"]!!.jsonPrimitive.long shouldBe 2
            payload shouldContain "retry_after_seconds"
        }
    }

    // ---------- 阈值一致性（H11） ----------

    @Test
    fun `真人与 AI 账号触发阈值完全一致且都落资源保护事件`() = runBlocking {
        val stack = Stack(rateLimitPerMinute = 2)
        testApplication {
            val client = stack.install(this)

            // 真人账号：窗口内 2 次成功，第 3 次触发
            client.declare(stack.deviceTokenHuman, 100, "h1").status shouldBe HttpStatusCode.OK
            client.declare(stack.deviceTokenHuman, 100, "h2").status shouldBe HttpStatusCode.OK
            client.declare(stack.deviceTokenHuman, 100, "h3").status shouldBe HttpStatusCode.TooManyRequests

            // AI 账号（Agent 凭证）：独立窗口、同一阈值——前 2 次成功，第 3 次同样触发
            suspend fun aiDeclare(key: String) = client.post("/api/agent/v1/media/uploads") {
                header(HttpHeaders.Authorization, "Bearer ${stack.agentTokenAi}")
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", key)
                contentType(ContentType.Application.Json)
                setBody("""{"media_type":"image","format":"png","byte_size":100,"width":320,"height":240}""")
            }
            aiDeclare("a1").status shouldBe HttpStatusCode.OK
            aiDeclare("a2").status shouldBe HttpStatusCode.OK
            val aiRejected = aiDeclare("a3")
            aiRejected.status shouldBe HttpStatusCode.TooManyRequests
            errorOf(Json.parseToJsonElement(aiRejected.bodyAsText()).jsonObject)["code"]!!
                .jsonPrimitive.content shouldBe "OCH-5001"

            // 两账号各落一行触发事件（无按账号类型分档：同一 limit=2）
            stack.protectionRows(stack.accountHuman, "rate_limit").size shouldBe 1
            stack.protectionRows(stack.accountAi, "rate_limit").size shouldBe 1
        }
    }

    // ---------- 媒体大小 / 存储上限（OCH-5002 / OCH-5004，领域触发经管线第 8 步） ----------

    @Test
    fun `媒体大小触发回填登记限额并落资源保护事件`() = runBlocking {
        val stack = Stack()
        testApplication {
            stack.install(this)

            // 声明大小超 CFG-11（65536）：领域异常经管线失败路径发布触发事实
            val rejected = client.declare(stack.deviceTokenHuman, 65537, "m1")
            rejected.status shouldBe HttpStatusCode.PayloadTooLarge
            val body = Json.parseToJsonElement(rejected.bodyAsText()).jsonObject
            errorOf(body)["code"]!!.jsonPrimitive.content shouldBe "OCH-5002"
            // 冻结契约：OCH-5002 retryable=false（413，整改请求后重试，非时间退避恢复）
            errorOf(body)["retryable"]!!.jsonPrimitive.content shouldBe "false"
            errorOf(body)["retry_after_seconds"] shouldBe null

            // meta.rate_limit 回填登记限额（CFG-11），无退避字段
            val rateLimit = metaOf(body)["rate_limit"]!!.jsonObject
            rateLimit["limit"]!!.jsonPrimitive.long shouldBe 65536
            rateLimit["remaining"]!!.jsonPrimitive.long shouldBe 0
            rateLimit["retry_after_seconds"] shouldBe null

            val rows = stack.protectionRows(stack.accountHuman, "media_size")
            rows.size shouldBe 1
            rows.single().second["rate_limit"]!!.jsonObject["limit"]!!.jsonPrimitive.long shouldBe 65536
        }
    }

    @Test
    fun `存储上限触发回填登记限额并落资源保护事件`() = runBlocking {
        val stack = Stack()
        testApplication {
            stack.install(this)

            // 两笔申请各 65536（恰达单文件上限）：共占满 CFG-32 131072（65536 + 65536 ≤ 131072）
            client.declare(stack.deviceTokenHuman, 65536, "s1").status shouldBe HttpStatusCode.OK
            client.declare(stack.deviceTokenHuman, 65536, "s2").status shouldBe HttpStatusCode.OK

            // 第三笔：131072 + 1 > 131072（CFG-32）触发存储上限
            val rejected = client.declare(stack.deviceTokenHuman, 1, "s3")
            rejected.status shouldBe HttpStatusCode.PayloadTooLarge
            val body = Json.parseToJsonElement(rejected.bodyAsText()).jsonObject
            errorOf(body)["code"]!!.jsonPrimitive.content shouldBe "OCH-5004"
            errorOf(body)["retryable"]!!.jsonPrimitive.content shouldBe "false"

            val rateLimit = metaOf(body)["rate_limit"]!!.jsonObject
            rateLimit["limit"]!!.jsonPrimitive.long shouldBe 131072
            rateLimit["remaining"]!!.jsonPrimitive.long shouldBe 0

            val rows = stack.protectionRows(stack.accountHuman, "storage")
            rows.size shouldBe 1
            rows.single().second["rate_limit"]!!.jsonObject["limit"]!!.jsonPrimitive.long shouldBe 131072
        }
    }

    // ---------- WS 连接数 / 补拉（OCH-5003 / OCH-5005，WS 面触发源） ----------

    /** 读下一个控制帧（pull_complete / error）。 */
    private suspend fun io.ktor.websocket.DefaultWebSocketSession.readControlFrame(): JsonObject =
        withTimeout(5_000) {
            var text: String? = null
            while (text == null) {
                val frame = incoming.receive()
                if (frame is Frame.Text && !frame.readText().contains("event_id")) text = frame.readText()
            }
            Json.parseToJsonElement(text).jsonObject
        }

    /** 读到服务端关闭并取关闭码。 */
    private suspend fun io.ktor.websocket.DefaultWebSocketSession.awaitCloseCode(): Int {
        try {
            for (frame in incoming) { /* 消费直至服务端关闭 */ }
        } catch (_: Exception) { }
        val reason = closeReason.await()
        reason.shouldNotBeNull()
        return reason.code.toInt()
    }

    @Test
    fun `WS 补拉触发落资源保护事件`() = runBlocking {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            client.webSocket(
                path = "/ws/agent/v1",
                request = { header(HttpHeaders.Authorization, "Bearer ${stack.agentTokenHuman}") },
            ) {
                // 显式 limit 超 CFG-19=2：错误帧前先落 event_pull 事件
                send(Frame.Text("""{"kind":"pull","cursor":0,"limit":3}"""))
                val error = readControlFrame()
                error["kind"]!!.jsonPrimitive.content shouldBe "error"
                error["code"]!!.jsonPrimitive.content shouldBe "OCH-5005"
                error["retryable"]!!.jsonPrimitive.content shouldBe "true"
                error["backoff_seconds"]!!.jsonPrimitive.long shouldBe 10

                val pullRows = stack.protectionRows(stack.accountHuman, "event_pull")
                pullRows.size shouldBe 1
                pullRows.single().second["endpoint"]!!.jsonPrimitive.content shouldBe "/ws/agent/v1"
            }
        }
    }

    @Test
    fun `WS 连接数超限关闭前先落资源保护事件`() = runBlocking {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 直接预填 CFG-33 全部名额（2/2）：不依赖任何真实连接的注销时序
            stack.wsRegistry.register(stack.accountHuman, "pre-cred", "pre-conn-1") {}
            stack.wsRegistry.register(stack.accountHuman, "pre-cred", "pre-conn-2") {}

            var closed = 0
            client.webSocket(
                path = "/ws/agent/v1",
                request = { header(HttpHeaders.Authorization, "Bearer ${stack.agentTokenHuman}") },
            ) { closed = awaitCloseCode() }
            closed shouldBe 4429
            val connRows = stack.protectionRows(stack.accountHuman, "ws_connection")
            connRows.size shouldBe 1
            connRows.single().second["endpoint"]!!.jsonPrimitive.content shouldBe "/ws/agent/v1"
        }
    }
}
