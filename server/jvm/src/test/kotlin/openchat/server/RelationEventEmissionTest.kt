package openchat.server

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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.account.AccountProfileService
import openchat.core.account.AccountService
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.PasswordHashParams
import openchat.core.event.EventRow
import openchat.core.event.EventService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.relation.RelationRequestService
import openchat.core.relation.RelationService
import openchat.registration.RegistrationInviteService
import openchat.registration.RegistrationPolicy
import openchat.registration.RegistrationService
import openchat.registration.VerificationMethod
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 关系事件发射（KI-008 清偿 / D-A-187—D-A-189）。
 *
 * `contracts/events.yaml` 26—32 行登记的关系事件在 T-P1-05 / T-P6-11 均未发射
 * （D-A-126 遗留，`docs/known-issues.md` KI-008）。本类断言 6 类由关系域发射的事件
 * 在生产装配下真实落库，且接收面、来源、幂等与失败回滚口径符合 D-A-188：
 *
 * - 接收面**恒为对方**（申请创建 → 接收方；接受 / 拒绝 → 发起方；取消 → 接收方），
 *   `relation.removed` 是双边事实 → 双方各一行；`relation.blocked` 只通知屏蔽发起者
 *   （通知被屏蔽方等于泄露屏蔽行为，FR-GOV-004）；
 * - 信封 `source` 取真实调用方来源（App 设备会话 = `app`，Agent 凭证 = `agent`），
 *   不由域层硬编码；
 * - 幂等重放（同幂等键）与重复屏蔽不产生第二行事件；状态守卫失败整事务回滚，
 *   事件随之不落；
 * - `relation.reported` 不属两个关系服务的职责（举报写面在 `server/governance`），
 *   本类不为其发明发射点（D-A-189）。
 *
 * 零新增契约面：只用既有 41 码、既有事件登记项、CHG-020 既有路由。
 */
class RelationEventEmissionTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"

    private val hashParams = PasswordHashParams(
        iterations = PasswordHashParams.MIN_ITERATIONS,
        saltBytes = PasswordHashParams.MIN_SALT_BYTES,
        keyBits = PasswordHashParams.MIN_KEY_BITS,
    )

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

    /** 生产同形装配：匿名注册 / 登录面 + 关系双面（标准写读管线）。 */
    private inner class Stack {
        val db: SqliteDatabase
        val registration: RegistrationService
        val relations: RelationService
        val requests: RelationRequestService
        private val limits = AuthRouteLimits(
            sessionTtlSeconds = 3600,
            credentialTtlSeconds = 3600,
            credentialMaxPerAccount = 5,
        )

        init {
            val dir = Path.of("build", "test-data", "relevents-${System.nanoTime()}").toAbsolutePath()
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
            registration = RegistrationService(
                db = db,
                policy = RegistrationPolicy(
                    selfRegistrationEnabled = true,
                    verificationMethod = VerificationMethod.INVITE_CODE,
                    dailyQuotaPerSource = 10,
                    rateLimitRequests = 20,
                    rateLimitWindowSeconds = 60,
                    retryAfterSeconds = 30,
                ),
                inviteService = RegistrationInviteService(db),
            )
            relations = RelationService(db)
            requests = RelationRequestService(db)
        }

        fun inviteCode(): String = RegistrationInviteService(db).issue(
            method = VerificationMethod.INVITE_CODE,
            maxUses = 10,
            ttlSeconds = 3600,
            now = UtcClock.now(),
        ).code

        private fun newPipeline(resolver: CallerAuthResolver) = WritePipeline(
            db = db,
            authResolver = resolver,
            idempotency = WriteIdempotencyService(db),
            audit = ApiRequestAuditWriter(),
            rateLimiter = RateLimiter(1000),
            protectionBus = ResourceProtectionBus(),
            idempotencyTtlSeconds = 1800,
            retryAfterSeconds = 30,
            sourceTagEnabled = true,
        )

        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val sessions = DeviceSessionService(db)
            val credentials = AgentCredentialService(db)
            val authResolver = CallerAuthResolver(credentials, sessions)
            val agentResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            val pipeline = newPipeline(authResolver)
            val agentPipeline = newPipeline(agentResolver)
            val profiles = AccountProfileService(db)
            val accounts = AccountService(db)
            test.application {
                routing {
                    authAppV1(
                        db = db,
                        registration = registration,
                        limits = limits,
                        passwordHashParams = hashParams,
                    )
                    authAgentV1(
                        db = db,
                        registration = registration,
                        limits = limits,
                        passwordHashParams = hashParams,
                    )
                    relationAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        relations = relations,
                        requests = requests,
                        accounts = accounts,
                        profiles = profiles,
                    )
                    relationAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        relations = relations,
                        requests = requests,
                        accounts = accounts,
                        profiles = profiles,
                    )
                }
            }
            return test.createClient { }
        }

        fun sessionToken(accountId: String): String {
            seq += 1
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "rel-device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        fun agentToken(accountId: String): String = AgentCredentialService(db).issue(
            accountId,
            maxPerAccount = 5,
            ttlSeconds = 3600,
            now = UtcClock.now(),
        ).token

        /** 账号收到的关系事件（按类型过滤，升序）。 */
        fun relationEvents(accountId: String, type: EventType): List<EventRow> =
            EventService(db).eventsAfter(accountId, 0L, 500).filter {
                it.eventType == type.id && it.recipientAccountId == accountId
            }
    }

    private suspend fun HttpClient.registerHuman(
        username: String,
        displayName: String,
    ): String {
        val response = post("/api/app/v1/auth/registrations") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "reg-${System.nanoTime()}")
            contentType(ContentType.Application.Json)
            setBody(
                """{"display_name":"$displayName","username":"$username",""" +
                    """"password":"admin-pass-1","device_id":"dev-${System.nanoTime()}"}""",
            )
        }
        response.status shouldBe HttpStatusCode.OK
        return dataOf(response.bodyAsText())["account_id"]!!.jsonPrimitive.content
    }

    private suspend fun HttpClient.requestRelation(
        token: String,
        recipientId: String,
        base: String = "/api/app/v1",
        idempotencyKey: String = "rel-${System.nanoTime()}",
    ): HttpResponse = post("$base/relations/requests") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"recipient_account_id":"$recipientId"}""")
    }

    private suspend fun HttpClient.acceptRelation(
        token: String,
        requestId: String,
        base: String = "/api/app/v1",
    ): HttpResponse = post("$base/relations/requests/$requestId/acceptance") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", "acc-${System.nanoTime()}")
    }

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    // ---------------- ① 创建 / 接受（真实 HTTP + 双面来源） ----------------

    @Test
    fun `request creation and acceptance emit to the counterpart with the real caller source`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val requesterId = client.registerHuman("rel-a1", "甲")
            val recipientId = client.registerHuman("rel-b1", "乙")
            val requesterToken = stack.sessionToken(requesterId)
            val recipientToken = stack.sessionToken(recipientId)

            // App 面发起申请 → 只有接收方得一行 request_created，来源 = app
            val created = client.requestRelation(requesterToken, recipientId)
            created.status shouldBe HttpStatusCode.OK
            val requestId = dataOf(created.bodyAsText())["request_id"]!!.jsonPrimitive.content

            val recipientCreated =
                stack.relationEvents(recipientId, EventType.RELATION_REQUEST_CREATED)
            recipientCreated.size shouldBe 1
            recipientCreated.first().actorAccountId shouldBe requesterId
            recipientCreated.first().source shouldBe Source.APP
            recipientCreated.first().resourceType shouldBe "relation_request"
            recipientCreated.first().resourceId shouldBe requestId
            stack.relationEvents(requesterId, EventType.RELATION_REQUEST_CREATED).size shouldBe 0

            // Agent 面接受（同一实现 R06）→ 只有发起方得一行 request_accepted，来源 = agent
            val agentToken = stack.agentToken(recipientId)
            client.acceptRelation(agentToken, requestId, base = "/api/agent/v1").status shouldBe
                HttpStatusCode.OK

            val requesterAccepted =
                stack.relationEvents(requesterId, EventType.RELATION_REQUEST_ACCEPTED)
            requesterAccepted.size shouldBe 1
            requesterAccepted.first().actorAccountId shouldBe recipientId
            requesterAccepted.first().source shouldBe Source.AGENT
            requesterAccepted.first().resourceId shouldBe requestId
            stack.relationEvents(recipientId, EventType.RELATION_REQUEST_ACCEPTED).size shouldBe 0
        }
    }

    // ---------------- ② 拒绝 / 取消（接收面方向相反） ----------------

    @Test
    fun `rejection notifies the requester and cancellation notifies the recipient`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val alice = client.registerHuman("rel-a2", "甲")
            val bob = client.registerHuman("rel-b2", "乙")
            val carol = client.registerHuman("rel-c2", "丙")
            val dave = client.registerHuman("rel-d2", "丁")

            val rejected = client.requestRelation(stack.sessionToken(alice), bob)
            rejected.status shouldBe HttpStatusCode.OK
            val rejectedId = dataOf(rejected.bodyAsText())["request_id"]!!.jsonPrimitive.content
            stack.requests.reject(rejectedId, byAccountId = bob, now = UtcClock.now())

            val rejectedEvents = stack.relationEvents(alice, EventType.RELATION_REQUEST_REJECTED)
            rejectedEvents.size shouldBe 1
            rejectedEvents.first().actorAccountId shouldBe bob
            rejectedEvents.first().resourceId shouldBe rejectedId
            stack.relationEvents(bob, EventType.RELATION_REQUEST_REJECTED).size shouldBe 0

            val cancelled = client.requestRelation(stack.sessionToken(carol), dave)
            cancelled.status shouldBe HttpStatusCode.OK
            val cancelledId = dataOf(cancelled.bodyAsText())["request_id"]!!.jsonPrimitive.content
            stack.requests.cancel(cancelledId, byAccountId = carol, now = UtcClock.now())

            val cancelledEvents = stack.relationEvents(dave, EventType.RELATION_REQUEST_CANCELLED)
            cancelledEvents.size shouldBe 1
            cancelledEvents.first().actorAccountId shouldBe carol
            cancelledEvents.first().resourceId shouldBe cancelledId
            stack.relationEvents(carol, EventType.RELATION_REQUEST_CANCELLED).size shouldBe 0
        }
    }

    // ---------------- ③ 解除（双边）/ 屏蔽（仅发起者） ----------------

    @Test
    fun `removal notifies both parties while a block only notifies the blocker`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val alice = client.registerHuman("rel-a3", "甲")
            val bob = client.registerHuman("rel-b3", "乙")

            val created = client.requestRelation(stack.sessionToken(alice), bob)
            val requestId = dataOf(created.bodyAsText())["request_id"]!!.jsonPrimitive.content
            client.acceptRelation(stack.sessionToken(bob), requestId).status shouldBe HttpStatusCode.OK

            val relation = stack.relations.relationBetween(alice, bob)!!
            stack.relations.dissolve(alice, bob, now = UtcClock.now())

            // 解除是双边事实：双方各恰一行，动作发起者 = alice
            listOf(alice, bob).forEach { accountId ->
                val events = stack.relationEvents(accountId, EventType.RELATION_REMOVED)
                events.size shouldBe 1
                events.first().actorAccountId shouldBe alice
                events.first().resourceType shouldBe "relation"
                events.first().resourceId shouldBe relation.relationId
            }

            // 屏蔽：只有屏蔽发起者本人得一行（通知被屏蔽方 = 泄露屏蔽行为，FR-GOV-004）
            stack.relations.block(alice, bob, now = UtcClock.now(), source = Source.AGENT)
            val blockerEvents = stack.relationEvents(alice, EventType.RELATION_BLOCKED)
            blockerEvents.size shouldBe 1
            blockerEvents.first().source shouldBe Source.AGENT
            blockerEvents.first().resourceId shouldBe bob
            stack.relationEvents(bob, EventType.RELATION_BLOCKED).size shouldBe 0
        }
    }

    // ---------------- ④ 幂等作用域 = 发起人（D-A-212 / KI-016） ----------------

    @Test
    fun `two accounts sharing one idempotency key both reach the recipient`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val alice = client.registerHuman("rel-a5", "甲")
            val bob = client.registerHuman("rel-b5", "乙")
            val carol = client.registerHuman("rel-c5", "丙")
            val dave = client.registerHuman("rel-d5", "丁")
            val aliceToken = stack.sessionToken(alice)
            val carolToken = stack.sessionToken(carol)

            // 客户端按请求体摘要派生幂等键 → 两个账号对各自目标发同一句话时键值相同
            val shared = "body-digest-c5f0a1"

            val first = client.requestRelation(aliceToken, bob, idempotencyKey = shared)
            val second = client.requestRelation(carolToken, dave, idempotencyKey = shared)
            first.status shouldBe HttpStatusCode.OK
            // 关键断言：丙不能因为甲占用了该键而被 409 拒绝
            second.status shouldBe HttpStatusCode.OK
            (dataOf(first.bodyAsText())["request_id"]?.jsonPrimitive?.content !=
                dataOf(second.bodyAsText())["request_id"]?.jsonPrimitive?.content) shouldBe true

            // 各自接收方各得一行创建事件
            stack.relationEvents(bob, EventType.RELATION_REQUEST_CREATED).size shouldBe 1
            stack.relationEvents(dave, EventType.RELATION_REQUEST_CREATED).size shouldBe 1

            // 同一发起人同键重放仍幂等（不新增、不产生第二行事件）
            val replay = client.requestRelation(aliceToken, bob, idempotencyKey = shared)
            replay.status shouldBe HttpStatusCode.OK
            dataOf(replay.bodyAsText())["request_id"] shouldBe
                dataOf(first.bodyAsText())["request_id"]
            stack.relationEvents(bob, EventType.RELATION_REQUEST_CREATED).size shouldBe 1
        }
    }

    // ---------------- ⑤ 幂等重放与状态守卫失败不产生第二行 ----------------

    @Test
    fun `idempotent replays and rejected state transitions never duplicate events`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val alice = client.registerHuman("rel-a4", "甲")
            val bob = client.registerHuman("rel-b4", "乙")
            val aliceToken = stack.sessionToken(alice)

            // 同幂等键重放：两次请求同一 request_id，接收方仍只有一行事件
            val key = "rel-replay-ki008"
            val first = client.requestRelation(aliceToken, bob, idempotencyKey = key)
            val second = client.requestRelation(aliceToken, bob, idempotencyKey = key)
            first.status shouldBe HttpStatusCode.OK
            second.status shouldBe HttpStatusCode.OK
            dataOf(first.bodyAsText())["request_id"] shouldBe dataOf(second.bodyAsText())["request_id"]
            stack.relationEvents(bob, EventType.RELATION_REQUEST_CREATED).size shouldBe 1

            // 状态守卫失败（重复终结）抛错且不产生第二行事件
            val requestId = dataOf(first.bodyAsText())["request_id"]!!.jsonPrimitive.content
            stack.requests.accept(requestId, byAccountId = bob, now = UtcClock.now())
            runCatching { stack.requests.accept(requestId, byAccountId = bob, now = UtcClock.now()) }
                .isFailure shouldBe true
            stack.relationEvents(alice, EventType.RELATION_REQUEST_ACCEPTED).size shouldBe 1

            // 重复屏蔽（幂等）不产生第二行
            stack.relations.block(alice, bob, now = UtcClock.now())
            stack.relations.block(alice, bob, now = UtcClock.now())
            stack.relationEvents(alice, EventType.RELATION_BLOCKED).size shouldBe 1

            // 契约封闭：本类只使用登记在册的关系事件（无发明）
            val registered = listOf(
                EventType.RELATION_REQUEST_CREATED,
                EventType.RELATION_REQUEST_ACCEPTED,
                EventType.RELATION_REQUEST_REJECTED,
                EventType.RELATION_REQUEST_CANCELLED,
                EventType.RELATION_REMOVED,
                EventType.RELATION_BLOCKED,
                EventType.RELATION_REPORTED,
            ).map { it.id }.toSet()
            registered.size shouldBe 7
            registered.all { it.startsWith("relation.") } shouldBe true
        }
    }
}
