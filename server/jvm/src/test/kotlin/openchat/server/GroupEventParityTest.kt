package openchat.server

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.string.shouldContain as shouldContainText
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.event.EventRow
import openchat.core.event.EventService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.group.GroupLimits
import openchat.group.GroupMemberService
import openchat.group.GroupService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 群事件与群消息的 App / Agent 双入口对等测试
 * （T-P6-04 / FR-GRP-005 / FG-10 / CT-21 / H09 / AC-20）。
 *
 * 判据锚点（计划书 7.5 T-P6-04 DoD：「**真人与 AI 成员收到语义一致的事件**」）：
 * - **同一群事件发给全体有效成员**，真人账号与 AI 账号各自拿到的信封除
 *   `recipient_account_id` 外逐字段相同（event_type / event_version / resource_type /
 *   resource_id / actor_account_id / payload 语义一致）——真人与 AI 没有分档；
 * - **群消息事件走同一条消息路径**（H09）：群消息经 App 面发送后，AI 成员经 Agent 面补拉
 *   拿到的事件与真人成员拿到的完全一致；Agent 面发送的群消息对真人成员同样可见；
 * - **Agent 面发起群操作产生同类事件**（FR-GRP-005「Agent 对等接口与事件」）：建群 / 邀请 /
 *   退出 / 移除 / 改名 / 解散经 `/api/agent/v1` 发起时，产生与 App 面**同名同语义**的事件；
 * - **被移除成员不再收到后续群事件**（AC-20 回归，T-P6-03 投递时刻过滤生效）。
 *
 * 本测试不新增任何事件类型或路由：7 类群事件（conversation.group_created / group_updated /
 * member_invited / member_joined / member_left / member_removed / group_dissolved）与群消息
 * message.created 全部为既有登记项。
 */
class GroupEventParityTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val readDefaultLimit = 10
    private val maxLimit = 50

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

    private inner class Stack {
        val db: SqliteDatabase
        /** 真人账号（建群者，owner）。 */
        val human: String
        /** AI 账号（Agent 成员）。 */
        val ai: String
        /** 第二个真人（被移除者）。 */
        val bystander: String
        val humanToken: String
        val bystanderToken: String
        val aiAgentToken: String
        val humanAgentToken: String
        val groups: GroupService
        val members: GroupMemberService

        init {
            val dir = Path.of("build", "test-data", "groupevent-${System.nanoTime()}").toAbsolutePath()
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
            val accounts = AccountService(db)
            human = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "真人甲").accountId
            ai = accounts.create(ActorType.AI, RegisterChannel.AGENT, "智能体乙").accountId
            bystander = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "真人丙").accountId
            humanToken = issueSession(human)
            bystanderToken = issueSession(bystander)
            val credentials = AgentCredentialService(db)
            aiAgentToken = issueAgent(credentials, ai)
            humanAgentToken = issueAgent(credentials, human)
            val limits = GroupLimits(maxMembersPerGroup = 20, maxGroupsPerAccount = 10)
            groups = GroupService(db, limits)
            members = GroupMemberService(db, limits)
        }

        private fun issueSession(accountId: String): String {
            seq += 1
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "groupevent-device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        private fun issueAgent(credentials: AgentCredentialService, accountId: String): String =
            credentials.issue(accountId, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now()).token

        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val sessions = DeviceSessionService(db)
            val credentials = AgentCredentialService(db)
            val authResolver = CallerAuthResolver(credentials, sessions)
            val agentResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            fun newPipeline(resolver: CallerAuthResolver) = WritePipeline(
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
            val pipeline = newPipeline(authResolver)
            val agentPipeline = newPipeline(agentResolver)
            test.application {
                routing {
                    groupAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        groups = groups,
                        members = members,
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        readDefaultLimit = readDefaultLimit,
                        maxLimit = maxLimit,
                    )
                    groupAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        groups = groups,
                        members = members,
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        readDefaultLimit = readDefaultLimit,
                        maxLimit = maxLimit,
                    )
                    // 群消息零新增路由（H09 / FR-MSG-020）：完全走既有会话消息面，双面各挂一次
                    appV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        conversations = openchat.core.conversation.ConversationService(db),
                        messages = openchat.core.message.MessageService(db),
                        readPositions = openchat.core.message.ReadPositionService(db),
                        conversationList = openchat.core.conversation.ConversationListReadModel(db),
                        syncService = openchat.core.message.ConversationSyncService(db),
                        lifecycle = openchat.core.message.MessageLifecycleService(db),
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        sessionDefaultLimit = readDefaultLimit,
                        searchDefaultLimit = readDefaultLimit,
                        maxLimit = maxLimit,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = true,
                    )
                    agentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        conversations = openchat.core.conversation.ConversationService(db),
                        messages = openchat.core.message.MessageService(db),
                        readPositions = openchat.core.message.ReadPositionService(db),
                        conversationList = openchat.core.conversation.ConversationListReadModel(db),
                        syncService = openchat.core.message.ConversationSyncService(db),
                        lifecycle = openchat.core.message.MessageLifecycleService(db),
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        sessionDefaultLimit = readDefaultLimit,
                        searchDefaultLimit = readDefaultLimit,
                        maxLimit = maxLimit,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = true,
                    )
                }
            }
            return test.createClient { }
        }
    }

    // ---------- HTTP 便捷方法 ----------

    private suspend fun HttpClient.write(
        method: String,
        path: String,
        token: String,
        body: String? = null,
        base: String = "/api/app/v1",
    ): HttpResponse {
        val full = "$base$path"
        val builder: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "evt-${System.nanoTime()}")
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        return when (method) {
            "POST" -> post(full, builder)
            "PATCH" -> patch(full, builder)
            "DELETE" -> delete(full, builder)
            else -> error("未登记方法: $method")
        }
    }

    private suspend fun HttpClient.read(path: String, token: String, base: String = "/api/app/v1"): HttpResponse =
        get("$base$path") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
        }

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    /** 某账号收到的事件（按资源定位，跳过账号级噪声事件）。 */
    private fun eventsFor(db: SqliteDatabase, accountId: String, resourceId: String): List<EventRow> =
        EventService(db).eventsAfter(accountId, 0L, 1_000).filter { it.resourceId == resourceId }

    private fun eventTypesFor(db: SqliteDatabase, accountId: String, resourceId: String): List<String> =
        eventsFor(db, accountId, resourceId).map { it.eventType }.distinct().sorted()

    /** 事件行是否已写入事件表（不经过投递面过滤；事件不可变，落库即事实）。 */
    private fun dissolvedStored(db: SqliteDatabase, conversationId: String): Boolean =
        db.connection.prepareStatement(
            "SELECT 1 FROM event WHERE event_type = 'conversation.group_dissolved' AND resource_id = ? LIMIT 1",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.executeQuery().use { rs -> rs.next() }
        }

    // ---------- 1. 真人与 AI 成员收到语义一致的事件（本任务 DoD 主判据） ----------

    @Test
    fun `human and ai members receive semantically identical group events`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 真人建群并把 AI 账号拉进群（FR-GRP-005：Agent 账号是普通成员，无分档）
            val created = client.write(
                "POST", "/groups", stack.humanToken,
                """{"name":"对等群","member_account_ids":["${stack.ai}"]}""",
            )
            created.status shouldBe HttpStatusCode.OK
            val conversationId = dataOf(created.bodyAsText())["conversation_id"]!!.jsonPrimitive.content

            // 群创建事件：真人 owner 与 AI 成员各一行，语义一致
            val humanCreate = eventsFor(stack.db, stack.human, conversationId)
                .filter { it.eventType == "conversation.group_created" }
            val aiCreate = eventsFor(stack.db, stack.ai, conversationId)
                .filter { it.eventType == "conversation.group_created" }
            humanCreate.size shouldBe 1
            aiCreate.size shouldBe 1

            // 除接收账号外逐字段相同：同一 event_type / version / resource / actor / payload
            val h = humanCreate.single()
            val a = aiCreate.single()
            h.eventType shouldBe a.eventType
            h.eventVersion shouldBe a.eventVersion
            h.resourceType shouldBe a.resourceType
            h.resourceId shouldBe a.resourceId
            h.actorAccountId shouldBe a.actorAccountId
            h.payload shouldBe a.payload
            h.source shouldBe a.source
            // 接收账号按人分开（每接收账号一行），这是唯一差异
            h.recipientAccountId shouldBe stack.human
            a.recipientAccountId shouldBe stack.ai

            // 群消息：真人经 App 面发送，AI 成员与真人成员拿到同一 message.created 语义
            val sent = client.write(
                "POST", "/conversations/$conversationId/messages", stack.humanToken,
                """{"type":"text","content":"群内对等消息"}""",
            )
            sent.status shouldBe HttpStatusCode.OK
            val messageId = dataOf(sent.bodyAsText())["message_id"]!!.jsonPrimitive.content

            val humanMsgEvents = eventsFor(stack.db, stack.human, messageId)
                .filter { it.eventType == "message.created" }
            val aiMsgEvents = eventsFor(stack.db, stack.ai, messageId)
                .filter { it.eventType == "message.created" }
            humanMsgEvents.size shouldBe 1
            aiMsgEvents.size shouldBe 1
            // 真人与 AI 成员的消息事件语义完全一致（H09：无第二套消息逻辑）
            humanMsgEvents.single().payload shouldBe aiMsgEvents.single().payload
            humanMsgEvents.single().eventVersion shouldBe aiMsgEvents.single().eventVersion
            humanMsgEvents.single().actorAccountId shouldBe stack.human
        }
    }

    // ---------- 2. Agent 面发起群操作产生同类事件（FR-GRP-005 对等接口与事件） ----------

    @Test
    fun `agent face emits the same group event set as the app face`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // Agent 面建群（凭证绑定 AI 账号）：事件接收面 = 有效成员全集，含发起者本人
            val created = client.write(
                "POST", "/groups", stack.aiAgentToken,
                """{"name":"Agent 建群","member_account_ids":["${stack.human}","${stack.bystander}"]}""",
                base = "/api/agent/v1",
            )
            created.status shouldBe HttpStatusCode.OK
            val conversationId = dataOf(created.bodyAsText())["conversation_id"]!!.jsonPrimitive.content
            // 群创建事件对三个成员各一行（真人与 AI 同面）
            eventTypesFor(stack.db, stack.human, conversationId) shouldContain "conversation.group_created"
            eventTypesFor(stack.db, stack.bystander, conversationId) shouldContain "conversation.group_created"

            // Agent 面改名（owner 是 AI 账号本人）→ group_updated
            val renamed = client.write(
                "PATCH", "/groups/$conversationId", stack.aiAgentToken,
                """{"name":"Agent 改名后"}""", base = "/api/agent/v1",
            )
            renamed.status shouldBe HttpStatusCode.OK
            eventTypesFor(stack.db, stack.human, conversationId) shouldContain "conversation.group_updated"

            // Agent 面移除成员 → member_removed，且被移除者此后不再收到该群事件（AC-20 回归）
            val removed = client.write(
                "DELETE", "/groups/$conversationId/members/${stack.bystander}", stack.aiAgentToken,
                base = "/api/agent/v1",
            )
            removed.status shouldBe HttpStatusCode.OK
            eventTypesFor(stack.db, stack.human, conversationId) shouldContain "conversation.member_removed"
            // 被移除者不收到「移除自己」之后的事件（投递时刻过滤，T-P6-03）
            val bystanderTypes = eventTypesFor(stack.db, stack.bystander, conversationId)
            bystanderTypes shouldNotContain "conversation.member_removed"

            // Agent 面解散 → group_dissolved
            val dissolved = client.write(
                "DELETE", "/groups/$conversationId", stack.aiAgentToken, base = "/api/agent/v1",
            )
            dissolved.status shouldBe HttpStatusCode.OK
            // 群解散事件已发射并落库（审计不可变）——但投递时刻群已解散，全员按 AC-20 不可交付，
            // 因此「已发射」用事件表直接核对，而不是用投递面（T-P6-03 谓词的同口径副产物）。
            dissolvedStored(stack.db, conversationId) shouldBe true
            eventTypesFor(stack.db, stack.human, conversationId) shouldNotContain "conversation.group_dissolved"
        }
    }

    // ---------- 3. 群消息双入口对等：Agent 发送的消息真人可读，事件语义一致 ----------

    @Test
    fun `group messages are equivalent across app and agent entry points`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val created = client.write(
                "POST", "/groups", stack.humanToken,
                """{"name":"双向消息群","member_account_ids":["${stack.ai}"]}""",
            )
            created.status shouldBe HttpStatusCode.OK
            val conversationId = dataOf(created.bodyAsText())["conversation_id"]!!.jsonPrimitive.content

            // App 面发送 → Agent 面（AI 成员）可读历史，且事件语义一致
            val appSent = client.write(
                "POST", "/conversations/$conversationId/messages", stack.humanToken,
                """{"type":"text","content":"真人说的话"}""",
            )
            appSent.status shouldBe HttpStatusCode.OK
            val appMessageId = dataOf(appSent.bodyAsText())["message_id"]!!.jsonPrimitive.content

            val aiHistory = client.read("/conversations/$conversationId/messages", stack.aiAgentToken, base = "/api/agent/v1")
            aiHistory.status shouldBe HttpStatusCode.OK
            aiHistory.bodyAsText() shouldContainText appMessageId

            // Agent 面发送 → 真人成员可读，事件同样对真人可见（source=agent 受 CFG-34 门控但事件不缺失）
            val agentSent = client.write(
                "POST", "/conversations/$conversationId/messages", stack.aiAgentToken,
                """{"type":"text","content":"AI 说的话"}""", base = "/api/agent/v1",
            )
            agentSent.status shouldBe HttpStatusCode.OK
            val agentMessageId = dataOf(agentSent.bodyAsText())["message_id"]!!.jsonPrimitive.content

            val humanHistory = client.read("/conversations/$conversationId/messages", stack.humanToken)
            humanHistory.status shouldBe HttpStatusCode.OK
            humanHistory.bodyAsText() shouldContainText agentMessageId

            // 两条消息的事件在真人与 AI 两个接收面上都存在且语义一致（H09 无第二套逻辑）
            listOf(appMessageId, agentMessageId).forEach { messageId ->
                val humanEvent = eventsFor(stack.db, stack.human, messageId)
                    .filter { it.eventType == "message.created" }.single()
                val aiEvent = eventsFor(stack.db, stack.ai, messageId)
                    .filter { it.eventType == "message.created" }.single()
                humanEvent.payload shouldBe aiEvent.payload
                humanEvent.eventVersion shouldBe aiEvent.eventVersion
            }
        }
    }

    // ---------- 4. 群事件按成员变更逐步累积（退出 / 邀请 / 接受完整链路） ----------

    @Test
    fun `invite join leave events reach every active member at each step`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val created = client.write(
                "POST", "/groups", stack.humanToken, """{"name":"成员链路群"}""",
            )
            created.status shouldBe HttpStatusCode.OK
            val conversationId = dataOf(created.bodyAsText())["conversation_id"]!!.jsonPrimitive.content

            // 邀请 AI 成员 → member_invited（FR-GRP-005：Agent 账号与真人同一条路径）
            val invited = client.write(
                "POST", "/groups/$conversationId/invites", stack.humanToken,
                """{"account_id":"${stack.ai}"}""",
            )
            invited.status shouldBe HttpStatusCode.OK
            eventTypesFor(stack.db, stack.ai, conversationId) shouldContain "conversation.member_invited"
            eventTypesFor(stack.db, stack.human, conversationId) shouldContain "conversation.member_invited"

            // 接受（首版邀请即加入，接受为幂等确认 D-A-100）：不重复产生业务副作用
            val accepted = client.write(
                "POST", "/groups/$conversationId/invites/accept", stack.aiAgentToken,
                """{"account_id":"${stack.ai}"}""", base = "/api/agent/v1",
            )
            accepted.status shouldBe HttpStatusCode.OK
            // 邀请与加入事件都已登记（mamber_joined 由 invite 路径发射）
            val types = eventTypesFor(stack.db, stack.ai, conversationId)
            types shouldContain "conversation.member_joined"

            // AI 主动退出（Agent 面）→ member_left，且退出后不再收到后续事件
            val left = client.write(
                "POST", "/groups/$conversationId/leave", stack.aiAgentToken, base = "/api/agent/v1",
            )
            left.status shouldBe HttpStatusCode.OK
            eventTypesFor(stack.db, stack.human, conversationId) shouldContain "conversation.member_left"
            // 退出者自己不再收到「自己退出」这一事件（接收面取变更后 active 全集）
            eventTypesFor(stack.db, stack.ai, conversationId) shouldNotContain "conversation.member_left"
        }
    }
}
