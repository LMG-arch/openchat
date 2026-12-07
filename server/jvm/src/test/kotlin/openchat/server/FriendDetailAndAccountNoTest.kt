package openchat.server

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountPresenceService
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
import openchat.core.media.MediaServiceLimits
import openchat.core.media.MediaService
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
 * CHG-033 / D-A-554 行为判据（先红后绿）：
 * 1. 账号创建顺序自动获得从 "01" 递增的 `account_no`（底层主键仍为 UUID v7）；
 * 2. 支持直接用短号 "02" 发起好友申请，并在申请视图返回 `requester_account_no` / `recipient_account_no`；
 * 3. 建立好友关系后，`GET /api/app/v1/relations` 返回好友完整详情（`other_account_no`、`other_username`、
 *    `other_avatar_media_id`、`other_signature`、`other_bio`、`other_online`）；
 * 4. 隐身态（invisible）严格遵守 FR-STS-002 对外 `other_online=false`；
 * 5. 已建立且未屏蔽的好友可读对方头像媒体，陌生人读同一头像被 OCH-3001 拒绝。
 */
class FriendDetailAndAccountNoTest {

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
            val dir = Path.of("build", "test-data", "friend-detail-${System.nanoTime()}").toAbsolutePath()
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
            val relations = RelationService(db)
            val requests = RelationRequestService(db)
            val profiles = AccountProfileService(db)
            val presence = AccountPresenceService(db)
            val mediaLimits = MediaServiceLimits(
                maxFileBytes = 5L * 1024 * 1024,
                maxVoiceSeconds = 60,
                storageBytesPerAccount = 50L * 1024 * 1024,
            )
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
                    accountStatusAppV1(appPipeline, rateLimiter, appResolver, presence)
                    mediaAppV1(appPipeline, rateLimiter, appResolver, media, mediaLimits, true, null)
                    relationAppV1(appPipeline, rateLimiter, appResolver, relations, requests, accounts, profiles)
                }
            }
            return test.createClient { }
        }
    }

    @Test
    fun `account_no increments from 01 and relations expose full friend detail with avatar access`() = testApplication {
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

        val (aliceId, aliceToken) = registerHuman("惊鸿", "jinghong")
        val (bobId, bobToken) = registerHuman("小李", "xiaoli")
        val (_, strangerToken) = registerHuman("路人甲", "stranger")

        // 1) GET /accounts/me/profile 递增返回 account_no = "01" / "02" / "03"
        suspend fun myAccountNo(token: String): String? {
            val res = client.get("/api/app/v1/accounts/me/profile") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Request-Id", UuidV7.generate())
                header("Authorization", "Bearer $token")
            }
            res.status shouldBe HttpStatusCode.OK
            return json.parseToJsonElement(res.bodyAsText()).jsonObject["data"]!!
                .jsonObject["account_no"]?.jsonPrimitive?.content
        }

        myAccountNo(aliceToken) shouldBe "01"
        myAccountNo(bobToken) shouldBe "02"
        myAccountNo(strangerToken) shouldBe "03"

        // 2) 小李上传 1x1 合法 PNG 作为头像，更新签名/简介并设为 online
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
            header("Authorization", "Bearer $bobToken")
            contentType(ContentType.Application.Json)
            setBody("""{"media_type":"image","format":"png","byte_size":${tinyPng.size},"width":1,"height":1}""")
        }
        upReq.status shouldBe HttpStatusCode.OK
        val avatarMediaId = json.parseToJsonElement(upReq.bodyAsText()).jsonObject["data"]!!
            .jsonObject["media_id"]!!.jsonPrimitive.content

        val putRes = client.post("/api/app/v1/media/uploads/$avatarMediaId/content") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $bobToken")
            contentType(ContentType.Application.OctetStream)
            setBody(tinyPng)
        }
        putRes.status shouldBe HttpStatusCode.OK

        val patchRes = client.patch("/api/app/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $bobToken")
            contentType(ContentType.Application.Json)
            setBody("""{"avatar_media_id":"$avatarMediaId","signature":"山高水长","bio":"热爱技术与设计"}""")
        }
        patchRes.status shouldBe HttpStatusCode.OK

        val onlineRes = client.patch("/api/app/v1/accounts/status") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $bobToken")
            contentType(ContentType.Application.Json)
            setBody("""{"status":"online"}""")
        }
        onlineRes.status shouldBe HttpStatusCode.OK

        // 3) 惊鸿直接输入短号 "02" 向小李发起好友申请
        val reqRes = client.post("/api/app/v1/relations/requests") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $aliceToken")
            contentType(ContentType.Application.Json)
            setBody("""{"recipient_account_id":"02","message":"用短号加好友"}""")
        }
        reqRes.status shouldBe HttpStatusCode.OK
        val reqData = json.parseToJsonElement(reqRes.bodyAsText()).jsonObject["data"]!!.jsonObject
        reqData["requester_account_id"]!!.jsonPrimitive.content shouldBe aliceId
        reqData["recipient_account_id"]!!.jsonPrimitive.content shouldBe bobId
        reqData["requester_account_no"]?.jsonPrimitive?.content shouldBe "01"
        reqData["recipient_account_no"]?.jsonPrimitive?.content shouldBe "02"
        val requestId = reqData["request_id"]!!.jsonPrimitive.content

        // 小李同意申请
        val accRes = client.post("/api/app/v1/relations/requests/$requestId/acceptance") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $bobToken")
        }
        accRes.status shouldBe HttpStatusCode.OK

        // 4) 惊鸿拉取好友列表，必须拿到小李全部详细信息
        val relRes = client.get("/api/app/v1/relations") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $aliceToken")
        }
        relRes.status shouldBe HttpStatusCode.OK
        val friend = json.parseToJsonElement(relRes.bodyAsText()).jsonObject["data"]!!
            .jsonObject["items"]!!.jsonArray.first().jsonObject
        friend["other_account_id"]!!.jsonPrimitive.content shouldBe bobId
        friend["other_account_no"]?.jsonPrimitive?.content shouldBe "02"
        friend["other_username"]?.jsonPrimitive?.content shouldBe "xiaoli"
        friend["other_display_name"]?.jsonPrimitive?.content shouldBe "小李"
        friend["other_avatar_media_id"]?.jsonPrimitive?.content shouldBe avatarMediaId
        friend["other_signature"]?.jsonPrimitive?.content shouldBe "山高水长"
        friend["other_bio"]?.jsonPrimitive?.content shouldBe "热爱技术与设计"
        friend["other_online"]?.jsonPrimitive?.boolean shouldBe true

        // 5) 好友可读对方头像，陌生人必须被 OCH-3001 拒绝
        val friendAvatarRes = client.get("/api/app/v1/media/$avatarMediaId/content") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $aliceToken")
        }
        friendAvatarRes.status shouldBe HttpStatusCode.OK

        val strangerAvatarRes = client.get("/api/app/v1/media/$avatarMediaId/content") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $strangerToken")
        }
        strangerAvatarRes.status shouldBe HttpStatusCode.Forbidden
        json.parseToJsonElement(strangerAvatarRes.bodyAsText()).jsonObject["error"]!!
            .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-3001"

        // 6) 小李切换隐身（invisible），好友视角必须不可区分于离线（other_online = false）
        val invRes = client.patch("/api/app/v1/accounts/status") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header("Authorization", "Bearer $bobToken")
            contentType(ContentType.Application.Json)
            setBody("""{"status":"invisible"}""")
        }
        invRes.status shouldBe HttpStatusCode.OK

        val relRes2 = client.get("/api/app/v1/relations") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Request-Id", UuidV7.generate())
            header("Authorization", "Bearer $aliceToken")
        }
        val friend2 = json.parseToJsonElement(relRes2.bodyAsText()).jsonObject["data"]!!
            .jsonObject["items"]!!.jsonArray.first().jsonObject
        friend2["other_online"]?.jsonPrimitive?.boolean shouldBe false
    }
}
