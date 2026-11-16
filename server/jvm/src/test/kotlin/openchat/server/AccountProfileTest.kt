package openchat.server

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountProfileService
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.event.EventService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 资料读写 HTTP 面验收（KI-007 / FG-04 / CT-04 / CT-21 / AC-01 / AC-08 / SEC-012 / D-A-200）。
 *
 * 判据锚点：
 * - **只能读写自身资料**：路径是 `accounts/me/profile` 不带 account_id——不存在读写他人
 *   资料的入口，水平越权在路由形状层即不可能（SEC-012 / SEC-015）；
 * - **能力对等**（R06 / 手册 2.12 / CT-21）：App 面与 Agent 面同一实现，同一请求的
 *   `data` 逐字段一致，差异只在认证适配层；
 * - **事件**：每次成功修改在写事务内发射既有登记的 `account.profile_updated`，
 *   接收面 = 账号自身，载荷含 profile_version / 资料字段 / source / changed_at；
 * - **字段守卫**：display_name 空白 OCH-1007（422）；avatar_media_id 非本人自有 / 非图片 /
 *   未受理一律同形 OCH-3001（403，不暴露资源存在性）；expected_row_version 不一致 OCH-4001（409）；
 * - **零新增契约面**：错误码、事件类型全部复用既有登记；未登记路径 404。
 */
class AccountProfileTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"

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
        val accountA: String
        val accountB: String
        val tokenA: String
        val tokenB: String
        val agentTokenA: String
        val profiles: AccountProfileService
        val media: MediaService

        init {
            val dir = Path.of("build", "test-data", "accountprofile-${System.nanoTime()}").toAbsolutePath()
            Files.createDirectories(dir)
            roots.add(dir)
            db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
            db.connection.prepareStatement(
                "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                    "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
                    "'active', ?, ?)",
            ).use { statement ->
                statement.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c8888")
                statement.setString(2, t0)
                statement.setString(3, t0)
                statement.executeUpdate()
            }
            val accounts = AccountService(db)
            accountA = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            accountB = accounts.create(ActorType.AI, RegisterChannel.AGENT, "乙").accountId
            tokenA = issueSession(accountA)
            tokenB = issueSession(accountB)
            agentTokenA = AgentCredentialService(db).issue(
                accountA, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            profiles = AccountProfileService(db)
            media = MediaService(
                db = db,
                mediaDir = dir.resolve("media"),
                limits = MediaServiceLimits(
                    maxFileBytes = 10L * 1024 * 1024,
                    maxVoiceSeconds = 60,
                    storageBytesPerAccount = 100L * 1024 * 1024,
                ),
            )
        }

        private fun issueSession(accountId: String): String {
            seq += 1
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "profile-device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        fun withServer(block: suspend (HttpClient) -> Unit) = testApplication {
            val rateLimiter = RateLimiter(1000)
            val sessions = DeviceSessionService(db)
            val credentials = AgentCredentialService(db)
            val authResolver = CallerAuthResolver(credentials, sessions)
            val agentResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            val pipeline = newPipeline(authResolver, rateLimiter)
            val agentPipeline = newPipeline(agentResolver, rateLimiter)
            application {
                routing {
                    accountProfileAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        profiles = profiles,
                        media = media,
                    )
                    accountProfileAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        profiles = profiles,
                        media = media,
                    )
                }
            }
            val client = createClient { }
            block(client)
        }

        private fun newPipeline(authResolver: CallerAuthResolver, rateLimiter: RateLimiter) =
            WritePipeline(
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

        /** 造一条媒体行（只造行，不需要真实文件：资料面只做所有权与状态判定）。 */
        fun seedMedia(owner: String, mediaType: String = "image", status: String = "available"): String {
            val mediaId = UuidV7.generate()
            db.connection.prepareStatement(
                "INSERT INTO media_asset (media_id, owner_account_id, media_type, format, storage_key, " +
                    "size_bytes, width, height, duration_ms, sha256, status, source, " +
                    "created_at, updated_at, row_version) " +
                    "VALUES (?, ?, ?, 'png', ?, 16, ?, ?, ?, ?, ?, 'app', ?, ?, 1)",
            ).use { statement ->
                statement.setString(1, mediaId)
                statement.setString(2, owner)
                statement.setString(3, mediaType)
                statement.setString(4, "originals/$mediaId")
                val isImage = mediaType == "image"
                if (isImage) {
                    statement.setInt(5, 2)
                    statement.setInt(6, 2)
                    statement.setNull(7, java.sql.Types.INTEGER)
                } else {
                    statement.setNull(5, java.sql.Types.INTEGER)
                    statement.setNull(6, java.sql.Types.INTEGER)
                    statement.setInt(7, 1000)
                }
                statement.setString(8, if (status == "available") "a".repeat(64) else null)
                statement.setString(9, status)
                statement.setString(10, t0)
                statement.setString(11, t0)
                statement.executeUpdate()
            }
            return mediaId
        }

        fun auditSources(): List<String> = db.connection.prepareStatement(
            "SELECT source FROM api_request ORDER BY request_id",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun dataOf(text: String) = json(text)["data"]!!.jsonObject

    private suspend fun HttpResponse.envelope() = json(bodyAsText())

    private fun idempotency(): String = UuidV7.generate()

    @Test
    fun `read and write own profile round trip`() = Stack().let { st -> st.withServer { client ->
        val initial = client.get("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
        }
        initial.status shouldBe HttpStatusCode.OK
        val initialData = dataOf(initial.bodyAsText())
        initialData["account_id"]!!.jsonPrimitive.content shouldBe st.accountA
        initialData["profile_version"]!!.jsonPrimitive.content shouldBe "1"
        initialData["row_version"]!!.jsonPrimitive.content shouldBe "1"

        val patched = client.patch("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"display_name":"甲改名","signature":"签名一","bio":"简介一"}""")
        }
        patched.status shouldBe HttpStatusCode.OK
        val patchedData = dataOf(patched.bodyAsText())
        patchedData["display_name"]!!.jsonPrimitive.content shouldBe "甲改名"
        patchedData["signature"]!!.jsonPrimitive.content shouldBe "签名一"
        patchedData["bio"]!!.jsonPrimitive.content shouldBe "简介一"
        patchedData["profile_version"]!!.jsonPrimitive.content shouldBe "2"
        patchedData["source"]!!.jsonPrimitive.content shouldBe "app"
    } }

    @Test
    fun `profile write emits registered event with self recipient and audit source`() = Stack().let { st -> st.withServer { client ->
        client.patch("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"display_name":"事件甲"}""")
        }.status shouldBe HttpStatusCode.OK

        val events = EventService(st.db).eventsAfter(st.accountA, afterServerSeq = 0, limit = 10)
        val profileEvents = events.filter { it.eventType == "account.profile_updated" }
        profileEvents.size shouldBe 1
        profileEvents.single().resourceType shouldBe "account"
        profileEvents.single().resourceId shouldBe st.accountA
        profileEvents.single().payload!!.contains("\"display_name\":\"事件甲\"") shouldBe true
        st.auditSources().contains("app") shouldBe true
    } }

    @Test
    fun `blank display name is rejected with field range code`() = Stack().let { st -> st.withServer { client ->
        val response = client.patch("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"display_name":"   "}""")
        }
        response.status shouldBe HttpStatusCode.UnprocessableEntity
        json(response.bodyAsText())["error"]!!.jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-1007"
    } }

    @Test
    fun `avatar must be own available image otherwise same shape denial`() = Stack().let { st -> st.withServer { client ->
        // 他人媒体：同形 OCH-3001（不暴露存在性）
        val othersMedia = st.seedMedia(st.accountB)
        val denied = client.patch("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"avatar_media_id":"$othersMedia"}""")
        }
        denied.status shouldBe HttpStatusCode.Forbidden
        json(denied.bodyAsText())["error"]!!.jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-3001"

        // 不存在的媒体：与上者逐字节同形（错误模板 UUID 归一化后一致）
        val missing = client.patch("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"avatar_media_id":"${UuidV7.generate()}"}""")
        }
        missing.status shouldBe HttpStatusCode.Forbidden
        json(missing.bodyAsText())["error"]!!.jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-3001"

        // 本人语音（非图片）：同样拒绝
        val ownVoice = st.seedMedia(st.accountA, mediaType = "voice")
        val wrongType = client.patch("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"avatar_media_id":"$ownVoice"}""")
        }
        wrongType.status shouldBe HttpStatusCode.Forbidden

        // 本人已受理图片：成功
        val ownImage = st.seedMedia(st.accountA)
        val ok = client.patch("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"avatar_media_id":"$ownImage"}""")
        }
        ok.status shouldBe HttpStatusCode.OK
        dataOf(ok.bodyAsText())["avatar_media_id"]!!.jsonPrimitive.content shouldBe ownImage
    } }

    @Test
    fun `stale expected row version conflicts without overwriting`() = Stack().let { st -> st.withServer { client ->
        val stale = client.patch("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"display_name":"并发甲","expected_row_version":99}""")
        }
        stale.status shouldBe HttpStatusCode.Conflict
        json(stale.bodyAsText())["error"]!!.jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-4001"

        // 未覆盖：display_name 仍是原值
        st.profiles.byId(st.accountA).displayName shouldBe "甲"
    } }

    @Test
    fun `app and agent faces are field identical and isolated per credential`() = Stack().let { st -> st.withServer { client ->
        val appResponse = client.patch("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"signature":"双面同签名"}""")
        }
        appResponse.status shouldBe HttpStatusCode.OK

        val agentResponse = client.get("/api/agent/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.agentTokenA}")
            header("X-Openchat-Api-Version", "v1")
        }
        agentResponse.status shouldBe HttpStatusCode.OK
        // CT-21：同一账号两面读到逐字段一致（source 记录的是最近一次写入来源）
        dataOf(agentResponse.bodyAsText()) shouldBe dataOf(appResponse.bodyAsText())

        // Agent 凭证写自己的资料：作者归属恒取绑定账号
        val agentWrite = client.patch("/api/agent/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.agentTokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"bio":"Agent 写的简介"}""")
        }
        agentWrite.status shouldBe HttpStatusCode.OK
        dataOf(agentWrite.bodyAsText())["source"]!!.jsonPrimitive.content shouldBe "agent"
        st.dbProfileOwnerUnchanged()
    } }

    @Test
    fun `other accounts profile is unreachable and unregistered path is 404`() = Stack().let { st -> st.withServer { client ->
        // 他人资料路径未登记（白名单硬门禁：只登记 accounts/me/profile）
        val othersPath = client.get("/api/app/v1/accounts/${st.accountB}/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
        }
        othersPath.status shouldBe HttpStatusCode.NotFound

        // 用 A 的凭证改不到 B 的资料：同请求读到的恒是 A 自己
        val read = client.get("/api/app/v1/accounts/me/profile") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
        }
        dataOf(read.bodyAsText())["account_id"]!!.jsonPrimitive.content shouldBe st.accountA
        dataOf(read.bodyAsText())["account_id"]!!.jsonPrimitive.content shouldNotBe st.accountB
    } }

    // ---- helpers ----
    private fun Stack.dbProfileOwnerUnchanged() {
        profiles.byId(accountA).accountId shouldBe accountA
        profiles.byId(accountB).profileVersion shouldBe 1L
    }
}
