package openchat.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.core.account.AccountDeletionService
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialDeactivatedException
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.PasswordCredentialService
import openchat.core.auth.PasswordHashParams
import openchat.core.conversation.GroupAccessGuard
import openchat.core.moment.MomentService
import openchat.core.moment.MomentServiceLimits
import openchat.core.relation.RelationService
import openchat.governance.ModerationActionType
import openchat.governance.ModerationDecision
import openchat.governance.ModerationService
import openchat.governance.ReportReasonCode
import openchat.governance.ReportResourceType
import openchat.governance.ReportService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-532 服务端安全与失效总线装配加固行为判据：
 * 1. 被封禁账号禁止密码重登与会话/Agent 凭证签发（OCH-2004），解封后恢复；
 * 2. 真实装配下管理员封禁账号时，既有的 Agent WebSocket 在线连接立即收到 4403 断链；
 * 3. 真实装配下账号注销冷却到期完成时，既有的 Agent WebSocket 在线连接立即收到 4403 断链。
 */
class BanLoginAndWsInvalidationHardeningTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val servers = mutableListOf<io.ktor.server.engine.EmbeddedServer<*, *>>()
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    private val hashParams = PasswordHashParams(
        iterations = PasswordHashParams.MIN_ITERATIONS,
        saltBytes = PasswordHashParams.MIN_SALT_BYTES,
        keyBits = PasswordHashParams.MIN_KEY_BITS,
    )

    @AfterEach
    fun cleanup() {
        servers.forEach { runCatching { it.stop(200, 1000) } }
        servers.clear()
        dbs.forEach { runCatching { it.close() } }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    @Test
    fun `banned account cannot re-login or issue tokens and recovers after unban`() {
        val dir = Path.of("build", "test-data", "da532-domain-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
        val bus = CredentialInvalidationBus()
        val agents = AgentCredentialService(db, bus)
        val sessions = DeviceSessionService(db)
        val passwords = PasswordCredentialService(db)
        val accounts = AccountService(db)
        val now = UtcClock.now()

        val reporter = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "举报人").accountId
        val target = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "被封禁人").accountId
        passwords.create(target, "banned_user_1", "StrongPass!123", hashParams, now)
        RelationService(db).establish(reporter, target, now = now)

        val moments = MomentService(
            db = db,
            limits = MomentServiceLimits(2000, 9),
            media = openchat.core.media.MediaService(
                db = db,
                mediaDir = dir.resolve("media").also { Files.createDirectories(it) },
                limits = openchat.core.media.MediaServiceLimits(65536, 60, 131072),
            ),
        )
        val reports = ReportService(db, moments, GroupAccessGuard(db))
        val moderation = ModerationService(db, agents, sessions)

        val report = db.transaction { conn ->
            reports.submit(
                connection = conn,
                reporterAccountId = reporter,
                resourceType = ReportResourceType.ACCOUNT,
                resourceId = target,
                reasonCode = ReportReasonCode.SPAM,
                reasonDetail = "ban test",
                conversationId = null,
                source = Source.APP,
                credentialId = null,
                now = now,
            ).report
        }
        db.transaction { conn ->
            moderation.resolve(
                connection = conn,
                reportId = report.reportId,
                decision = ModerationDecision.RESOLVED,
                action = ModerationActionType.BAN,
                reason = "违规封禁",
                actedBy = "admin",
                credentialId = null,
                occurredAt = now,
            )
            moderation.banAccount(
                connection = conn,
                accountId = target,
                reportId = report.reportId,
                reason = "确认封禁",
                actedBy = "admin",
                credentialId = null,
                now = now,
            )
        }

        // 封禁期间：密码校验、会话签发、Agent 凭证签发均应被 OCH-2004 拒绝
        val pwFailure = shouldThrow<CredentialDeactivatedException> {
            passwords.verify("banned_user_1", "StrongPass!123")
        }
        pwFailure.errorCode shouldBe OchErrorCode.OCH_2004

        val sessionFailure = shouldThrow<CredentialDeactivatedException> {
            sessions.issue(target, "dev-after-ban", sessionTtlSeconds = 3600, now = now)
        }
        sessionFailure.errorCode shouldBe OchErrorCode.OCH_2004

        val agentFailure = shouldThrow<CredentialDeactivatedException> {
            agents.issue(target, maxPerAccount = 5, ttlSeconds = 3600, now = now)
        }
        agentFailure.errorCode shouldBe OchErrorCode.OCH_2004

        // 解封后应恢复正常登录与签发能力
        db.transaction { conn ->
            moderation.liftBan(conn, target, "误封解封", actedBy = "admin", now = now)
        }
        passwords.verify("banned_user_1", "StrongPass!123") shouldBe target
        val recoveredSession = sessions.issue(target, "dev-after-unban", sessionTtlSeconds = 3600, now = now)
        sessions.verifyAccessToken(recoveredSession.accessToken, now).accountId shouldBe target
    }

    @Test
    fun `banning via admin HTTP rejects subsequent login and closes active agent WS with 4403`() {
        val boot = startRealServer("ban-ws")
        val now = UtcClock.now()
        val accounts = AccountService(boot.db)
        val passwords = PasswordCredentialService(boot.db)
        val reporterId = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "举报方").accountId
        val targetId = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "目标账号").accountId
        passwords.create(targetId, "ws_ban_target", "TargetPass!123", hashParams, now)
        RelationService(boot.db).establish(reporterId, targetId, now = now)

        val reporterToken = DeviceSessionService(boot.db)
            .issue(reporterId, "dev-reporter", 3600, now).accessToken
        val targetAgentToken = AgentCredentialService(boot.db)
            .issue(targetId, maxPerAccount = 5, ttlSeconds = 3600, now = now).token

        val wsClosed = CountDownLatch(1)
        val closeCode = AtomicInteger(-1)
        val ws = openAgentWs(boot.port, targetAgentToken, wsClosed, closeCode)
        try {
            // 管理员登录
            val adminLoginResp = httpPostJson(
                "${boot.baseUrl}/api/admin/v1/sessions",
                token = null,
                idem = "idem-admin-login-${UuidV7.generate()}",
                body = """{"username":"${boot.adminUsername}","password":"${boot.adminPassword}"}""",
            )
            adminLoginResp.statusCode() shouldBe 200
            val adminToken = dataOf(adminLoginResp.body())["admin_token"]!!.jsonPrimitive.content

            // 举报目标账号
            val reportResp = httpPostJson(
                "${boot.baseUrl}/api/app/v1/reports",
                token = reporterToken,
                idem = "idem-report-${UuidV7.generate()}",
                body = """{"resource_type":"account","resource_id":"$targetId","reason_code":"spam","reason_detail":"ws ban"}""",
            )
            reportResp.statusCode() shouldBe 200
            val reportId = dataOf(reportResp.body())["report_id"]!!.jsonPrimitive.content

            // 管理员先处置为 ban，再执行封禁
            val resolveResp = httpPostJson(
                "${boot.baseUrl}/api/admin/v1/moderation/reports/$reportId/resolution",
                token = adminToken,
                idem = "idem-resolve-${UuidV7.generate()}",
                body = """{"decision":"resolved","action":"ban","reason":"违规"}""",
            )
            resolveResp.statusCode() shouldBe 200

            val banResp = httpPostJson(
                "${boot.baseUrl}/api/admin/v1/moderation/accounts/$targetId/ban",
                token = adminToken,
                idem = "idem-ban-${UuidV7.generate()}",
                body = """{"report_id":"$reportId","reason":"封禁生效"}""",
            )
            banResp.statusCode() shouldBe 200

            // 1) 在线 Agent WS 必须被总线立即断链（4403）
            wsClosed.await(4, TimeUnit.SECONDS) shouldBe true
            closeCode.get() shouldBe 4403

            // 2) 被封禁后尝试重新登录必须被拒绝（401 OCH-2004），不能绕过封禁
            val reloginResp = httpPostJson(
                "${boot.baseUrl}/api/app/v1/auth/sessions",
                token = null,
                idem = "idem-relogin-${UuidV7.generate()}",
                body = """{"username":"ws_ban_target","password":"TargetPass!123","device_id":"new-dev-1"}""",
            )
            reloginResp.statusCode() shouldBe 401
            errorCodeOf(reloginResp.body()) shouldBe "OCH-2004"

            // 3) 解封后再次登录恢复成功
            val unbanResp = httpDeleteJson(
                "${boot.baseUrl}/api/admin/v1/moderation/accounts/$targetId/ban",
                token = adminToken,
                idem = "idem-unban-${UuidV7.generate()}",
                body = """{"reason":"解除封禁"}""",
            )
            unbanResp.statusCode() shouldBe 200

            val okLoginResp = httpPostJson(
                "${boot.baseUrl}/api/app/v1/auth/sessions",
                token = null,
                idem = "idem-oklogin-${UuidV7.generate()}",
                body = """{"username":"ws_ban_target","password":"TargetPass!123","device_id":"new-dev-2"}""",
            )
            okLoginResp.statusCode() shouldBe 200
        } finally {
            runCatching { ws.abort() }
        }
    }

    @Test
    fun `completing account deletion via runtime closes active agent WS with 4403`() {
        val boot = startRealServer("del-ws")
        val now = UtcClock.now()
        val accounts = AccountService(boot.db)
        val userId = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "待注销人").accountId
        val sessionToken = DeviceSessionService(boot.db)
            .issue(userId, "dev-del", 3600, now).accessToken
        val agentToken = AgentCredentialService(boot.db)
            .issue(userId, maxPerAccount = 5, ttlSeconds = 3600, now = now).token

        val wsClosed = CountDownLatch(1)
        val closeCode = AtomicInteger(-1)
        val ws = openAgentWs(boot.port, agentToken, wsClosed, closeCode)
        try {
            // 申请一次注销确认并提交注销申请
            val confirmResp = httpPostJson(
                "${boot.baseUrl}/api/app/v1/accounts/deletion/confirmation",
                token = sessionToken,
                idem = "idem-del-conf-${UuidV7.generate()}",
                body = "{}",
            )
            confirmResp.statusCode() shouldBe 200
            val confirmToken = dataOf(confirmResp.body())["confirmation_token"]!!.jsonPrimitive.content

            val reqDelResp = httpPostJson(
                "${boot.baseUrl}/api/app/v1/accounts/deletion",
                token = sessionToken,
                idem = "idem-del-req-${UuidV7.generate()}",
                body = """{"confirmation_token":"$confirmToken","reason":"self-delete"}""",
            )
            reqDelResp.statusCode() shouldBe 200

            // 将冷却截止时间推至过去，等待后台 deletion-completion 循环（1s 轮询）触发 completeDue
            boot.db.transaction { conn ->
                conn.prepareStatement(
                    "UPDATE account_deletion SET started_at = '2020-01-01T00:00:00.000Z', " +
                        "cooldown_ends_at = '2020-01-02T00:00:00.000Z' WHERE account_id = ?",
                ).use { st ->
                    st.setString(1, userId)
                    st.executeUpdate()
                }
            }

            wsClosed.await(5, TimeUnit.SECONDS) shouldBe true
            closeCode.get() shouldBe 4403
        } finally {
            runCatching { ws.abort() }
        }
    }

    private data class RealBoot(
        val db: SqliteDatabase,
        val baseUrl: String,
        val port: Int,
        val adminUsername: String,
        val adminPassword: String,
    )

    private fun startRealServer(label: String): RealBoot {
        val dir = Path.of("build", "test-data", "da532-$label-${System.nanoTime()}").toAbsolutePath()
        val dbPath = dir.resolve("data")
        Files.createDirectories(dbPath)
        roots.add(dir)

        val identityKeyPath = dir.resolve("identity-key.pem")
        Files.writeString(identityKeyPath, IdentityCert.generateKeyPem())
        val port = ServerSocket(0).use { it.localPort }
        val adminUser = "admin_hardening_1"
        val adminPass = "AdminPass!12345"

        val config = OchRuntimeConfig.fromEnv { name ->
            when (name) {
                "OCH_DATA_DIR" -> dbPath.toString()
                "OCH_SERVER_BASE_URL" -> "http://127.0.0.1:$port"
                "OCH_SERVER_DISPLAY_NAME" -> "hardening-test-server"
                "OCH_SERVER_IDENTITY_KEY_PATH" -> identityKeyPath.toString()
                "OCH_PASSWORD_HASH_PARAMS" -> "${PasswordHashParams.MIN_ITERATIONS}/${PasswordHashParams.MIN_SALT_BYTES}/${PasswordHashParams.MIN_KEY_BITS}"
                "OCH_SESSION_EXPIRES_SECONDS" -> "3600"
                "OCH_CREDENTIAL_MAX_PER_ACCOUNT" -> "5"
                "OCH_MEDIA_MAX_FILE_BYTES" -> "1048576"
                "OCH_MEDIA_MAX_VOICE_SECONDS" -> "60"
                "OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT" -> "104857600"
                "OCH_CONTENT_MAX_MOMENT_CHARS" -> "2000"
                "OCH_CONTENT_MAX_MOMENT_IMAGES" -> "9"
                "OCH_REG_SELF_ENABLED" -> "false"
                "OCH_REG_DAILY_QUOTA_PER_SOURCE" -> "100"
                "OCH_REG_RATE_LIMIT_PER_SOURCE" -> "100/60"
                "OCH_LIMIT_RETRY_AFTER_SECONDS" -> "5"
                "OCH_LIMIT_REQUESTS_PER_MINUTE" -> "1000"
                "OCH_AUDIT_SOURCE_TAG_ENABLED" -> "true"
                "OCH_IDEMPOTENCY_RESULT_TTL_SECONDS" -> "1800"
                "OCH_PAGINATION_DEFAULT_LIMIT" -> "30"
                "OCH_PAGINATION_MAX_LIMIT" -> "50"
                "OCH_MESSAGE_RECALL_WINDOW_SECONDS" -> "120"
                "OCH_WEBHOOK_DELIVERY_TIMEOUT_MS" -> "10000"
                "OCH_WS_HEARTBEAT_SECONDS" -> "15"
                "OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS" -> "86400"
                "OCH_EVENT_PULL_MAX_COUNT" -> "200"
                "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT" -> "8"
                "OCH_FEDERATION_DISABLED_NOTICE_ENABLED" -> "false"
                "OCH_GROUP_MAX_MEMBERS" -> "100"
                "OCH_GROUP_MAX_PER_ACCOUNT" -> "50"
                "OCH_LOG_LEVEL" -> "info"
                "OCH_API_REQUEST_TIMEOUT_MS" -> "15000"
                "OCH_EVENT_RETENTION_DAYS" -> "7"
                "OCH_EVENT_RETENTION_MAX_PER_ACCOUNT" -> "10000"
                "OCH_LOG_PRIVACY_RETENTION_DAYS" -> "30"
                "OCH_ADMIN_INITIAL_ACCOUNT" -> adminUser
                else -> null
            }
        }
        val db = SqliteDatabase.open(DataRoot.of(dbPath, resolvedFrom = "test")).also { dbs.add(it) }
        ServerIdentityBootstrap.ensure(db, config.identityKeyPath)
        val adminAcc = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "管理员").accountId
        PasswordCredentialService(db).create(adminAcc, adminUser, adminPass, hashParams, UtcClock.now())

        val server = buildOpenchatServer(config, db, webhookPollSeconds = 1)
        server.start(wait = false)
        servers.add(server)
        return RealBoot(db, "http://127.0.0.1:$port", port, adminUser, adminPass)
    }

    private fun openAgentWs(
        port: Int,
        agentToken: String,
        closedLatch: CountDownLatch,
        closeCode: AtomicInteger,
    ): WebSocket {
        val opened = CompletableFuture<WebSocket>()
        val ws = http.newWebSocketBuilder()
            .header("Authorization", "Bearer $agentToken")
            .header("X-Openchat-Api-Version", "v1")
            .connectTimeout(Duration.ofSeconds(5))
            .buildAsync(
                URI.create("ws://127.0.0.1:$port/ws/agent/v1"),
                object : WebSocket.Listener {
                    override fun onOpen(webSocket: WebSocket) {
                        opened.complete(webSocket)
                        webSocket.request(10)
                    }

                    override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String?): CompletionStage<*>? {
                        closeCode.set(statusCode)
                        closedLatch.countDown()
                        return CompletableFuture.completedFuture(null)
                    }

                    override fun onError(webSocket: WebSocket, error: Throwable?) {
                        closedLatch.countDown()
                    }
                },
            ).join()
        opened.get(5, TimeUnit.SECONDS)
        return ws
    }

    private fun httpPostJson(url: String, token: String?, idem: String, body: String): HttpResponse<String> {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("X-Openchat-Api-Version", "v1")
            .header("X-Openchat-Idempotency-Key", idem)
            .header("Content-Type", "application/json")
        if (token != null) builder.header("Authorization", "Bearer $token")
        return http.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun httpDeleteJson(url: String, token: String, idem: String, body: String): HttpResponse<String> {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $token")
            .header("X-Openchat-Api-Version", "v1")
            .header("X-Openchat-Idempotency-Key", idem)
            .header("Content-Type", "application/json")
            .method("DELETE", HttpRequest.BodyPublishers.ofString(body))
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun errorCodeOf(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
}
