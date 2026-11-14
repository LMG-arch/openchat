package openchat.server

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.ConversationService
import openchat.core.infra.ApiRequestAuditReader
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
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * `/api/agent/v1` Agent REST 路由测试（T-P2-09 / FG-08 / FG-09 / FG-15 / CT-08 / CT-09 /
 * CT-15 / R06 能力对等 / 规格 12.2）。
 *
 * 判据锚点：
 * - 双入口复用同一实现（conversationMessageV1，手册 2.12）：Agent 面发送 / 历史 / 已读 /
 *   同步 / 撤回 / 删除 / 搜索与 App 面同一领域服务同一错误码（R06 / CT-21），source = agent；
 * - 仅 Agent 凭证（agent_credential）：设备会话与入口类别不匹配 OCH-2001（读 / 写两路）；
 * - Webhook 订阅管理（FG-15 / CT-15）：创建侧 url 强制 https（D-A-050，OCH-1007）、
 *   event_types 封闭清单（CK-04，OCH-1007）、订阅列表与投递查询只返回本人行（手册 2.13）、
 *   手工补投只对本人死信行适用（D-A-048）；
 * - 用量审计查询（规格 12.2 第 12 项 / 手册 2.13 查询面）：只返回本人审计行、
 *   request_id 升序 keyset 分页。
 */
class AgentRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val maxLimit = 50 // CFG-40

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

    /** 一个已就绪的测试环境：已建立关系的两个账号，各持 Agent 凭证与设备会话。 */
    private inner class Stack {
        val db: SqliteDatabase
        val credentials: AgentCredentialService
        val accountA: String
        val accountB: String
        val agentTokenA: String
        val agentTokenB: String
        val deviceTokenA: String
        val conversationId: String

        init {
            val dir = Path.of("build", "test-data", "agentroutes-${System.nanoTime()}").toAbsolutePath()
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
            credentials = AgentCredentialService(db)
            agentTokenA = issueAgent(accountA)
            agentTokenB = issueAgent(accountB)
            deviceTokenA = DeviceSessionService(db).issue(
                accountA,
                deviceId = "device-agent-test",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        private fun issueAgent(accountId: String): String {
            seq += 1
            // 以真实时钟签发（认证校验用当前时间，固定 t0 会即刻过期）
            return credentials.issue(
                accountId, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
        }

        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val agentResolver = CallerAuthResolver(credentials, DeviceSessionService(db), agentOnly = true)
            val pipeline = WritePipeline(
                db = db,
                authResolver = agentResolver,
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
                    agentV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        conversations = ConversationService(db),
                        messages = MessageService(db),
                        readPositions = ReadPositionService(db),
                        conversationList = openchat.core.conversation.ConversationListReadModel(db),
                        syncService = ConversationSyncService(db),
                        lifecycle = MessageLifecycleService(db),
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        sessionDefaultLimit = 30,
                        searchDefaultLimit = 30,
                        maxLimit = maxLimit,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = true,
                    )
                    agentWebhookV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        subscriptions = openchat.core.event.AgentSubscriptionService(db),
                        deliveries = openchat.core.event.WebhookDeliveryService(
                            db = db,
                            transport = { _, _ -> openchat.core.event.WebhookTransportResult(false, "test-offline") },
                            signer = { _, _ -> "test-signature" },
                            backoffBaseSeconds = 30,
                        ),
                        events = openchat.core.event.EventService(db),
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        maxLimit = maxLimit,
                    )
                    agentUsageV1(
                        authResolver = agentResolver,
                        auditReader = ApiRequestAuditReader(db),
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        maxLimit = maxLimit,
                    )
                    mediaAgentV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        media = MediaService(
                            db = db,
                            mediaDir = Path.of("build", "test-data", "agentroutes-${System.nanoTime()}-media")
                                .toAbsolutePath().also { Files.createDirectories(it) },
                            limits = MediaServiceLimits(65536, 2, 131072),
                        ),
                        limits = MediaServiceLimits(65536, 2, 131072),
                        sourceTagEnabled = true,
                        transcription = null,
                    )
                }
            }
            return test.createClient { }
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.agentPost(
        path: String,
        token: String?,
        body: String,
        idempotencyKey: String? = "idem-${System.nanoTime()}",
        version: String? = "v1",
    ): HttpResponse = post(path) {
        token?.let { header(HttpHeaders.Authorization, it) }
        version?.let { header("X-Openchat-Api-Version", it) }
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.agentGet(
        path: String,
        token: String?,
        version: String? = "v1",
    ): HttpResponse = get(path) {
        token?.let { header(HttpHeaders.Authorization, it) }
        version?.let { header("X-Openchat-Api-Version", version) }
    }

    private suspend fun HttpClient.agentDelete(
        path: String,
        token: String,
        idempotencyKey: String = "idem-${System.nanoTime()}",
    ): HttpResponse = delete(path) {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
    }

    private suspend fun HttpClient.agentPatch(
        path: String,
        token: String,
        body: String,
        idempotencyKey: String = "idem-${System.nanoTime()}",
    ): HttpResponse = patch(path) {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.sendMessage(
        token: String,
        to: String,
        content: String,
        idempotencyKey: String? = "idem-${System.nanoTime()}",
    ): HttpResponse = agentPost(
        "/api/agent/v1/messages",
        token,
        """{"to_account_id":"$to","content":"$content"}""",
        idempotencyKey,
    )

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun metaOf(body: String) = Json.parseToJsonElement(body).jsonObject["meta"]!!.jsonObject

    private fun itemsOf(body: String) = dataOf(body)["items"]!!.jsonArray

    // ---------- 双入口对等与 agentOnly 认证（R06 / CT-21 / 规格 12.2） ----------

    @Test
    fun `agent send works end to end and device sessions are rejected on both paths`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 设备会话与 Agent 入口类别不匹配：读 / 写两路同样 OCH-2001，不回退设备会话库
            errorCode(
                client.agentGet("/api/agent/v1/conversations", stack.deviceTokenA).bodyAsText(),
            ) shouldBe "OCH-2001"
            errorCode(
                client.agentPost(
                    "/api/agent/v1/messages", stack.deviceTokenA,
                    """{"to_account_id":"${stack.accountB}","content":"x"}""",
                ).bodyAsText(),
            ) shouldBe "OCH-2001"

            // Agent 凭证发送：与 App 面同一领域服务（R06），source = agent
            val send = client.sendMessage(stack.agentTokenA, stack.accountB, "来自 Agent 的消息")
            send.status.value shouldBe 200
            val sendView = dataOf(send.bodyAsText())
            sendView["conversation_id"]!!.jsonPrimitive.content shouldBe stack.conversationId
            sendView["source"]!!.jsonPrimitive.content shouldBe "agent"

            // 幂等重放返回首次结果（同一管线同一幂等口径）
            val fixed = client.sendMessage(stack.agentTokenA, stack.accountB, "固定内容", idempotencyKey = "fixed")
            val replay = client.sendMessage(stack.agentTokenA, stack.accountB, "固定内容", idempotencyKey = "fixed")
            dataOf(replay.bodyAsText())["message_id"]!!.jsonPrimitive.content shouldBe
                dataOf(fixed.bodyAsText())["message_id"]!!.jsonPrimitive.content

            // 会话列表与历史与 App 面同构（同一 ConversationListPage / MessageHistoryPage）
            val list = itemsOf(client.agentGet("/api/agent/v1/conversations", stack.agentTokenA).bodyAsText())
            list.size shouldBe 1
            list[0].jsonObject["conversation_id"]!!.jsonPrimitive.content shouldBe stack.conversationId
            val history =
                itemsOf(
                    client.agentGet(
                        "/api/agent/v1/conversations/${stack.conversationId}/messages",
                        stack.agentTokenA,
                    ).bodyAsText(),
                )
            history.size shouldBe 2

            // 同步补拉入口可用（FR-MSG-019）
            val sync = dataOf(client.agentGet("/api/agent/v1/sync", stack.agentTokenA).bodyAsText())
            sync["items"]!!.jsonArray.size shouldBe 2
        }
    }

    @Test
    fun `agent recall self delete search and read position work on agent surface`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val recalled = client.sendMessage(stack.agentTokenA, stack.accountB, "将被撤回")
            val messageId = dataOf(recalled.bodyAsText())["message_id"]!!.jsonPrimitive.content
            val deleted = client.sendMessage(stack.agentTokenA, stack.accountB, "仅自己删除")
            val deletedId = dataOf(deleted.bodyAsText())["message_id"]!!.jsonPrimitive.content
            client.sendMessage(stack.agentTokenA, stack.accountB, "保留的正文关键词")

            // 撤回（H19 窗口内，服务端时间判定）
            val recall = client.agentDelete("/api/agent/v1/messages/$messageId", stack.agentTokenA)
            recall.status.value shouldBe 200
            dataOf(recall.bodyAsText())["message_id"]!!.jsonPrimitive.content shouldBe messageId

            // 仅自己视图删除（H19：与撤回两个语义两个接口）
            val tombstone = client.agentDelete("/api/agent/v1/messages/$deletedId/self_view", stack.agentTokenA)
            tombstone.status.value shouldBe 200
            dataOf(tombstone.bodyAsText())["message_id"]!!.jsonPrimitive.content shouldBe deletedId

            // 搜索与会话隔离（FR-MSG-015）
            val search = itemsOf(
                client.agentGet("/api/agent/v1/messages/search?q=%E5%85%B3%E9%94%AE%E8%AF%8D", stack.agentTokenA)
                    .bodyAsText(),
            )
            search.size shouldBe 1

            // 已读位置单调推进（FR-MSG-019）
            val readSeq = historyTopSeq(client, stack)
            val read = client.agentPatch(
                "/api/agent/v1/conversations/${stack.conversationId}/read_position",
                stack.agentTokenA,
                """{"last_read_seq":$readSeq}""",
            )
            read.status.value shouldBe 200
            dataOf(read.bodyAsText())["last_read_seq"]!!.jsonPrimitive.content.toLong() shouldBe readSeq
        }
    }

    private suspend fun historyTopSeq(client: HttpClient, stack: Stack): Long {
        val history = itemsOf(
            client.agentGet(
                "/api/agent/v1/conversations/${stack.conversationId}/messages",
                stack.agentTokenA,
            ).bodyAsText(),
        )
        return history[0].jsonObject["server_seq"]!!.jsonPrimitive.content.toLong()
    }

    // ---------- Webhook 订阅与投递管理（FG-15 / CT-15 / D-A-050 / 手册 2.13） ----------

    @Test
    fun `webhook subscription create enforces https and registered event types and lists own rows`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 非 https 目标：OCH-1007（D-A-050 创建侧补齐）
            errorCode(
                client.agentPost(
                    "/api/agent/v1/webhooks/subscriptions", stack.agentTokenA,
                    """{"url":"http://agent.example/callback"}""",
                ).bodyAsText(),
            ) shouldBe "OCH-1007"
            // url 缺失：请求体不符合契约结构（OCH-1007，输入门 D-A-037 同口径）
            errorCode(
                client.agentPost(
                    "/api/agent/v1/webhooks/subscriptions", stack.agentTokenA,
                    "{}",
                ).bodyAsText(),
            ) shouldBe "OCH-1007"
            // event_types 含未登记事件 id：OCH-1007（CK-04 封闭清单）
            errorCode(
                client.agentPost(
                    "/api/agent/v1/webhooks/subscriptions", stack.agentTokenA,
                    """{"url":"https://agent.example/callback","event_types":["message.not_registered"]}""",
                ).bodyAsText(),
            ) shouldBe "OCH-1007"

            // 合法创建：返回订阅视图（target_config 只含本人 url）
            val created = client.agentPost(
                "/api/agent/v1/webhooks/subscriptions", stack.agentTokenA,
                """{"url":"https://agent.example/callback","event_types":["message.created"]}""",
            )
            created.status.value shouldBe 200
            val view = dataOf(created.bodyAsText())
            view["subscription_id"]!!.jsonPrimitive.content.shouldNotBeNull()
            view["channel"]!!.jsonPrimitive.content shouldBe "webhook"
            view["target_config"]!!.jsonObject["url"]!!.jsonPrimitive.content shouldBe
                "https://agent.example/callback"

            // 订阅列表只返回本人行（他人订阅服务端过滤，手册 2.13 查询面）
            openchat.core.event.AgentSubscriptionService(stack.db)
                .create(stack.accountB, "webhook", """{"url":"https://b.example/hook"}""", null, now = t0)
            val items = itemsOf(
                client.agentGet("/api/agent/v1/webhooks/subscriptions", stack.agentTokenA).bodyAsText(),
            )
            items.size shouldBe 1
            items[0].jsonObject["subscription_id"]!!.jsonPrimitive.content shouldBe
                view["subscription_id"]!!.jsonPrimitive.content
        }
    }

    @Test
    fun `deliveries query and replay are scoped to caller and only dead rows replay`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 本人 webhook 订阅 + 两个事件（fanout 产生投递行）
            val subscriptionId = openchat.core.event.AgentSubscriptionService(stack.db)
                .create(stack.accountA, "webhook", """{"url":"https://agent.example/callback"}""", null, now = t0)
                .subscriptionId
            val first = appendAgentEvent(stack, stack.accountA)
            val second = appendAgentEvent(stack, stack.accountA)
            // 他人订阅与事件：确认查询 / 补投都不跨账号
            val otherSubscriptionId = openchat.core.event.AgentSubscriptionService(stack.db)
                .create(stack.accountB, "webhook", """{"url":"https://b.example/hook"}""", null, now = t0)
                .subscriptionId
            val otherEvent = appendAgentEvent(stack, stack.accountB, recipient = stack.accountB)

            // 推进到死信（直接置 dead：状态机转换与预算语义由 core 层测试覆盖，本用例只断言路由面）
            markDead(stack, first.eventId, subscriptionId)
            markDead(stack, second.eventId, subscriptionId)
            markDead(stack, otherEvent.eventId, otherSubscriptionId)

            // 投递查询：只返回本人行、按事件 server_seq 升序
            val page = itemsOf(
                client.agentGet("/api/agent/v1/webhooks/deliveries", stack.agentTokenA).bodyAsText(),
            )
            page.map { it.jsonObject["event_id"]!!.jsonPrimitive.content } shouldBe
                listOf(first.eventId, second.eventId)

            // keyset 续页：越过首行后只剩第二行（has_more / next_cursor 在 meta 段，手册 2.4）
            val firstRaw = client.agentGet("/api/agent/v1/webhooks/deliveries?limit=1", stack.agentTokenA).bodyAsText()
            val firstMeta = metaOf(firstRaw)
            firstMeta["has_more"]!!.jsonPrimitive.content shouldBe "true"
            val nextCursor = firstMeta["next_cursor"]!!.jsonPrimitive.content
            val nextPage = itemsOf(
                client.agentGet(
                    "/api/agent/v1/webhooks/deliveries?limit=1&cursor=$nextCursor",
                    stack.agentTokenA,
                ).bodyAsText(),
            )
            nextPage.map { it.jsonObject["event_id"]!!.jsonPrimitive.content } shouldBe listOf(second.eventId)

            // 他人事件补投：OCH-3001（无本人投递行）
            errorCode(
                client.agentPost(
                    "/api/agent/v1/webhooks/deliveries/${otherEvent.eventId}/replay", stack.agentTokenA,
                    "{}",
                ).bodyAsText(),
            ) shouldBe "OCH-3001"

            // 本人死信补投：返回重置为 requeued 的行，同一事件 ID 不产生新投递行（H20）
            val replay = client.agentPost(
                "/api/agent/v1/webhooks/deliveries/${first.eventId}/replay", stack.agentTokenA,
                "{}",
            )
            replay.status.value shouldBe 200
            val replayItems = dataOf(replay.bodyAsText())["items"]!!.jsonArray
            replayItems.size shouldBe 1
            replayItems[0].jsonObject["event_id"]!!.jsonPrimitive.content shouldBe first.eventId
            replayItems[0].jsonObject["status"]!!.jsonPrimitive.content shouldBe "requeued"
            replayItems[0].jsonObject["attempts"]!!.jsonPrimitive.content shouldBe "0"

            // 非死信态再补投同一事件：OCH-1007 明确拒绝（D-A-048 只对 dead 适用；
            // T-P2-06 契约口径 DeliveryNotDeadException = OCH-1007，无「状态不允许」专项码）
            errorCode(
                client.agentPost(
                    "/api/agent/v1/webhooks/deliveries/${first.eventId}/replay", stack.agentTokenA,
                    "{}",
                ).bodyAsText(),
            ) shouldBe "OCH-1007"

            // 补投后投递行仍是同一行（主键去重，无新行）
            openchat.core.event.EventService(stack.db)
                .deliveriesFor(first.eventId).size shouldBe 1
        }
    }

    private fun appendAgentEvent(
        stack: Stack,
        actor: String,
        recipient: String = actor,
    ): openchat.core.event.EventRow = stack.db.transaction { connection ->
        openchat.core.event.EventService(stack.db)
            .append(
                connection, openchat.contracts.event.EventType.MESSAGE_CREATED, actor,
                openchat.contracts.model.Source.AGENT, "message", UuidV7.generate(),
                listOf(recipient), payload = null, now = t0,
            )
            .first()
    }

    private fun markDead(stack: Stack, eventId: String, subscriptionId: String) {
        stack.db.connection.prepareStatement(
            "UPDATE event_delivery SET status = 'dead', attempts = 8, error = 'test-dead', " +
                "updated_at = ? WHERE event_id = ? AND subscription_id = ?",
        ).use { statement ->
            statement.setString(1, t0)
            statement.setString(2, eventId)
            statement.setString(3, subscriptionId)
            statement.executeUpdate()
        }
    }

    // ---------- 用量与审计查询（规格 12.2 第 12 项 / 手册 2.13 查询面） ----------

    @Test
    fun `usage query returns own audit rows ascending with keyset pagination`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 读路由不产生审计行；写路由（发送）产生一行本人审计
            client.agentGet("/api/agent/v1/usage", stack.agentTokenA)
            client.sendMessage(stack.agentTokenA, stack.accountB, "产生审计行的发送")

            val page = dataOf(client.agentGet("/api/agent/v1/usage", stack.agentTokenA).bodyAsText())
            val items = page["items"]!!.jsonArray
            items.size shouldBe 1
            items[0].jsonObject["endpoint"]!!.jsonPrimitive.content shouldBe
                "POST /api/agent/v1/messages"
            items[0].jsonObject["result"]!!.jsonPrimitive.content shouldBe "ok"

            // 他人审计行不可见（手册 2.13 查询面）
            client.sendMessage(stack.agentTokenB, stack.accountA, "乙账号的发送")
            val after = dataOf(client.agentGet("/api/agent/v1/usage", stack.agentTokenA).bodyAsText())
            after["items"]!!.jsonArray.size shouldBe 1

            // keyset 续页（has_more / next_cursor 在 meta 段）
            client.sendMessage(stack.agentTokenA, stack.accountB, "第二行")
            val usageRaw = client.agentGet("/api/agent/v1/usage?limit=1", stack.agentTokenA).bodyAsText()
            val firstPage = dataOf(usageRaw)
            val usageMeta = metaOf(usageRaw)
            firstPage["items"]!!.jsonArray.size shouldBe 1
            usageMeta["has_more"]!!.jsonPrimitive.content shouldBe "true"
            val usageCursor = usageMeta["next_cursor"]!!.jsonPrimitive.content
            val nextPageRaw =
                client.agentGet("/api/agent/v1/usage?limit=1&cursor=$usageCursor", stack.agentTokenA).bodyAsText()
            val nextPage = dataOf(nextPageRaw)
            val nextPageMeta = metaOf(nextPageRaw)
            nextPage["items"]!!.jsonArray.size shouldBe 1
            nextPageMeta["has_more"]!!.jsonPrimitive.content shouldBe "false"
        }
    }

    // ---------- Agent 媒体消息与派生授权（T-P3-05 / FR-MED-006 / AC-04 / AC-17 / CT-21） ----------

    /** 最小合法 PNG（8 字节签名 + IHDR 宽高），恒 33 字节。 */
    private fun pngBytes(width: Long, height: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (width shr 24).toByte(), (width shr 16).toByte(), (width shr 8).toByte(), width.toByte(),
            ),
        )
        out.write(
            byteArrayOf(
                (height shr 24).toByte(), (height shr 16).toByte(), (height shr 8).toByte(), height.toByte(),
            ),
        )
        out.write(byteArrayOf(0x08, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        return out.toByteArray()
    }

    @Test
    fun `agent sends media message over rest and grants derived read to counterpart agent`() {
        val stack = Stack()
        val content = pngBytes(2L, 3L)
        testApplication {
            val client = stack.install(this)

            // Agent 上传图片（Agent 面两步上传，source=agent，FR-MED-006 上传对等）
            val requested = client.agentPost(
                "/api/agent/v1/media/uploads", stack.agentTokenA,
                """{"media_type":"image","format":"png","byte_size":${content.size},"""
                    + """"width":2,"height":3}""",
            )
            requested.status.value shouldBe 200
            val mediaId = dataOf(requested.bodyAsText())["media_id"]!!.jsonPrimitive.content
            client.post("/api/agent/v1/media/uploads/$mediaId/content") {
                header(HttpHeaders.Authorization, "Bearer ${stack.agentTokenA}")
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", "agent-media-${System.nanoTime()}")
                contentType(ContentType.Application.OctetStream)
                setBody(content)
            }.status.value shouldBe 200

            // Agent 经 REST 发送媒体消息（与真人入口同类型消息，source=agent，R06）
            val send = client.agentPost(
                "/api/agent/v1/messages", stack.agentTokenA,
                """{"to_account_id":"${stack.accountB}","media_id":"$mediaId"}""",
            )
            send.status.value shouldBe 200
            dataOf(send.bodyAsText())["source"]!!.jsonPrimitive.content shouldBe "agent"

            // 历史视图：type=image、content 恒空串、media 段在场（与 App 面同构 CT-21）
            val history = itemsOf(
                client.agentGet(
                    "/api/agent/v1/conversations/${stack.conversationId}/messages", stack.agentTokenA,
                ).bodyAsText(),
            ).first().jsonObject
            history["type"]!!.jsonPrimitive.content shouldBe "image"
            history["content"]!!.jsonPrimitive.content shouldBe ""
            history["media"]!!.jsonObject["media_id"]!!.jsonPrimitive.content shouldBe mediaId
            history["media"]!!.jsonObject["position"]!!.jsonPrimitive.content.toLong() shouldBe 0L

            // 接收方乙的 Agent 凭证经引用派生授权读取内容（AC-04 / AC-17：Agent 授权读取）
            val agentTokenB = stack.credentials.issue(
                stack.accountB, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            val read = client.agentGet("/api/agent/v1/media/$mediaId/content", agentTokenB)
            read.status.value shouldBe 200
            read.bodyAsBytes() shouldBe content
            read.headers["X-Openchat-Media-Sha256"].shouldNotBeNull()

            // 与该媒体无引用关系的第三方 Agent 凭证同形拒绝（OCH-3001）
            val stranger = AccountService(stack.db)
                .create(ActorType.HUMAN, RegisterChannel.HUMAN, "外${System.nanoTime()}").accountId
            val strangerToken = stack.credentials.issue(
                stranger, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            val denied = client.agentGet("/api/agent/v1/media/$mediaId/content", strangerToken)
            denied.status.value shouldBe 403
            errorCode(denied.bodyAsText()) shouldBe "OCH-3001"
        }
    }
}
