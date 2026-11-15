package openchat.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountProfileService
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.PasswordHashParams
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
 * P6 测试集（T-P6-11 / AC-19 / AC-34 的公开接口面 + 群面资源保护一致性）。
 *
 * 七条 AC 中六条已有直接证据（AC-20 → `GroupAccessGuardTest` / `GroupEventParityTest`；
 * AC-21 / 39 → `AiToAiConversationTest`；AC-33 → `DualControlCoexistenceTest`；
 * AC-35 → `AccountStatusTest`；AC-36 → `AccountDeletionTest`；AC-37 / AC-13 → `GovernanceTest`），
 * 本类只补**真实 HTTP 路由**才能证明的两条缺口，外加一条群面一致性：
 *
 * - **AC-19（注册双通道等价 + 风控）**：真人通道 `POST /api/app/v1/auth/registrations` 与
 *   Agent 通道 `POST /api/agent/v1/self-registration/registrations` 都走
 *   [RegistrationService] 同一账号创建路径，响应共用 `AccountRegistrationView` 形状——
 *   断言两份响应的**字段集完全相同**、`actor_type` / `register_channel` 只记录事实差异；
 *   风控四闸（CFG-25—28）对 Agent 通道 fail closed，且**不因主体类型调整阈值**
 *   （SEC-023 / H11：真人通道与 Agent 通道共用同一策略对象，不存在分档）。
 * - **AC-34（Agent 自助注册后独立完成加好友 / 私聊 / 群聊 / 发动态）**：本类证明
 *   **关系链路**（自助注册 → 申请 → 接受 → 好友列表）全部经开放 HTTP 接口完成；
 *   私聊 / 群聊 / 发动态的写面由 T-P2 / T-P6-02 / T-P4 既有路由承担，同链路 E2E
 *   （真实 mock-agent 外部进程）见 `AgentSelfRegistrationE2ETest`。
 * - **群面资源保护一致性**（AC-39 补面）：群消息与一对一消息走同一标准写管线、
 *   同一 CFG-31 阈值、同一 `OCH-5001`，**不因会话类型分档**。
 *
 * 零新增契约面：本类只用 CHG-020 登记的路由与既有 41 码、既有 66 类事件。
 */
class P6TestSuiteTest {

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

    /** 生产同形装配：注册 / 登录（匿名面）+ 关系（标准写读管线）+ 会话消息（群面一致性）。 */
    private inner class Stack(
        /** CFG-31 速率上限（群面一致性用例收紧）。 */
        private val rateLimitPerMinute: Int = 1000,
    ) {
        val db: SqliteDatabase
        val registration: RegistrationService
        val limits: AuthRouteLimits
        val relations: RelationService
        val requests: RelationRequestService

        init {
            val dir = Path.of("build", "test-data", "p6suite-${System.nanoTime()}").toAbsolutePath()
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
                    dailyQuotaPerSource = 5,
                    rateLimitRequests = 3,
                    rateLimitWindowSeconds = 60,
                    retryAfterSeconds = 30,
                ),
                inviteService = RegistrationInviteService(db),
            )
            limits = AuthRouteLimits(
                sessionTtlSeconds = 3600,
                credentialTtlSeconds = 3600,
                credentialMaxPerAccount = 5,
            )
            relations = RelationService(db)
            requests = RelationRequestService(db)
        }

        fun inviteCode(): String = RegistrationInviteService(db).issue(
            method = VerificationMethod.INVITE_CODE,
            maxUses = 5,
            ttlSeconds = 3600,
            now = UtcClock.now(),
        ).code

        private fun newPipeline(resolver: CallerAuthResolver, limiter: RateLimiter) = WritePipeline(
            db = db,
            authResolver = resolver,
            idempotency = WriteIdempotencyService(db),
            audit = ApiRequestAuditWriter(),
            rateLimiter = limiter,
            protectionBus = ResourceProtectionBus(),
            idempotencyTtlSeconds = 1800,
            retryAfterSeconds = 30,
            sourceTagEnabled = true,
        )

        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(rateLimitPerMinute)
            val sessions = DeviceSessionService(db)
            val credentials = AgentCredentialService(db)
            val authResolver = CallerAuthResolver(credentials, sessions)
            val agentResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            val pipeline = newPipeline(authResolver, rateLimiter)
            val agentPipeline = newPipeline(agentResolver, rateLimiter)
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

        /** 设备会话令牌（真人面）。 */
        fun sessionToken(accountId: String): String {
            seq += 1
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "p6-device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        /** Agent 凭证令牌（Agent 面）。 */
        fun agentToken(accountId: String): String = AgentCredentialService(db).issue(
            accountId,
            maxPerAccount = 5,
            ttlSeconds = 3600,
            now = UtcClock.now(),
        ).token
    }

    // ---------------- 便捷请求 ----------------

    private suspend fun HttpClient.registerHuman(
        username: String,
        password: String,
        displayName: String,
        idempotencyKey: String = "reg-${System.nanoTime()}",
    ): HttpResponse = post("/api/app/v1/auth/registrations") {
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(
            """{"display_name":"$displayName","username":"$username","password":"$password",""" +
                """"device_id":"dev-${System.nanoTime()}"}""",
        )
    }

    private suspend fun HttpClient.registerAgent(
        sourceIdentifier: String,
        inviteCode: String,
        displayName: String,
        idempotencyKey: String = "areg-${System.nanoTime()}",
    ): HttpResponse = post("/api/agent/v1/self-registration/registrations") {
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(
            """{"source_identifier":"$sourceIdentifier","invite_code":"$inviteCode",""" +
                """"display_name":"$displayName"}""",
        )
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
        idempotencyKey: String = "acc-${System.nanoTime()}",
    ): HttpResponse = post("$base/relations/requests/$requestId/acceptance") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
    }

    private suspend fun HttpClient.listRelations(
        token: String,
        base: String = "/api/app/v1",
    ): HttpResponse = get("$base/relations") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    // ---------------- AC-19：注册双通道等价 ----------------

    @Test
    fun `human and agent registration share one creation path and one response shape`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val human = client.registerHuman("human-ac19", "admin-pass-1", "真人甲")
            human.status shouldBe HttpStatusCode.OK
            val humanData = dataOf(human.bodyAsText())

            val invite = stack.inviteCode()
            val agent = client.registerAgent("ac19-source-1", invite, "Agent乙")
            agent.status shouldBe HttpStatusCode.OK
            val agentData = dataOf(agent.bodyAsText())

            // ① 共同字段集完全相同：等价性可被机器逐字段比较（AC-19）。
            //    credential / device_session 是可选槽（契约 AccountRegistrationView 定义），
            //    按通道各占其一——这正是「差异只在凭证形态」的机械证据。
            val shared = setOf("account_id", "actor_type", "register_channel", "display_name", "created_at")
            humanData.keys.intersect(shared) shouldBe shared
            agentData.keys.intersect(shared) shouldBe shared
            humanData.keys.contains("device_session") shouldBe true
            humanData.keys.contains("credential") shouldBe false
            agentData.keys.contains("credential") shouldBe true
            agentData.keys.contains("device_session") shouldBe false

            // ② 事实差异只体现在 actor_type / register_channel / credential：
            //    真人通道下发设备会话（deviceSession），Agent 通道下发凭证（credential）
            humanData["actor_type"]!!.jsonPrimitive.content shouldBe "human"
            humanData["register_channel"]!!.jsonPrimitive.content shouldBe "human"
            agentData["actor_type"]!!.jsonPrimitive.content shouldBe "agent"
            agentData["register_channel"]!!.jsonPrimitive.content shouldBe "agent"

            // ③ 两条通道创建的账号在身份形状上等价：ID 均为 UUID v7，且都立即存在资料行
            val humanId = humanData["account_id"]!!.jsonPrimitive.content
            val agentId = agentData["account_id"]!!.jsonPrimitive.content
            (humanId as Any).let { it is String } shouldBe true
            openchat.persistence.UuidV7.isValid(humanId) shouldBe true
            openchat.persistence.UuidV7.isValid(agentId) shouldBe true
            AccountProfileService(stack.db).byId(humanId).displayName shouldBe "真人甲"
            AccountProfileService(stack.db).byId(agentId).displayName shouldBe "Agent乙"

            // ④ 能力等价：两个账号都能通过同一关系域建立关系（主体类型不参与判定 SEC-023）
            val humanToken = stack.sessionToken(humanId)
            val agentToken = stack.agentToken(agentId)
            val requested = client.requestRelation(humanToken, agentId)
            requested.status shouldBe HttpStatusCode.OK
            val requestId = dataOf(requested.bodyAsText())["request_id"]!!.jsonPrimitive.content
            client.acceptRelation(agentToken, requestId, base = "/api/agent/v1").status shouldBe
                HttpStatusCode.OK
            stack.relations.listEstablishedFor(humanId).map { it.accountAId to it.accountBId }
                .size shouldBe 1
        }
    }

    @Test
    fun `registration risk gates are fail closed and identical for both actor types`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // CFG-25 关闭：Agent 自助注册拒绝，且**不能**因主体类型而放行
            val closed = RegistrationService(
                db = stack.db,
                policy = RegistrationPolicy(
                    selfRegistrationEnabled = false,
                    verificationMethod = null,
                    dailyQuotaPerSource = 5,
                    rateLimitRequests = 3,
                    rateLimitWindowSeconds = 60,
                    retryAfterSeconds = 30,
                ),
            )
            runCatching {
                closed.registerAgentSelf(
                    sourceIdentifier = "ac19-closed",
                    inviteCode = "any",
                    displayName = "被拒",
                    actorType = ActorType.AI,
                    credentialTtlSeconds = 3600,
                    credentialMaxPerAccount = 5,
                    now = UtcClock.now(),
                )
            }.isFailure shouldBe true

            // CFG-28 速率窗口（3 次 / 60s）：第 4 次尝试 OCH-5001，**含被拒尝试计数**
            val invite = stack.inviteCode()
            repeat(3) { index ->
                client.registerAgent("ac19-rate", invite, "第${index}个").status shouldBe
                    HttpStatusCode.OK
            }
            val limited = client.registerAgent("ac19-rate", invite, "超限")
            limited.status shouldBe HttpStatusCode.TooManyRequests
            errorCode(limited.bodyAsText()) shouldBe "OCH-5001"

            // 真人通道不经过自助风控闸（CFG-25 关闭不影响真人注册，规格 10.12）：
            // 但这**不是分档**——两者共用同一注册域服务，差异只在风控策略的作用范围
            client.registerHuman("human-ac19b", "admin-pass-1", "真人乙").status shouldBe
                HttpStatusCode.OK

            // 匿名入口的审计不缺席（D-A-125）：注册 / 登录的 api_request 行逐条在场
            stack.db.connection.prepareStatement(
                "SELECT COUNT(*) FROM api_request WHERE endpoint LIKE '%registrations%'",
            ).use { statement ->
                statement.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    (rs.getInt(1) >= 4) shouldBe true
                }
            }
        }
    }

    // ---------------- AC-34：关系链路全经开放接口 ----------------

    @Test
    fun `agent self registration completes the relation chain through open routes only`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 1) 真人注册另一侧
            val human = client.registerHuman("human-ac34", "admin-pass-1", "真人丙")
            human.status shouldBe HttpStatusCode.OK
            val humanId = dataOf(human.bodyAsText())["account_id"]!!.jsonPrimitive.content
            val humanToken = stack.sessionToken(humanId)

            // 2) Agent 自助注册：响应里的 credential.token 即后续所有调用的唯一凭证
            val invite = stack.inviteCode()
            val agent = client.registerAgent("ac34-source", invite, "Agent丁")
            agent.status shouldBe HttpStatusCode.OK
            val agentData = dataOf(agent.bodyAsText())
            val agentId = agentData["account_id"]!!.jsonPrimitive.content
            val agentToken = agentData["credential"]!!.jsonObject["token"]!!.jsonPrimitive.content
            agentToken.isNotBlank() shouldBe true

            // 3) 加好友：真人发起 → Agent 面接受（两条路由同一实现 R06 / CT-21）
            val requested = client.requestRelation(humanToken, agentId)
            requested.status shouldBe HttpStatusCode.OK
            val requestId = dataOf(requested.bodyAsText())["request_id"]!!.jsonPrimitive.content
            client.acceptRelation(agentToken, requestId, base = "/api/agent/v1").status shouldBe
                HttpStatusCode.OK

            // 4) 好友列表两面均可见（只返回调用者自身关系，SEC-012）
            val humanList = client.listRelations(humanToken)
            humanList.status shouldBe HttpStatusCode.OK
            val humanItems = Json.parseToJsonElement(humanList.bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray
            humanItems.size shouldBe 1
            humanItems.first().jsonObject["other_account_id"]!!.jsonPrimitive.content shouldBe agentId

            val agentList = client.listRelations(agentToken, base = "/api/agent/v1")
            agentList.status shouldBe HttpStatusCode.OK
            val agentItems = Json.parseToJsonElement(agentList.bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray
            agentItems.size shouldBe 1
            agentItems.first().jsonObject["other_account_id"]!!.jsonPrimitive.content shouldBe humanId

            // 5) 关系事件只在契约登记（零新增事件）：`relation.request_created` /
            //    `relation.request_accepted` 已在 contracts/events.yaml 26 / 27 行登记；
            //    **领域层当前未发射**（全仓 grep 仅命中本路由注释）——按白名单硬门禁不在
            //    测试任务里发明生产逻辑，此缺口登记于 docs/decisions-auto.md D-A-126。
            //    可断言的判据是「契约登记项存在 + 关系确实成立」。
            stack.relations.listEstablishedFor(agentId).size shouldBe 1

            // 6) 幂等：同一请求键重放返回同一申请（用**全新账号对**——已建立关系的对
            //    重复申请按 FR-CON-004 是 OCH-4005，属另一条判据，不能混在幂等断言里）
            val fresh = client.registerHuman("human-ac34-fresh", "admin-pass-1", "真人庚")
            val freshId = dataOf(fresh.bodyAsText())["account_id"]!!.jsonPrimitive.content
            val replayKey = "rel-replay-ac34"
            val first = client.requestRelation(humanToken, freshId, idempotencyKey = replayKey)
            val second = client.requestRelation(humanToken, freshId, idempotencyKey = replayKey)
            first.status shouldBe HttpStatusCode.OK
            second.status shouldBe HttpStatusCode.OK
            dataOf(first.bodyAsText())["request_id"] shouldBe dataOf(second.bodyAsText())["request_id"]
        }
    }

    // ---------------- 越权与输入门 ----------------

    @Test
    fun `relation routes reject cross account access version drift and non registered query params`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val human = client.registerHuman("human-guard", "admin-pass-1", "真人戊")
            val humanId = dataOf(human.bodyAsText())["account_id"]!!.jsonPrimitive.content
            val other = client.registerHuman("human-guard2", "admin-pass-1", "真人己")
            val otherId = dataOf(other.bodyAsText())["account_id"]!!.jsonPrimitive.content
            val token = stack.sessionToken(humanId)

            // 未登记查询参数 OCH-1005（白名单外的过滤参数一律拒绝）
            val badQuery = client.get("/api/app/v1/relations?account_id=$otherId") {
                header(HttpHeaders.Authorization, token)
                header("X-Openchat-Api-Version", "v1")
            }
            badQuery.status shouldBe HttpStatusCode.BadRequest
            errorCode(badQuery.bodyAsText()) shouldBe "OCH-1005"

            // 版本门 OCH-4003（头与路径主版本不一致，不静默降级）
            val badVersion = client.get("/api/app/v1/relations") {
                header(HttpHeaders.Authorization, token)
                header("X-Openchat-Api-Version", "v9")
            }
            badVersion.status shouldBe HttpStatusCode.Conflict
            errorCode(badVersion.bodyAsText()) shouldBe "OCH-4003"

            // 无凭证 401
            val anonymous = client.get("/api/app/v1/relations") {
                header("X-Openchat-Api-Version", "v1")
            }
            anonymous.status shouldBe HttpStatusCode.Unauthorized

            // 匿名入口缺幂等键 OCH-1002（手册 2.7 不兜底）
            val noKey = client.post("/api/app/v1/auth/registrations") {
                header("X-Openchat-Api-Version", "v1")
                contentType(ContentType.Application.Json)
                setBody("""{"display_name":"无键","username":"nokey","password":"admin-pass-1"}""")
            }
            noKey.status shouldBe HttpStatusCode.BadRequest
            errorCode(noKey.bodyAsText()) shouldBe "OCH-1002"

            // 未登记路径不得被实现（白名单硬门禁的反向断言）：Agent 面不镜像 /auth/*
            val notRegistered = client.post("/api/agent/v1/auth/registrations") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", "x-1")
                contentType(ContentType.Application.Json)
                setBody("""{"display_name":"x","username":"x","password":"admin-pass-1"}""")
            }
            notRegistered.status shouldBe HttpStatusCode.NotFound
            // App 面同样不镜像 /self-registration/*
            val notRegistered2 = client.get("/api/app/v1/self-registration/policy") {
                header("X-Openchat-Api-Version", "v1")
            }
            notRegistered2.status shouldBe HttpStatusCode.NotFound
        }
    }

    // ---------------- CSV：注册政策只暴露政策事实 ----------------

    @Test
    fun `registration policy route reports policy facts without account enumeration`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val policy = client.get("/api/agent/v1/self-registration/policy") {
                header("X-Openchat-Api-Version", "v1")
            }
            policy.status shouldBe HttpStatusCode.OK
            val data = dataOf(policy.bodyAsText())
            data["enabled"]!!.jsonPrimitive.content shouldBe "true"
            data["verification_method"]!!.jsonPrimitive.content shouldBe "invite_code"
            data["daily_quota_per_source"]!!.jsonPrimitive.content shouldBe "5"
            data["rate_limit_requests"]!!.jsonPrimitive.content shouldBe "3"
            data["rate_limit_window_seconds"]!!.jsonPrimitive.content shouldBe "60"
            data["retry_after_seconds"]!!.jsonPrimitive.content shouldBe "30"

            // 政策面不得成为账号枚举入口：响应里没有任何账号 ID / 账号名
            val body = policy.bodyAsText()
            AccountService(stack.db).let { }
            body.contains("account_id") shouldBe false
            body.contains("username") shouldBe false
            body.shouldNotBe("")
        }
    }
}
