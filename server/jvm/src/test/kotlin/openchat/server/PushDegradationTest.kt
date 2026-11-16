package openchat.server

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.adapters.push.PushAdapter
import openchat.adapters.push.PushDeliveryRequest
import openchat.adapters.push.PushDeliveryResult
import openchat.adapters.push.PushNotificationDispatcher
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.ConversationListReadModel
import openchat.core.conversation.ConversationService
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
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * 推送适配器接入的降级与故障隔离验收（T-P5-08 / 规格 C26、637 行、1117 行、1937 行 /
 * CFG-45、CFG-46 / SEC-018）。
 *
 * 判据锚点（DoD「未配置时核心聊天正常」）：
 * - **未配置**：`OCH_PUSH_ADAPTER` 为空 = 合法降级，发消息与历史读取完全照常，
 *   通知器零副作用（不投递、不计数、不建线程）；
 * - **已配置**：消息提交后投递一条通知，通知载荷只带 message_id / conversation_id
 *   线索、**不含消息正文**（规格 637 行：通知不保存业务主数据）；
 * - **失败**：适配器抛异常时消息仍然 200 且落库，失败只计数不外溢
 *   （规格 1937 行「推送失败不得阻塞消息入库或事件投递」）；
 * - **队列饱和**：执行器拒绝时消息仍然成功，丢弃只计数（推送是尽力而为通道）；
 * - **幂等重放**：同键重放不产生第二条通知（重放不是新的业务事实）。
 */
class PushDegradationTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-15T09:00:00.000Z"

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

    /** 记录型适配器：把收到的请求原文留下供断言（可配置为抛异常）。 */
    private class RecordingAdapter(
        override val id: String = "recording",
        private val explode: Boolean = false,
    ) : PushAdapter {
        val received = mutableListOf<PushDeliveryRequest>()

        override fun deliver(request: PushDeliveryRequest): PushDeliveryResult {
            if (explode) throw IllegalStateException("provider unavailable")
            received.add(request)
            return PushDeliveryResult.Delivered("provider-${request.notificationId}")
        }
    }

    /** 直跑执行器：让通知分派在调用线程内同步完成，断言确定性（生产用守护线程 + 有界队列）。 */
    private val directExecutor = Executor { command -> command.run() }

    private inner class Stack {
        val db: SqliteDatabase
        val accountA: String
        val accountB: String
        val tokenA: String

        init {
            val dir = Path.of("build", "test-data", "push-${System.nanoTime()}").toAbsolutePath()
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
            ConversationService(db).ensureDirect(accountA, accountB, now = t0)
            seq += 1
            tokenA = DeviceSessionService(db).issue(
                accountA,
                deviceId = "device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        fun install(test: io.ktor.server.testing.ApplicationTestBuilder, notifier: MessagePushNotifier): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val authResolver = CallerAuthResolver(AgentCredentialService(db), DeviceSessionService(db))
            val pipeline = WritePipeline(
                db = db,
                authResolver = authResolver,
                idempotency = WriteIdempotencyService(db),
                audit = ApiRequestAuditWriter(),
                rateLimiter = rateLimiter,
                protectionBus = ResourceProtectionBus(),
                idempotencyTtlSeconds = 1800,
                retryAfterSeconds = 30,
                sourceTagEnabled = true,
            )
            test.application {
                routing {
                    appV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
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
                        pushNotifier = notifier,
                    )
                }
            }
            return test.createClient { }
        }
    }

    private suspend fun HttpClient.send(
        stack: Stack,
        content: String,
        idempotencyKey: String = "idem-${System.nanoTime()}",
    ): HttpResponse = post("/api/app/v1/messages") {
        header(HttpHeaders.Authorization, stack.tokenA)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"to_account_id":"${stack.accountB}","content":"$content"}""")
    }

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    /** 走真实登记路由 `GET /api/app/v1/sync` 取本账号的同步补拉结果（原始响应文本）。 */
    private suspend fun HttpClient.syncChanges(stack: Stack): String {
        val response = get("/api/app/v1/sync") {
            header(HttpHeaders.Authorization, stack.tokenA)
            header("X-Openchat-Api-Version", "v1")
        }
        response.status shouldBe HttpStatusCode.OK
        return response.bodyAsText()
    }

    @Test
    fun `unconfigured push keeps core chat fully working with zero side effects`() {
        val stack = Stack()
        val notifier = MessagePushNotifier.unconfigured()
        notifier.enabled shouldBe false
        testApplication {
            val client = stack.install(this, notifier)
            val response = client.send(stack, "未配置推送时照常发送")
            response.status shouldBe HttpStatusCode.OK
            val data = dataOf(response.bodyAsText())
            data["message_id"]!!.jsonPrimitive.content.isNotBlank() shouldBe true
            MessageService(stack.db).countFor(data["conversation_id"]!!.jsonPrimitive.content) shouldBe 1

            notifier.deliveredCount() shouldBe 0L
            notifier.failedCount() shouldBe 0L
            notifier.droppedCount() shouldBe 0L
        }
    }

    @Test
    fun `configured push notifies after commit without leaking message body`() {
        val stack = Stack()
        val adapter = RecordingAdapter()
        val notifier = MessagePushNotifier(PushNotificationDispatcher(adapter), directExecutor)
        notifier.enabled shouldBe true
        testApplication {
            val client = stack.install(this, notifier)
            val body = "机密正文不应该进推送载荷"
            val response = client.send(stack, body)
            response.status shouldBe HttpStatusCode.OK
            val data = dataOf(response.bodyAsText())

            adapter.received.size shouldBe 1
            val delivered = adapter.received.single()
            delivered.notificationId shouldBe data["message_id"]!!.jsonPrimitive.content
            delivered.recipientAccountId shouldBe stack.accountB
            delivered.data["conversation_id"] shouldBe data["conversation_id"]!!.jsonPrimitive.content
            // 通知不保存业务主数据（规格 637 行）：正文与标题都不含消息正文
            delivered.body shouldBe ""
            delivered.title.contains(body) shouldBe false
            delivered.data.values.any { it.contains(body) } shouldBe false
            notifier.deliveredCount() shouldBe 1L
            notifier.failedCount() shouldBe 0L
        }
    }

    @Test
    fun `adapter failure is isolated and message write still succeeds`() {
        val stack = Stack()
        val notifier = MessagePushNotifier(
            PushNotificationDispatcher(RecordingAdapter(explode = true)),
            directExecutor,
        )
        testApplication {
            val client = stack.install(this, notifier)
            val response = client.send(stack, "推送炸了也要能发消息")
            response.status shouldBe HttpStatusCode.OK
            val data = dataOf(response.bodyAsText())
            MessageService(stack.db).countFor(data["conversation_id"]!!.jsonPrimitive.content) shouldBe 1
            notifier.failedCount() shouldBe 1L
            notifier.deliveredCount() shouldBe 0L
        }
    }

    @Test
    fun `saturated notifier queue drops notification but never blocks the write`() {
        val stack = Stack()
        val rejecting = Executor { throw RejectedExecutionException("queue full") }
        val notifier = MessagePushNotifier(PushNotificationDispatcher(RecordingAdapter()), rejecting)
        testApplication {
            val client = stack.install(this, notifier)
            val response = client.send(stack, "队列满也只是丢掉系统通知")
            response.status shouldBe HttpStatusCode.OK
            notifier.droppedCount() shouldBe 1L
            notifier.deliveredCount() shouldBe 0L
            MessageService(stack.db)
                .countFor(dataOf(response.bodyAsText())["conversation_id"]!!.jsonPrimitive.content) shouldBe 1
        }
    }

    @Test
    fun `all three push states leave the message sync channel untouched`() {
        // AC-22 后半（未配置推送核心聊天正常）与 T-P8-01 DoD：三态都必须让核心消息同步照常。
        // 每态独立数据根，避免互相污染；同步补拉（GET /sync）是「消息同步」的机读入口。
        val states = listOf(
            "未配置" to MessagePushNotifier.unconfigured(),
            "已配置" to MessagePushNotifier(PushNotificationDispatcher(RecordingAdapter()), directExecutor),
            "失败" to MessagePushNotifier(
                PushNotificationDispatcher(RecordingAdapter(explode = true)),
                directExecutor,
            ),
        )
        for ((label, notifier) in states) {
            val stack = Stack()
            testApplication {
                val client = stack.install(this, notifier)
                val response = client.send(stack, "三态对照-$label")
                response.status shouldBe HttpStatusCode.OK
                val data = dataOf(response.bodyAsText())
                val messageId = data["message_id"]!!.jsonPrimitive.content
                val conversationId = data["conversation_id"]!!.jsonPrimitive.content

                // 同步补拉必须能看到刚写入的消息（推送存在与否不改变同步结果）
                val sync = client.syncChanges(stack)
                sync.contains(messageId) shouldBe true
                MessageService(stack.db).countFor(conversationId) shouldBe 1
            }
            when (label) {
                "未配置" -> {
                    notifier.deliveredCount() shouldBe 0L
                    notifier.failedCount() shouldBe 0L
                }
                "已配置" -> {
                    notifier.deliveredCount() shouldBe 1L
                    notifier.failedCount() shouldBe 0L
                }
                else -> {
                    notifier.deliveredCount() shouldBe 0L
                    notifier.failedCount() shouldBe 1L
                }
            }
        }
    }

    @Test
    fun `idempotent replay does not send a second notification`() {
        val stack = Stack()
        val adapter = RecordingAdapter()
        val notifier = MessagePushNotifier(PushNotificationDispatcher(adapter), directExecutor)
        testApplication {
            val client = stack.install(this, notifier)
            val first = client.send(stack, "同一请求重放", idempotencyKey = "push-replay-key")
            first.status shouldBe HttpStatusCode.OK
            val replay = client.send(stack, "同一请求重放", idempotencyKey = "push-replay-key")
            replay.status shouldBe HttpStatusCode.OK
            dataOf(replay.bodyAsText())["message_id"]!!.jsonPrimitive.content shouldBe
                dataOf(first.bodyAsText())["message_id"]!!.jsonPrimitive.content
            adapter.received.size shouldBe 1
            notifier.deliveredCount() shouldBe 1L
        }
    }
}
