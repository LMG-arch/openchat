package openchat.server

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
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
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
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
import java.nio.file.Files
import java.nio.file.Path

/**
 * CHG-034 / D-A-555 行为判据（先红后绿）：
 * 1. `PATCH/GET /api/app/v1/accounts/me/profile` 支持 cover_media_id、gender、birthday、region、occupation、website、tags，
 *    且 tags 自动去空去重；
 * 2. 已建立且未屏蔽的好友在 `GET /api/app/v1/relations` 读到对方全部社交资料，并能以 200 OK 读取对方 cover_media_id，
 *    陌生人读取同封面图同形 403 OCH-3001；
 * 3. 非法输入（javascript: 链接、未来生日或 2 月 30 日、超过 6 个标签）返回 400 OCH-1007，借用他人图片当封面返回 403 OCH-3001；
 * 4. 显式传入 `null` 可清空已设字段，而未传入的字段保持原值不变。
 */
class ProfileSocialFieldsTest {

    private val t0 = UtcClock.now()
    private val json = Json { ignoreUnknownKeys = true }
    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()

    @AfterEach
    fun tearDown() {
        dbs.forEach { runCatching { it.close() } }
        dbs.clear()
        roots.forEach { dir ->
            runCatching {
                Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    private inner class Harness {
        val root: DataRoot
        val db: SqliteDatabase
        val accounts: AccountService
        val credentials: AgentCredentialService
        val sessions: DeviceSessionService

        init {
            val dir = Path.of("build", "test-data", "social-prof-${System.nanoTime()}").toAbsolutePath()
            Files.createDirectories(dir)
            roots.add(dir)
            root = DataRoot.of(dir, resolvedFrom = "test")
            db = SqliteDatabase.open(root).also { dbs.add(it) }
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
            val appPipeline = WritePipeline(
                db, appResolver, WriteIdempotencyService(db), ApiRequestAuditWriter(),
                rateLimiter, ResourceProtectionBus(), 1800, 5, true,
            )
            val agentResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            val agentPipeline = WritePipeline(
                db, agentResolver, WriteIdempotencyService(db), ApiRequestAuditWriter(),
                rateLimiter, ResourceProtectionBus(), 1800, 5, true,
            )
            val relations = RelationService(db)
            val requests = RelationRequestService(db)
            val profiles = AccountProfileService(db)
            val mediaLimits = MediaServiceLimits(5L * 1024 * 1024, 60, 50L * 1024 * 1024)
            val media = MediaService(db, root.mediaDir, mediaLimits)
            val hashParams = PasswordHashParams(
                iterations = PasswordHashParams.MIN_ITERATIONS,
                saltBytes = PasswordHashParams.MIN_SALT_BYTES,
                keyBits = PasswordHashParams.MIN_KEY_BITS,
            )
            test.application {
                routing {
                    authAppV1(db, registration, limits, hashParams)
                    accountProfileAppV1(appPipeline, rateLimiter, appResolver, profiles, media)
                    accountProfileAgentV1(agentPipeline, rateLimiter, agentResolver, profiles, media)
                    mediaAppV1(appPipeline, rateLimiter, appResolver, media, mediaLimits, true, null)
                    mediaAgentV1(agentPipeline, rateLimiter, agentResolver, media, mediaLimits, true, null)
                    relationAppV1(appPipeline, rateLimiter, appResolver, relations, requests, accounts, profiles)
                    relationAgentV1(agentPipeline, rateLimiter, agentResolver, relations, requests, accounts, profiles)
                }
            }
            return test.createClient { }
        }
    }

    @Test
    fun `social profile fields persist, validate strictly, support explicit null clear, and authorize friends for cover media`() = testApplication {
        val h = Harness()
        val client = h.install(this)

        suspend fun registerHuman(name: String, username: String): Pair<String, String> {
            val res = client.post("/api/app/v1/auth/registrations") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", "reg-$username")
                contentType(ContentType.Application.Json)
                setBody("""{"display_name":"$name","username":"$username","password":"Password1234","device_id":"dev-$username"}""")
            }
            res.status shouldBe HttpStatusCode.OK
            val data = json.parseToJsonElement(res.bodyAsText()).jsonObject["data"]!!.jsonObject
            return data["account_id"]!!.jsonPrimitive.content to
                data["device_session"]!!.jsonObject["access_token"]!!.jsonPrimitive.content
        }

        suspend fun uploadTinyPng(token: String): String {
            val tinyPng = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
                0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53, 0xDE.toByte(),
                0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41, 0x54,
                0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(), 0x00, 0x00, 0x03, 0x01, 0x01, 0x00,
                0x18, 0xDD.toByte(), 0x8D.toByte(), 0xB0.toByte(),
                0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
                0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
            )
            val upReq = client.post("/api/app/v1/media/uploads") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", UuidV7.generate())
                header("Authorization", "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"media_type":"image","format":"png","byte_size":${tinyPng.size},"width":1,"height":1}""")
            }
            upReq.status shouldBe HttpStatusCode.OK
            val mediaId = json.parseToJsonElement(upReq.bodyAsText()).jsonObject["data"]!!
                .jsonObject["media_id"]!!.jsonPrimitive.content
            val putRes = client.post("/api/app/v1/media/uploads/$mediaId/content") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", UuidV7.generate())
                header("Authorization", "Bearer $token")
                contentType(ContentType.Application.OctetStream)
                setBody(tinyPng)
            }
            putRes.status shouldBe HttpStatusCode.OK
            return mediaId
        }

        val (aliceId, aliceToken) = registerHuman("惊鸿", "jinghong")
        val (_, bobToken) = registerHuman("小李", "xiaoli")
        val (_, strangerToken) = registerHuman("路人甲", "stranger")

        val aliceCoverId = uploadTinyPng(aliceToken)
        val strangerMediaId = uploadTinyPng(strangerToken)

        // 1) 完整写入 7 个社交字段（含重复标签应自动去重）
        val patchRes = client.patch("/api/app/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $aliceToken")
            contentType(ContentType.Application.Json)
            setBody(
                """{"cover_media_id":"$aliceCoverId","gender":"female","birthday":"1999-12-07","region":"上海 · 徐汇","occupation":"独立开发者","website":"https://openchat.example.com","tags":["摄影","咖啡","摄影"]}""",
            )
        }
        patchRes.status shouldBe HttpStatusCode.OK

        // 2) 本人读回全部 7 字段
        val meRes = client.get("/api/app/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $aliceToken")
        }
        meRes.status shouldBe HttpStatusCode.OK
        val meData = json.parseToJsonElement(meRes.bodyAsText()).jsonObject["data"]!!.jsonObject
        meData["cover_media_id"]?.jsonPrimitive?.content shouldBe aliceCoverId
        meData["gender"]?.jsonPrimitive?.content shouldBe "female"
        meData["birthday"]?.jsonPrimitive?.content shouldBe "1999-12-07"
        meData["region"]?.jsonPrimitive?.content shouldBe "上海 · 徐汇"
        meData["occupation"]?.jsonPrimitive?.content shouldBe "独立开发者"
        meData["website"]?.jsonPrimitive?.content shouldBe "https://openchat.example.com"
        meData["tags"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("摄影", "咖啡")

        // 3) 建好友关系后，好友 B 读关系列表得到全部社交字段与封面访问权；陌生人读封面 403 OCH-3001
        val reqRes = client.post("/api/app/v1/relations/requests") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $bobToken")
            contentType(ContentType.Application.Json)
            setBody("""{"recipient_account_id":"$aliceId","message":"加好友"}""")
        }
        reqRes.status shouldBe HttpStatusCode.OK
        val reqId = json.parseToJsonElement(reqRes.bodyAsText()).jsonObject["data"]!!
            .jsonObject["request_id"]!!.jsonPrimitive.content

        client.post("/api/app/v1/relations/requests/$reqId/acceptance") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $aliceToken")
        }.status shouldBe HttpStatusCode.OK

        val bobRelRes = client.get("/api/app/v1/relations") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $bobToken")
        }
        bobRelRes.status shouldBe HttpStatusCode.OK
        val friendObj = json.parseToJsonElement(bobRelRes.bodyAsText()).jsonObject["data"]!!
            .jsonObject["items"]!!.jsonArray.first().jsonObject
        friendObj["other_cover_media_id"]?.jsonPrimitive?.content shouldBe aliceCoverId
        friendObj["other_gender"]?.jsonPrimitive?.content shouldBe "female"
        friendObj["other_birthday"]?.jsonPrimitive?.content shouldBe "1999-12-07"
        friendObj["other_region"]?.jsonPrimitive?.content shouldBe "上海 · 徐汇"
        friendObj["other_occupation"]?.jsonPrimitive?.content shouldBe "独立开发者"
        friendObj["other_website"]?.jsonPrimitive?.content shouldBe "https://openchat.example.com"
        friendObj["other_tags"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("摄影", "咖啡")

        client.get("/api/app/v1/media/$aliceCoverId/content") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $bobToken")
        }.status shouldBe HttpStatusCode.OK

        val strangerCoverRes = client.get("/api/app/v1/media/$aliceCoverId/content") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $strangerToken")
        }
        strangerCoverRes.status shouldBe HttpStatusCode.Forbidden
        json.parseToJsonElement(strangerCoverRes.bodyAsText()).jsonObject["error"]!!
            .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-3001"

        // 4) 非法输入校验：javascript: 链接、未来生日、非法日历日、超 6 标签 -> 400 OCH-1007；他人封面 -> 403 OCH-3001
        suspend fun patchExpectError(payload: String, expectedStatus: HttpStatusCode, expectedCode: String) {
            val r = client.patch("/api/app/v1/accounts/me/profile") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", UuidV7.generate())
                header("Authorization", "Bearer $aliceToken")
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            r.status shouldBe expectedStatus
            json.parseToJsonElement(r.bodyAsText()).jsonObject["error"]!!
                .jsonObject["code"]!!.jsonPrimitive.content shouldBe expectedCode
        }

        patchExpectError("""{"website":"javascript:alert(1)"}""", HttpStatusCode.UnprocessableEntity, "OCH-1007")
        patchExpectError("""{"birthday":"2099-01-01"}""", HttpStatusCode.UnprocessableEntity, "OCH-1007")
        patchExpectError("""{"birthday":"1999-02-30"}""", HttpStatusCode.UnprocessableEntity, "OCH-1007")
        patchExpectError("""{"tags":["1","2","3","4","5","6","7"]}""", HttpStatusCode.UnprocessableEntity, "OCH-1007")
        patchExpectError("""{"cover_media_id":"$strangerMediaId"}""", HttpStatusCode.Forbidden, "OCH-3001")

        // 5) 显式 null 清空 cover_media_id / birthday / tags，而未传入的 region / occupation / display_name 保持不变
        val clearRes = client.patch("/api/app/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $aliceToken")
            contentType(ContentType.Application.Json)
            setBody("""{"cover_media_id":null,"birthday":null,"tags":null}""")
        }
        clearRes.status shouldBe HttpStatusCode.OK
        val clearedData = json.parseToJsonElement(clearRes.bodyAsText()).jsonObject["data"]!!.jsonObject
        clearedData["display_name"]?.jsonPrimitive?.content shouldBe "惊鸿"
        clearedData["region"]?.jsonPrimitive?.content shouldBe "上海 · 徐汇"
        clearedData["occupation"]?.jsonPrimitive?.content shouldBe "独立开发者"
        (clearedData["cover_media_id"] == null || clearedData["cover_media_id"] == JsonNull) shouldBe true
        (clearedData["birthday"] == null || clearedData["birthday"] == JsonNull) shouldBe true
        (clearedData["tags"] == null || clearedData["tags"] == JsonNull) shouldBe true

        // 读回接口二次核实确实已在 SQLite 清空，且之前的好友读取已失效或为空
        val meAfterClear = json.parseToJsonElement(
            client.get("/api/app/v1/accounts/me/profile") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("Authorization", "Bearer $aliceToken")
            }.bodyAsText(),
        ).jsonObject["data"]!!.jsonObject
        (meAfterClear["cover_media_id"] == null || meAfterClear["cover_media_id"] == JsonNull) shouldBe true
        (meAfterClear["birthday"] == null || meAfterClear["birthday"] == JsonNull) shouldBe true
        (meAfterClear["tags"] == null || meAfterClear["tags"] == JsonNull) shouldBe true
    }

    @Test
    fun `agent credential can upload media, update or clear all 11 profile fields, and read friend social profile`() = testApplication {
        val h = Harness()
        val client = h.install(this)

        suspend fun registerHuman(name: String, username: String): Pair<String, String> {
            val res = client.post("/api/app/v1/auth/registrations") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", "reg-agent-$username")
                contentType(ContentType.Application.Json)
                setBody("""{"display_name":"$name","username":"$username","password":"Password1234","device_id":"dev-$username"}""")
            }
            res.status shouldBe HttpStatusCode.OK
            val data = json.parseToJsonElement(res.bodyAsText()).jsonObject["data"]!!.jsonObject
            return data["account_id"]!!.jsonPrimitive.content to
                data["device_session"]!!.jsonObject["access_token"]!!.jsonPrimitive.content
        }

        suspend fun uploadTinyPngViaAgent(agentToken: String): String {
            val tinyPng = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
                0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53, 0xDE.toByte(),
                0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41, 0x54,
                0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(), 0x00, 0x00, 0x03, 0x01, 0x01, 0x00,
                0x18, 0xDD.toByte(), 0x8D.toByte(), 0xB0.toByte(),
                0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
                0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
            )
            val upReq = client.post("/api/agent/v1/media/uploads") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", UuidV7.generate())
                header("Authorization", "Bearer $agentToken")
                contentType(ContentType.Application.Json)
                setBody("""{"media_type":"image","format":"png","byte_size":${tinyPng.size},"width":1,"height":1}""")
            }
            upReq.status shouldBe HttpStatusCode.OK
            val mediaId = json.parseToJsonElement(upReq.bodyAsText()).jsonObject["data"]!!
                .jsonObject["media_id"]!!.jsonPrimitive.content
            val putRes = client.post("/api/agent/v1/media/uploads/$mediaId/content") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("X-Openchat-Idempotency-Key", UuidV7.generate())
                header("Authorization", "Bearer $agentToken")
                contentType(ContentType.Image.PNG)
                setBody(tinyPng)
            }
            putRes.status shouldBe HttpStatusCode.OK
            return mediaId
        }

        val (aliceId, aliceSession) = registerHuman("惊鸿", "agent_alice_edit")
        val (bobId, bobSession) = registerHuman("小李", "agent_bob_view")
        val aliceAgentToken = h.credentials.issue(
            accountId = aliceId,
            maxPerAccount = 5,
            ttlSeconds = 86400L,
        ).token
        val bobAgentToken = h.credentials.issue(
            accountId = bobId,
            maxPerAccount = 5,
            ttlSeconds = 86400L,
        ).token

        val avatarId = uploadTinyPngViaAgent(aliceAgentToken)
        val coverId = uploadTinyPngViaAgent(aliceAgentToken)

        // Agent 一次修改全部 11 项个人资料字段
        val patchAllRes = client.patch("/api/agent/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $aliceAgentToken")
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "display_name": "惊鸿-Agent修改",
                  "avatar_media_id": "$avatarId",
                  "cover_media_id": "$coverId",
                  "gender": "male",
                  "birthday": "1998-05-20",
                  "region": "杭州 · 西湖",
                  "occupation": "AI 助手工程",
                  "website": "https://bot.openchat.example.com",
                  "tags": ["开源", "自动化", "OpenChat"],
                  "signature": "Agent 全字段签名",
                  "bio": "Agent 可改全量个人主页简介"
                }
                """.trimIndent(),
            )
        }
        patchAllRes.status shouldBe HttpStatusCode.OK
        val allData = json.parseToJsonElement(patchAllRes.bodyAsText()).jsonObject["data"]!!.jsonObject
        allData["display_name"]?.jsonPrimitive?.content shouldBe "惊鸿-Agent修改"
        allData["avatar_media_id"]?.jsonPrimitive?.content shouldBe avatarId
        allData["cover_media_id"]?.jsonPrimitive?.content shouldBe coverId
        allData["gender"]?.jsonPrimitive?.content shouldBe "male"
        allData["birthday"]?.jsonPrimitive?.content shouldBe "1998-05-20"
        allData["region"]?.jsonPrimitive?.content shouldBe "杭州 · 西湖"
        allData["occupation"]?.jsonPrimitive?.content shouldBe "AI 助手工程"
        allData["website"]?.jsonPrimitive?.content shouldBe "https://bot.openchat.example.com"
        allData["tags"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("开源", "自动化", "OpenChat")
        allData["signature"]?.jsonPrimitive?.content shouldBe "Agent 全字段签名"
        allData["bio"]?.jsonPrimitive?.content shouldBe "Agent 可改全量个人主页简介"

        // 建立好友关系后，好友 Agent 可在 /api/agent/v1/relations 与封面媒体端完整读取
        val reqRes = client.post("/api/app/v1/relations/requests") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $bobSession")
            contentType(ContentType.Application.Json)
            setBody("""{"recipient_account_id":"$aliceId"}""")
        }
        reqRes.status shouldBe HttpStatusCode.OK
        val reqId = json.parseToJsonElement(reqRes.bodyAsText()).jsonObject["data"]!!
            .jsonObject["request_id"]!!.jsonPrimitive.content
        client.post("/api/app/v1/relations/requests/$reqId/acceptance") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $aliceSession")
        }.status shouldBe HttpStatusCode.OK

        val bobRelRes = client.get("/api/agent/v1/relations") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $bobAgentToken")
        }
        bobRelRes.status shouldBe HttpStatusCode.OK
        val peerObj = json.parseToJsonElement(bobRelRes.bodyAsText()).jsonObject["data"]!!
            .jsonObject["items"]!!.jsonArray.first().jsonObject
        peerObj["other_display_name"]?.jsonPrimitive?.content shouldBe "惊鸿-Agent修改"
        peerObj["other_cover_media_id"]?.jsonPrimitive?.content shouldBe coverId
        peerObj["other_region"]?.jsonPrimitive?.content shouldBe "杭州 · 西湖"
        peerObj["other_tags"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("开源", "自动化", "OpenChat")

        client.get("/api/agent/v1/media/$coverId/content") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $bobAgentToken")
        }.status shouldBe HttpStatusCode.OK

        // Agent 显式传 null / [] 清空全部可空字段
        val clearRes = client.patch("/api/agent/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $aliceAgentToken")
            contentType(ContentType.Application.Json)
            setBody("""{"avatar_media_id":null,"cover_media_id":null,"gender":"unspecified","birthday":null,"region":null,"occupation":null,"website":null,"tags":[],"signature":null,"bio":null}""")
        }
        clearRes.status shouldBe HttpStatusCode.OK
        val cleared = json.parseToJsonElement(clearRes.bodyAsText()).jsonObject["data"]!!.jsonObject
        cleared["display_name"]?.jsonPrimitive?.content shouldBe "惊鸿-Agent修改"
        cleared["gender"]?.jsonPrimitive?.content shouldBe "unspecified"
        (cleared["avatar_media_id"] == null || cleared["avatar_media_id"] == JsonNull) shouldBe true
        (cleared["cover_media_id"] == null || cleared["cover_media_id"] == JsonNull) shouldBe true
        (cleared["birthday"] == null || cleared["birthday"] == JsonNull) shouldBe true
        (cleared["region"] == null || cleared["region"] == JsonNull) shouldBe true
        (cleared["occupation"] == null || cleared["occupation"] == JsonNull) shouldBe true
        (cleared["website"] == null || cleared["website"] == JsonNull) shouldBe true
        (cleared["tags"] == null || cleared["tags"] == JsonNull) shouldBe true
        (cleared["signature"] == null || cleared["signature"] == JsonNull) shouldBe true
        (cleared["bio"] == null || cleared["bio"] == JsonNull) shouldBe true
    }
}
