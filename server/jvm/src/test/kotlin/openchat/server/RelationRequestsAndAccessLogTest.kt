package openchat.server

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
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
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import openchat.registration.RegistrationInviteService
import openchat.registration.RegistrationPolicy
import openchat.registration.RegistrationService
import openchat.registration.VerificationMethod
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * 行为判据测试（D-A-537）：
 * 1. `GET /api/app/v1/relations/requests` 与 `GET /api/agent/v1/relations/requests` 双面对等（CT-07 / CT-21）；
 * 2. A 向 B 发送好友申请后，B 可通过待处理列表看到 `request_id`、`requester_display_name` 与附言，无关第三方不可见；
 * 3. B 接受后申请移出待处理列表且双方建立好友关系；
 * 4. 接受不存在 `request_id` 返回 `OCH-3001`（不再返回 `503 OCH-7002`）；
 * 5. 注册与写操作产生脱密 `openchat.server.access` 运行日志，且绝不泄露明文口令与令牌。
 */
class RelationRequestsAndAccessLogTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val t0: String
        get() = UtcClock.now()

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

    private inner class Harness {
        val db: SqliteDatabase
        val accounts: AccountService
        val credentials: AgentCredentialService
        val sessions: DeviceSessionService

        init {
            val dir = Path.of("build", "test-data", "relreq-${System.nanoTime()}").toAbsolutePath()
            Files.createDirectories(dir)
            roots.add(dir)
            db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
            db.connection.prepareStatement(
                "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                    "status, created_at, updated_at) VALUES (1, ?, 'pub', 'fp', 'active', ?, ?)",
            ).use { st ->
                st.setString(1, UuidV7.generate())
                st.setString(2, t0)
                st.setString(3, t0)
                st.executeUpdate()
            }
            accounts = AccountService(db)
            credentials = AgentCredentialService(db)
            sessions = DeviceSessionService(db)
        }

        fun install(test: ApplicationTestBuilder): HttpClient {
            val registration = RegistrationService(
                db = db,
                policy = RegistrationPolicy(
                    selfRegistrationEnabled = true,
                    verificationMethod = VerificationMethod.INVITE_CODE,
                    dailyQuotaPerSource = 10,
                    rateLimitRequests = 10,
                    rateLimitWindowSeconds = 60,
                    retryAfterSeconds = 5,
                ),
                inviteService = RegistrationInviteService(db),
            )
            val limits = AuthRouteLimits(3600, 3600, 5)
            val rateLimiter = RateLimiter(200)
            val appResolver = CallerAuthResolver(credentials, sessions)
            val agentResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            val appPipeline = WritePipeline(
                db, appResolver, WriteIdempotencyService(db), ApiRequestAuditWriter(),
                rateLimiter, ResourceProtectionBus(), 1800, 5, true,
            )
            val agentPipeline = WritePipeline(
                db, agentResolver, WriteIdempotencyService(db), ApiRequestAuditWriter(),
                rateLimiter, ResourceProtectionBus(), 1800, 5, true,
            )
            val relations = RelationService(db)
            val requests = RelationRequestService(db)
            val profiles = AccountProfileService(db)

            val hashParams = PasswordHashParams(
                iterations = PasswordHashParams.MIN_ITERATIONS,
                saltBytes = PasswordHashParams.MIN_SALT_BYTES,
                keyBits = PasswordHashParams.MIN_KEY_BITS,
            )
            test.application {
                routing {
                    authAppV1(db, registration, limits, hashParams)
                    relationAppV1(appPipeline, rateLimiter, appResolver, relations, requests, accounts, profiles)
                    relationAgentV1(agentPipeline, rateLimiter, agentResolver, relations, requests, accounts, profiles)
                }
            }
            return test.createClient { }
        }
    }

    @Test
    fun `pending requests visible to recipient and requester with access logs redacted`() = testApplication {
        val h = Harness()
        val client = h.install(this)

        val logger = LoggerFactory.getLogger("openchat.server.access") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            suspend fun registerHuman(name: String, username: String, pass: String): Pair<String, String> {
                val res = client.post("/api/app/v1/auth/registrations") {
                    header("X-Openchat-Api-Version", "v1")
                    header("X-Openchat-Request-Id", UuidV7.generate())
                    header("X-Openchat-Idempotency-Key", "reg-$username")
                    contentType(ContentType.Application.Json)
                    setBody("""{"display_name":"$name","username":"$username","password":"$pass","device_id":"dev-$username"}""")
                }
                res.status shouldBe HttpStatusCode.OK
                val data = Json.parseToJsonElement(res.bodyAsText()).jsonObject["data"]!!.jsonObject
                return data["account_id"]!!.jsonPrimitive.content to
                    data["device_session"]!!.jsonObject["access_token"]!!.jsonPrimitive.content
            }

            val secretPass = "SecretPass!98765"
            val (aliceId, aliceToken) = registerHuman("Alice", "alice_da537", secretPass)
            val (bobId, bobToken) = registerHuman("Bob", "bob_da537", secretPass)
            val (_, charlieToken) = registerHuman("Charlie", "charlie_da537", secretPass)

            // 验证注册脱密日志已输出且绝不含明文口令/令牌
            val regLogs = appender.list.map { it.formattedMessage }
            regLogs.any { it.contains("[auth] action=register") && it.contains(aliceId) } shouldBe true
            regLogs.forEach { msg ->
                msg shouldNotContain secretPass
                msg shouldNotContain aliceToken
            }

            // 1) Alice 发好友申请给 Bob
            val sendRes = client.post("/api/app/v1/relations/requests") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", "req-ab-1")
                header(HttpHeaders.Authorization, "Bearer $aliceToken")
                contentType(ContentType.Application.Json)
                setBody("""{"recipient_account_id":"$bobId","message":"你好 Bob"}""")
            }
            sendRes.status shouldBe HttpStatusCode.OK
            val requestId = Json.parseToJsonElement(sendRes.bodyAsText())
                .jsonObject["data"]!!.jsonObject["request_id"]!!.jsonPrimitive.content

            // 2) Bob 查询待处理好友申请列表（看到 Alice 的显示名与验证语）
            val bobReqRes = client.get("/api/app/v1/relations/requests") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header(HttpHeaders.Authorization, "Bearer $bobToken")
            }
            bobReqRes.status shouldBe HttpStatusCode.OK
            val bobItems = Json.parseToJsonElement(bobReqRes.bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray
            bobItems shouldHaveSize 1
            val item0 = bobItems[0].jsonObject
            item0["request_id"]!!.jsonPrimitive.content shouldBe requestId
            item0["requester_account_id"]!!.jsonPrimitive.content shouldBe aliceId
            item0["requester_display_name"]!!.jsonPrimitive.content shouldBe "Alice"
            item0["recipient_display_name"]!!.jsonPrimitive.content shouldBe "Bob"
            item0["message"]!!.jsonPrimitive.content shouldBe "你好 Bob"

            // 无关第三方 Charlie 看不到
            val charlieReqRes = client.get("/api/app/v1/relations/requests") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header(HttpHeaders.Authorization, "Bearer $charlieToken")
            }
            charlieReqRes.status shouldBe HttpStatusCode.OK
            Json.parseToJsonElement(charlieReqRes.bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray shouldHaveSize 0

            // 3) Agent 面同样支持 GET /api/agent/v1/relations/requests (CT-21 对等)
            val bobAgentCred = h.credentials.issue(bobId, maxPerAccount = 5, ttlSeconds = 3600, now = t0)
            val agentReqRes = client.get("/api/agent/v1/relations/requests") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header(HttpHeaders.Authorization, "Bearer ${bobAgentCred.token}")
            }
            agentReqRes.status shouldBe HttpStatusCode.OK
            Json.parseToJsonElement(agentReqRes.bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray shouldHaveSize 1

            // 4) 接受不存在 request_id 应返回 OCH-3001，而非 503 OCH-7002
            val badAcceptRes = client.post("/api/app/v1/relations/requests/${UuidV7.generate()}/acceptance") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", "bad-acc-1")
                header(HttpHeaders.Authorization, "Bearer $bobToken")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            badAcceptRes.status shouldBe HttpStatusCode.Forbidden
            val badErrCode = Json.parseToJsonElement(badAcceptRes.bodyAsText())
                .jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
            badErrCode shouldBe "OCH-3001"

            // 5) Bob 接受申请后，待处理列表清空且双方成为好友
            val acceptRes = client.post("/api/app/v1/relations/requests/$requestId/acceptance") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", "acc-ab-1")
                header(HttpHeaders.Authorization, "Bearer $bobToken")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            acceptRes.status shouldBe HttpStatusCode.OK

            val bobAfterRes = client.get("/api/app/v1/relations/requests") {
                header("X-Openchat-Api-Version", "v1")
                header(HttpHeaders.Authorization, "Bearer $bobToken")
            }
            Json.parseToJsonElement(bobAfterRes.bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray shouldHaveSize 0

            val bobFriendsRes = client.get("/api/app/v1/relations") {
                header("X-Openchat-Api-Version", "v1")
                header(HttpHeaders.Authorization, "Bearer $bobToken")
            }
            val friends = Json.parseToJsonElement(bobFriendsRes.bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray
            friends shouldHaveSize 1
            friends[0].jsonObject["other_account_id"]!!.jsonPrimitive.content shouldBe aliceId

            // 验证写管线日志存在
            val allLogs = appender.list.map { it.formattedMessage }
            allLogs.any { it.contains("[write] endpoint=POST /api/app/v1/relations/requests status=ok") } shouldBe true
        } finally {
            logger.detachAppender(appender)
        }
    }
}
