package openchat.server

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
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
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import openchat.contracts.model.AdminRuntimeLimits
import openchat.contracts.model.Source
import openchat.core.account.AccountProfileService
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.PasswordCredentialService
import openchat.core.auth.PasswordHashParams
import openchat.core.conversation.ConversationService
import openchat.core.conversation.GroupAccessGuard
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.message.MessageService
import openchat.core.moment.MomentAudienceScope
import openchat.core.moment.MomentAudienceSpec
import openchat.core.moment.MomentService
import openchat.core.moment.MomentServiceLimits
import openchat.core.relation.RelationService
import openchat.core.servermeta.FrontendControlStore
import openchat.core.servermeta.ServerMetadataService
import openchat.core.servermeta.ServerMetadataSettings
import openchat.governance.AdminAuthService
import openchat.governance.BlockService
import openchat.governance.ModerationService
import openchat.governance.ReportReasonCode
import openchat.governance.ReportResourceType
import openchat.governance.ReportService
import openchat.group.GroupLimits
import openchat.group.GroupService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import openchat.registration.InviteInvalidException
import openchat.registration.RegistrationInviteService
import openchat.registration.VerificationMethod
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 服务器控制中心行为判据单测（D-A-542 / FG-01 / FG-18 / H08）：
 * 1. H08 鉴权隔离：未认证 / 真人设备会话 / Agent 凭证访问 5 条新增管理接口一律 401 OCH-2001；
 * 2. `GET /api/admin/v1/server/dashboard` 返回真实运行态、数据目录字节与全站业务统计；
 * 3. `PATCH /api/admin/v1/server/client-config` 校验幂等键与枚举，原子落盘并实时同步至
 *    `GET /api/server/v1/metadata` 的 `client_config`；重启重建 Store 仍保留更新；
 * 4. `GET /api/admin/v1/accounts` 支持关键词 / actor_type / status 筛选与游标分页且严格脱密；
 * 5. `GET /api/admin/v1/audit/logs` 返回写入审计记录并支持 source 筛选。
 */
class AdminControlRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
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

    private inner class Harness {
        val dir: Path = Path.of("build", "test-data", "adminctrl-${System.nanoTime()}").toAbsolutePath()
        val db: SqliteDatabase
        val accounts: AccountService
        val credentials: AgentCredentialService
        val sessions: DeviceSessionService
        val adminAuth: AdminAuthService
        val frontendControl: FrontendControlStore
        val metadataService: ServerMetadataService
        val reports: ReportService
        val moderation: ModerationService
        val media: MediaService
        val profiles: AccountProfileService
        val cursorCodec = OpaqueCursorCodec("admin-ctrl-test-secret".toByteArray())
        val humanId: String
        val aiId: String
        val adminId: String
        val humanToken: String
        val agentToken: String
        val startedAt = UtcClock.now()
        val startedNano = System.nanoTime() - 5_000_000_000L
        val controlFile: Path

        init {
            Files.createDirectories(dir)
            roots.add(dir)
            val dataRoot = DataRoot.of(dir, resolvedFrom = "test")
            db = SqliteDatabase.open(dataRoot).also { dbs.add(it) }
            db.connection.prepareStatement(
                "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                    "status, created_at, updated_at) VALUES (1, ?, 'test-pub', '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef', " +
                    "'active', ?, ?)",
            ).use { st ->
                st.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c8888")
                st.setString(2, startedAt)
                st.setString(3, startedAt)
                st.executeUpdate()
            }

            accounts = AccountService(db)
            credentials = AgentCredentialService(db)
            sessions = DeviceSessionService(db)
            humanId = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "测试真人小星").accountId
            aiId = accounts.create(ActorType.AI, RegisterChannel.AGENT, "助手小语").accountId
            adminId = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "系统管理员").accountId

            val passwords = PasswordCredentialService(db)
            passwords.create(humanId, "alice_star", "human-pass-123", hashParams, startedAt)
            passwords.create(adminId, "root_admin", "admin-pass-123", hashParams, startedAt)

            humanToken = sessions.issue(humanId, "dev-a", 3600, startedAt).accessToken
            agentToken = credentials.issue(accountId = aiId, maxPerAccount = 5, ttlSeconds = 3600, now = startedAt).token

            RelationService(db).establish(humanId, aiId, startedAt)
            val conv = ConversationService(db).ensureDirect(humanId, aiId, now = startedAt)
            db.transaction { connection ->
                val serverSeq = ServerSequenceAllocator.next(connection, startedAt)
                MessageService(db).sendText(
                    connection = connection,
                    conversationId = conv.conversationId,
                    senderAccountId = humanId,
                    content = "你好星语控制中心",
                    serverSeq = serverSeq,
                    source = Source.APP,
                    credentialId = null,
                )
                GroupService(db, GroupLimits(50, 20)).create(
                    connection = connection,
                    creatorAccountId = humanId,
                    name = "星语内测群",
                    initialMemberRefs = listOf(aiId),
                    source = Source.APP,
                    credentialId = null,
                )
            }

            media = MediaService(db, dataRoot.mediaDir, MediaServiceLimits(65536, 60, 1048576))
            profiles = AccountProfileService(db)
            val moments = MomentService(db, MomentServiceLimits(2000, 9), media)
            db.transaction { connection ->
                moments.publish(
                    connection = connection,
                    authorAccountId = humanId,
                    content = "测试动态一条",
                    mediaIds = emptyList(),
                    audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
                    source = Source.APP,
                    credentialId = null,
                )
            }

            reports = ReportService(db, moments, GroupAccessGuard(db))
            moderation = ModerationService(db, credentials, sessions)
            db.transaction { connection ->
                reports.submit(
                    connection = connection,
                    reporterAccountId = humanId,
                    resourceType = ReportResourceType.ACCOUNT,
                    resourceId = aiId,
                    conversationId = null,
                    reasonCode = ReportReasonCode.SPAM,
                    reasonDetail = "测试举报",
                    source = Source.APP,
                    credentialId = null,
                )
            }

            controlFile = dataRoot.path.resolve("settings").resolve("frontend-control.json")
            frontendControl = FrontendControlStore(controlFile, "星语测试节点")
            metadataService = ServerMetadataService(
                db,
                ServerMetadataSettings(
                    baseUrl = "http://127.0.0.1:18080",
                    displayName = "星语测试节点",
                    serverVersion = "0.1.0",
                    contractVersion = "0.1.0",
                    federationNoticeEnabled = true,
                    selfRegistrationEnabled = true,
                    registrationMethod = "invite_code",
                    registrationDailyQuota = 10,
                    mediaMaxFileBytes = 65536,
                    mediaMaxVoiceSeconds = 60,
                    storageBytesPerAccount = 1048576,
                    transcribeAdapter = null,
                    pushAdapter = null,
                    relayType = null,
                    relayUrl = null,
                ),
                frontendControl::current,
            )
            adminAuth = AdminAuthService(
                db = db,
                adminAccountName = "root_admin",
                hmacKey = "admin-ctrl-test-hmac".toByteArray(),
            )
        }

        fun install(test: ApplicationTestBuilder): HttpClient {
            val limits = AdminRuntimeLimits(
                listenPort = 18080,
                rateLimitRequestsPerMinute = 120,
                paginationDefaultLimit = 20,
                paginationMaxLimit = 50,
                recallWindowSeconds = 120,
                groupMaxMembers = 100,
                groupMaxPerAccount = 50,
                momentMaxChars = 2000,
                momentMaxImages = 9,
                sessionExpiresSeconds = 86400,
                credentialMaxPerAccount = 5,
                accountDeletionCooldownSeconds = 86400,
                wsHeartbeatSeconds = 30,
                wsConnectionsPerAccount = 5,
                eventPullMaxCount = 200,
                webhookDeliveryTimeoutMs = 5000,
                auditSourceTagEnabled = true,
            )
            val rateLimiter = RateLimiter(120)
            val appAuthResolver = CallerAuthResolver(credentials, sessions)
            val agentAuthResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            val appPipeline = WritePipeline(
                db = db,
                authResolver = appAuthResolver,
                idempotency = WriteIdempotencyService(db),
                audit = ApiRequestAuditWriter(),
                rateLimiter = rateLimiter,
                protectionBus = ResourceProtectionBus(),
                idempotencyTtlSeconds = 1800,
                retryAfterSeconds = 30,
                sourceTagEnabled = true,
            )
            val agentPipeline = WritePipeline(
                db = db,
                authResolver = agentAuthResolver,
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
                    serverV1(metadataService)
                    accountProfileAppV1(appPipeline, rateLimiter, appAuthResolver, profiles, media)
                    accountProfileAgentV1(agentPipeline, rateLimiter, agentAuthResolver, profiles, media)
                    governanceAdminV1(
                        db = db,
                        adminAuth = adminAuth,
                        reports = reports,
                        moderation = moderation,
                        cursorCodec = cursorCodec,
                        readDefaultLimit = 20,
                        maxLimit = 50,
                    )
                    adminControlV1(
                        db = db,
                        adminAuth = adminAuth,
                        metadataService = metadataService,
                        frontendControl = frontendControl,
                        deviceSessions = sessions,
                        agentCredentials = credentials,
                        registrationInvites = RegistrationInviteService(db),
                        runtimeLimits = limits,
                        logLevel = "info",
                        startedAt = startedAt,
                        startedNano = startedNano,
                        cursorCodec = cursorCodec,
                        readDefaultLimit = 20,
                        maxLimit = 50,
                    )
                }
            }
            return test.createClient { }
        }

        suspend fun loginAdmin(client: HttpClient): String {
            val resp = client.post("/api/admin/v1/sessions") {
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", UuidV7.generate())
                contentType(ContentType.Application.Json)
                setBody("""{"username":"root_admin","password":"admin-pass-123"}""")
            }
            resp.status shouldBe HttpStatusCode.OK
            val body = Json.parseToJsonElement(resp.bodyAsText()).jsonObject
            return body["data"]!!.jsonObject["admin_token"]!!.jsonPrimitive.content
        }
    }

    @Test
    fun `non admin credentials are rejected across all admin control endpoints`() = testApplication {
        val h = Harness()
        val client = h.install(this)

        val paths = listOf(
            "/api/admin/v1/server/dashboard",
            "/api/admin/v1/server/client-config",
            "/api/admin/v1/accounts",
            "/api/admin/v1/accounts/${h.humanId}/sessions",
            "/api/admin/v1/groups",
            "/api/admin/v1/registration/invites",
            "/api/admin/v1/audit/logs",
        )
        for (path in paths) {
            val noAuth = client.get(path) { header("X-Openchat-Api-Version", "v1") }
            noAuth.status shouldBe HttpStatusCode.Unauthorized
            Json.parseToJsonElement(noAuth.bodyAsText()).jsonObject["error"]!!
                .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-2001"

            val appAuth = client.get(path) {
                header("X-Openchat-Api-Version", "v1")
                header(HttpHeaders.Authorization, "Bearer ${h.humanToken}")
            }
            appAuth.status shouldBe HttpStatusCode.Unauthorized

            val agentAuth = client.get(path) {
                header("X-Openchat-Api-Version", "v1")
                header(HttpHeaders.Authorization, "Bearer ${h.agentToken}")
            }
            agentAuth.status shouldBe HttpStatusCode.Unauthorized
        }

        val patchByHuman = client.patch("/api/admin/v1/server/client-config") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer ${h.humanToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"site_title":"劫持标题"}""")
        }
        patchByHuman.status shouldBe HttpStatusCode.Unauthorized
    }

    @Test
    fun `dashboard returns runtime metrics domain stats limits and client config`() = testApplication {
        val h = Harness()
        val client = h.install(this)
        val adminToken = h.loginAdmin(client)

        val resp = client.get("/api/admin/v1/server/dashboard") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        resp.status shouldBe HttpStatusCode.OK
        val data = Json.parseToJsonElement(resp.bodyAsText()).jsonObject["data"]!!.jsonObject
        val runtime = data["runtime"]!!.jsonObject
        runtime["cpu_cores"]!!.jsonPrimitive.int shouldBeGreaterThan 0
        runtime["jvm_heap_max_bytes"]!!.jsonPrimitive.long shouldBe java.lang.Runtime.getRuntime().maxMemory()
        runtime["log_level"]!!.jsonPrimitive.content shouldBe "info"
        (runtime["database_bytes"]!!.jsonPrimitive.long > 0L) shouldBe true

        val stats = data["stats"]!!.jsonObject
        stats["accounts_total"]!!.jsonPrimitive.int shouldBe 3
        stats["accounts_human"]!!.jsonPrimitive.int shouldBe 2
        stats["accounts_ai"]!!.jsonPrimitive.int shouldBe 1
        stats["conversations_total"]!!.jsonPrimitive.int shouldBe 2
        stats["groups_active"]!!.jsonPrimitive.int shouldBe 1
        stats["messages_total"]!!.jsonPrimitive.int shouldBe 1
        stats["moments_active"]!!.jsonPrimitive.int shouldBe 1
        stats["reports_open"]!!.jsonPrimitive.int shouldBe 1
        stats["device_sessions_active"]!!.jsonPrimitive.int shouldBe 1
        stats["agent_credentials_active"]!!.jsonPrimitive.int shouldBe 1

        data["limits"]!!.jsonObject["listen_port"]!!.jsonPrimitive.int shouldBe 18080
        data["client_config"]!!.jsonObject["site_title"]!!.jsonPrimitive.content shouldBe "星语测试节点"
    }

    @Test
    fun `patch client config validates persists and updates public server metadata`() = testApplication {
        val h = Harness()
        val client = h.install(this)
        val adminToken = h.loginAdmin(client)

        val missingIdem = client.patch("/api/admin/v1/server/client-config") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"site_title":"新标题"}""")
        }
        missingIdem.status shouldBe HttpStatusCode.BadRequest
        Json.parseToJsonElement(missingIdem.bodyAsText()).jsonObject["error"]!!
            .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-1002"

        val badSkin = client.patch("/api/admin/v1/server/client-config") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"default_skin":"invalid_skin"}""")
        }
        badSkin.status shouldBe HttpStatusCode.UnprocessableEntity

        val okPatch = client.patch("/api/admin/v1/server/client-config") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody(
                """{"site_title":"星语定制中心","announcement_enabled":true,"announcement_text":"今晚十点升级维护","announcement_level":"warning","default_skin":"indigo","show_moments":false}""",
            )
        }
        okPatch.status shouldBe HttpStatusCode.OK

        // 匿名读取公开元信息，client_config 必须立即体现最新下发配置
        val metaResp = client.get("/api/server/v1/metadata") {
            header("X-Openchat-Api-Version", "v1")
        }
        metaResp.status shouldBe HttpStatusCode.OK
        val clientCfg = Json.parseToJsonElement(metaResp.bodyAsText()).jsonObject["data"]!!
            .jsonObject["client_config"]!!.jsonObject
        clientCfg["site_title"]!!.jsonPrimitive.content shouldBe "星语定制中心"
        clientCfg["announcement_enabled"]!!.jsonPrimitive.boolean shouldBe true
        clientCfg["announcement_text"]!!.jsonPrimitive.content shouldBe "今晚十点升级维护"
        clientCfg["announcement_level"]!!.jsonPrimitive.content shouldBe "warning"
        clientCfg["default_skin"]!!.jsonPrimitive.content shouldBe "indigo"
        clientCfg["show_moments"]!!.jsonPrimitive.boolean shouldBe false

        // 重启后重新构造 FrontendControlStore，从 settings/frontend-control.json 读取必须依然存在
        val reloaded = FrontendControlStore(h.controlFile, "星语测试节点").current()
        reloaded.siteTitle shouldBe "星语定制中心"
        reloaded.announcementEnabled shouldBe true
        reloaded.announcementText shouldBe "今晚十点升级维护"
        reloaded.showMoments shouldBe false
    }

    @Test
    fun `accounts and audit logs support filtering pagination and strict secret redaction`() = testApplication {
        val h = Harness()
        val client = h.install(this)
        val adminToken = h.loginAdmin(client)

        client.patch("/api/admin/v1/server/client-config") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"welcome_message":"欢迎回家"}""")
        }.status shouldBe HttpStatusCode.OK

        // 账号过滤：按 actor_type=ai
        val aiOnlyResp = client.get("/api/admin/v1/accounts?actor_type=ai") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        aiOnlyResp.status shouldBe HttpStatusCode.OK
        val aiBodyText = aiOnlyResp.bodyAsText()
        aiBodyText shouldNotContain "human-pass-123"
        aiBodyText shouldNotContain "admin-pass-123"
        aiBodyText shouldNotContain h.humanToken
        aiBodyText shouldNotContain h.agentToken
        val aiItems = Json.parseToJsonElement(aiBodyText).jsonObject["data"]!!
            .jsonObject["items"]!!.jsonArray
        aiItems shouldHaveSize 1
        aiItems[0].jsonObject["account_id"]!!.jsonPrimitive.content shouldBe h.aiId
        aiItems[0].jsonObject["active_credential_count"]!!.jsonPrimitive.int shouldBe 1

        // 全量分页 limit=2 测游标
        val page1 = client.get("/api/admin/v1/accounts?limit=2") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        page1.status shouldBe HttpStatusCode.OK
        val p1Data = Json.parseToJsonElement(page1.bodyAsText()).jsonObject["data"]!!.jsonObject
        p1Data["total_count"]!!.jsonPrimitive.int shouldBe 3
        p1Data["items"]!!.jsonArray shouldHaveSize 2
        val cursor = p1Data["next_cursor"]!!.jsonPrimitive.content

        val page2 = client.get("/api/admin/v1/accounts?limit=2&cursor=$cursor") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        page2.status shouldBe HttpStatusCode.OK
        Json.parseToJsonElement(page2.bodyAsText()).jsonObject["data"]!!
            .jsonObject["items"]!!.jsonArray shouldHaveSize 1

        // 审计日志过滤 source=admin：至少包含登录和刚才的 PATCH
        val auditResp = client.get("/api/admin/v1/audit/logs?source=admin") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        auditResp.status shouldBe HttpStatusCode.OK
        val auditItems = Json.parseToJsonElement(auditResp.bodyAsText()).jsonObject["data"]!!
            .jsonObject["items"]!!.jsonArray
        (auditItems.size >= 2) shouldBe true
        auditItems.any {
            it.jsonObject["endpoint"]!!.jsonPrimitive.content == "PATCH /api/admin/v1/server/client-config"
        } shouldBe true
    }

    @Test
    fun `dashboard daily trends returns seven utc days and phase2 controls persist`() = testApplication {
        val h = Harness()
        val client = h.install(this)
        val adminToken = h.loginAdmin(client)

        val tooManyReplies = (1..21).joinToString(",") { "\"模板$it\"" }
        val overLimitPatch = client.patch("/api/admin/v1/server/client-config") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"preset_quick_replies":[$tooManyReplies]}""")
        }
        overLimitPatch.status shouldBe HttpStatusCode.UnprocessableEntity

        val phase2Patch = client.patch("/api/admin/v1/server/client-config") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody(
                """{"maintenance_mode":true,"maintenance_message":"例行备份中","allow_registration":false,"show_contacts":false,"show_quick_replies":true,"show_stickers":false,"allow_message_export":false,"default_font_size":"large","custom_footer_text":"星语私部署测试站","preset_quick_replies":["已收到","请稍候"]}""",
            )
        }
        phase2Patch.status shouldBe HttpStatusCode.OK

        val metaResp = client.get("/api/server/v1/metadata") {
            header("X-Openchat-Api-Version", "v1")
        }
        metaResp.status shouldBe HttpStatusCode.OK
        val cfg = Json.parseToJsonElement(metaResp.bodyAsText()).jsonObject["data"]!!
            .jsonObject["client_config"]!!.jsonObject
        cfg["maintenance_mode"]!!.jsonPrimitive.boolean shouldBe true
        cfg["maintenance_message"]!!.jsonPrimitive.content shouldBe "例行备份中"
        cfg["allow_registration"]!!.jsonPrimitive.boolean shouldBe false
        cfg["show_contacts"]!!.jsonPrimitive.boolean shouldBe false
        cfg["show_stickers"]!!.jsonPrimitive.boolean shouldBe false
        cfg["allow_message_export"]!!.jsonPrimitive.boolean shouldBe false
        cfg["default_font_size"]!!.jsonPrimitive.content shouldBe "large"
        cfg["custom_footer_text"]!!.jsonPrimitive.content shouldBe "星语私部署测试站"
        cfg["preset_quick_replies"]!!.jsonArray shouldHaveSize 2

        val dashResp = client.get("/api/admin/v1/server/dashboard") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        dashResp.status shouldBe HttpStatusCode.OK
        val trends = Json.parseToJsonElement(dashResp.bodyAsText()).jsonObject["data"]!!
            .jsonObject["daily_trends"]!!.jsonArray
        trends shouldHaveSize 7
        val today = trends.last().jsonObject
        today["new_accounts"]!!.jsonPrimitive.int shouldBe 3
        today["new_messages"]!!.jsonPrimitive.int shouldBe 1
        today["new_moments"]!!.jsonPrimitive.int shouldBe 1
        (today["api_requests"]!!.jsonPrimitive.int >= 2) shouldBe true
    }

    @Test
    fun `groups endpoint supports search status filter pagination and omits message text`() = testApplication {
        val h = Harness()
        val client = h.install(this)
        val adminToken = h.loginAdmin(client)

        val forbiddenByHuman = client.get("/api/admin/v1/groups") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer ${h.humanToken}")
        }
        forbiddenByHuman.status shouldBe HttpStatusCode.Unauthorized

        val listResp = client.get("/api/admin/v1/groups?q=内测&status=active") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        listResp.status shouldBe HttpStatusCode.OK
        val bodyText = listResp.bodyAsText()
        bodyText shouldNotContain "你好星语控制中心"
        val data = Json.parseToJsonElement(bodyText).jsonObject["data"]!!.jsonObject
        data["total_count"]!!.jsonPrimitive.int shouldBe 1
        val item = data["items"]!!.jsonArray[0].jsonObject
        item["name"]!!.jsonPrimitive.content shouldBe "星语内测群"
        item["active_member_count"]!!.jsonPrimitive.int shouldBe 2
        item["created_by_display_name"]!!.jsonPrimitive.content shouldBe "测试真人小星"
    }

    @Test
    fun `account sessions detail and revoke all immediately invalidate sessions and credentials`() = testApplication {
        val h = Harness()
        val client = h.install(this)
        val adminToken = h.loginAdmin(client)

        val unauthRevoke = client.post("/api/admin/v1/accounts/${h.humanId}/revoke-all") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer ${h.agentToken}")
        }
        unauthRevoke.status shouldBe HttpStatusCode.Unauthorized

        val humanDetailResp = client.get("/api/admin/v1/accounts/${h.humanId}/sessions") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        humanDetailResp.status shouldBe HttpStatusCode.OK
        val humanDetailText = humanDetailResp.bodyAsText()
        humanDetailText shouldNotContain h.humanToken
        val humanSessions = Json.parseToJsonElement(humanDetailText).jsonObject["data"]!!
            .jsonObject["device_sessions"]!!.jsonArray
        humanSessions shouldHaveSize 1
        humanSessions[0].jsonObject["status"]!!.jsonPrimitive.content shouldBe "active"

        val revokeHuman = client.post("/api/admin/v1/accounts/${h.humanId}/revoke-all") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        revokeHuman.status shouldBe HttpStatusCode.OK
        Json.parseToJsonElement(revokeHuman.bodyAsText()).jsonObject["data"]!!
            .jsonObject["revoked_sessions"]!!.jsonPrimitive.int shouldBe 1

        // 幂等重复调用返回 0，且原设备访问令牌已被立即吊销
        val revokeHumanAgain = client.post("/api/admin/v1/accounts/${h.humanId}/revoke-all") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        revokeHumanAgain.status shouldBe HttpStatusCode.OK
        Json.parseToJsonElement(revokeHumanAgain.bodyAsText()).jsonObject["data"]!!
            .jsonObject["revoked_sessions"]!!.jsonPrimitive.int shouldBe 0
        kotlin.runCatching { h.sessions.verifyAccessToken(h.humanToken) }.isFailure shouldBe true

        val revokeAi = client.post("/api/admin/v1/accounts/${h.aiId}/revoke-all") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        revokeAi.status shouldBe HttpStatusCode.OK
        Json.parseToJsonElement(revokeAi.bodyAsText()).jsonObject["data"]!!
            .jsonObject["revoked_credentials"]!!.jsonPrimitive.int shouldBe 1
        kotlin.runCatching { h.credentials.verify(h.agentToken) }.isFailure shouldBe true
    }

    @Test
    fun `registration invites issue list and revoke lifecycle enforces H08 and redaction`() = testApplication {
        val h = Harness()
        val client = h.install(this)
        val adminToken = h.loginAdmin(client)

        val unauthIssue = client.post("/api/admin/v1/registration/invites") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer ${h.humanToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"max_uses":2}""")
        }
        unauthIssue.status shouldBe HttpStatusCode.Unauthorized

        val issueResp = client.post("/api/admin/v1/registration/invites") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"max_uses":3,"ttl_seconds":3600}""")
        }
        issueResp.status shouldBe HttpStatusCode.OK
        val issued = Json.parseToJsonElement(issueResp.bodyAsText()).jsonObject["data"]!!.jsonObject
        val plainCode = issued["code"]!!.jsonPrimitive.content
        val inviteId = issued["invite"]!!.jsonObject["invite_id"]!!.jsonPrimitive.content
        issued["invite"]!!.jsonObject["remaining_uses"]!!.jsonPrimitive.int shouldBe 3

        val listResp = client.get("/api/admin/v1/registration/invites?status=active") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        listResp.status shouldBe HttpStatusCode.OK
        val listText = listResp.bodyAsText()
        listText shouldNotContain plainCode
        val inviteItems = Json.parseToJsonElement(listText).jsonObject["data"]!!
            .jsonObject["items"]!!.jsonArray
        inviteItems shouldHaveSize 1
        inviteItems[0].jsonObject["invite_id"]!!.jsonPrimitive.content shouldBe inviteId

        val revokeResp = client.delete("/api/admin/v1/registration/invites/$inviteId") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        revokeResp.status shouldBe HttpStatusCode.OK
        Json.parseToJsonElement(revokeResp.bodyAsText()).jsonObject["data"]!!
            .jsonObject["status"]!!.jsonPrimitive.content shouldBe "revoked"

        // 吊销后即时失效，无法被消费
        val inviteSvc = RegistrationInviteService(h.db)
        kotlin.runCatching {
            inviteSvc.consume(plainCode, VerificationMethod.INVITE_CODE, UtcClock.now())
        }.exceptionOrNull()!!::class shouldBe InviteInvalidException::class
    }

    @Test
    fun `unified requireAdminAuth middleware rejects unauthenticated and non-admin callers before write validation`() = testApplication {
        val h = Harness()
        val client = h.install(this)

        // 故意不携带 X-Openchat-Idempotency-Key：统一中间件必须在写参数/幂等键校验前率先拒绝未认证与非管理员令牌（401 OCH-2001）
        val tokens = listOf(null, "Bearer invalid-garbage-token", "Bearer ${h.humanToken}", "Bearer ${h.agentToken}")
        for (auth in tokens) {
            val patchResp = client.patch("/api/admin/v1/server/client-config") {
                header("X-Openchat-Api-Version", "v1")
                if (auth != null) header(HttpHeaders.Authorization, auth)
                contentType(ContentType.Application.Json)
                setBody("""{"site_title":"hack"}""")
            }
            patchResp.status shouldBe HttpStatusCode.Unauthorized
            Json.parseToJsonElement(patchResp.bodyAsText()).jsonObject["error"]!!
                .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-2001"

            val revokeResp = client.post("/api/admin/v1/accounts/${h.humanId}/revoke-all") {
                header("X-Openchat-Api-Version", "v1")
                if (auth != null) header(HttpHeaders.Authorization, auth)
            }
            revokeResp.status shouldBe HttpStatusCode.Unauthorized
            Json.parseToJsonElement(revokeResp.bodyAsText()).jsonObject["error"]!!
                .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-2001"

            val invitePostResp = client.post("/api/admin/v1/registration/invites") {
                header("X-Openchat-Api-Version", "v1")
                if (auth != null) header(HttpHeaders.Authorization, auth)
                contentType(ContentType.Application.Json)
                setBody("""{"max_uses":1}""")
            }
            invitePostResp.status shouldBe HttpStatusCode.Unauthorized
            Json.parseToJsonElement(invitePostResp.bodyAsText()).jsonObject["error"]!!
                .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-2001"

            val inviteDelResp = client.delete("/api/admin/v1/registration/invites/${UuidV7.generate()}") {
                header("X-Openchat-Api-Version", "v1")
                if (auth != null) header(HttpHeaders.Authorization, auth)
            }
            inviteDelResp.status shouldBe HttpStatusCode.Unauthorized
            Json.parseToJsonElement(inviteDelResp.bodyAsText()).jsonObject["error"]!!
                .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-2001"
        }
    }

    @Test
    fun `admin token is rejected on app and agent surfaces under H08 bidirectional isolation`() = testApplication {
        val h = Harness()
        val client = h.install(this)
        val adminToken = h.loginAdmin(client)

        val appWithAdmin = client.get("/api/app/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        appWithAdmin.status shouldBe HttpStatusCode.Unauthorized
        Json.parseToJsonElement(appWithAdmin.bodyAsText()).jsonObject["error"]!!
            .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-2001"

        val agentWithAdmin = client.get("/api/agent/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        agentWithAdmin.status shouldBe HttpStatusCode.Unauthorized
        Json.parseToJsonElement(agentWithAdmin.bodyAsText()).jsonObject["error"]!!
            .jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-2001"

        // 正向基线：普通设备会话可读 App 面，Agent 凭证可读 Agent 面
        val appWithHuman = client.get("/api/app/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer ${h.humanToken}")
        }
        appWithHuman.status shouldBe HttpStatusCode.OK

        val agentWithCred = client.get("/api/agent/v1/accounts/me/profile") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer ${h.agentToken}")
        }
        agentWithCred.status shouldBe HttpStatusCode.OK
    }

    @Test
    fun `every admin control write route writes api_request audit on both success and failure`() = testApplication {
        val h = Harness()
        val client = h.install(this)
        val adminToken = h.loginAdmin(client)

        // 1. PATCH /server/client-config 失败校验 -> 落失败审计
        val badPatch = client.patch("/api/admin/v1/server/client-config") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"site_title":"   "}""")
        }
        badPatch.status shouldBe HttpStatusCode.UnprocessableEntity

        // 2. POST /accounts/{account_id}/revoke-all 不存在账号 -> 落失败审计
        val badRevoke = client.post("/api/admin/v1/accounts/${UuidV7.generate()}/revoke-all") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        badRevoke.status shouldBe HttpStatusCode.Forbidden

        // 3. POST /registration/invites 越界 max_uses -> 落失败审计
        val badInvite = client.post("/api/admin/v1/registration/invites") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"max_uses":99999}""")
        }
        badInvite.status shouldBe HttpStatusCode.UnprocessableEntity

        // 4. DELETE /registration/invites/{invite_id} 不存在邀请码 -> 落失败审计
        val badDelInvite = client.delete("/api/admin/v1/registration/invites/${UuidV7.generate()}") {
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", UuidV7.generate())
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        badDelInvite.status shouldBe HttpStatusCode.Forbidden

        // 查 api_request 确认 4 条管理写路由的失败分支全部记录审计
        val auditResp = client.get("/api/admin/v1/audit/logs?source=admin&limit=50") {
            header("X-Openchat-Api-Version", "v1")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
        }
        auditResp.status shouldBe HttpStatusCode.OK
        val items = Json.parseToJsonElement(auditResp.bodyAsText()).jsonObject["data"]!!
            .jsonObject["items"]!!.jsonArray
            .map { it.jsonObject["endpoint"]!!.jsonPrimitive.content to it.jsonObject["result"]!!.jsonPrimitive.content }

        items.any { it.first == "PATCH /api/admin/v1/server/client-config" && it.second == "OCH-1007" } shouldBe true
        items.any { it.first == "POST /api/admin/v1/accounts/{account_id}/revoke-all" && it.second == "OCH-3001" } shouldBe true
        items.any { it.first == "POST /api/admin/v1/registration/invites" && it.second == "OCH-1007" } shouldBe true
        items.any { it.first == "DELETE /api/admin/v1/registration/invites/{invite_id}" && it.second == "OCH-3001" } shouldBe true
    }
}
