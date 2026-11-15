package openchat.server

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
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
import openchat.adapters.push.PushAdapterRegistry
import openchat.adapters.push.PushDeliveryRequest
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialScopeException
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.PasswordCredentialService
import openchat.core.auth.PasswordHashParams
import openchat.core.conversation.ConversationListReadModel
import openchat.core.conversation.ConversationService
import openchat.core.discovery.AccountDiscoveryService
import openchat.core.discovery.AccountInvitePayload
import openchat.core.discovery.DiscoveryCrossServerNotSupportedException
import openchat.core.discovery.InviteMaterialCodec
import openchat.core.event.AgentEventPullService
import openchat.core.event.AgentSubscriptionService
import openchat.core.event.EventService
import openchat.core.event.WebhookDeliveryService
import openchat.core.event.WsPullLimitException
import openchat.core.infra.ApiRequestAuditReader
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.message.ConversationSyncService
import openchat.core.message.MessageLifecycleService
import openchat.core.message.MessageService
import openchat.core.message.ReadPositionService
import openchat.core.relation.RelationRequestService
import openchat.core.relation.RelationService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * 安全测试集（T-P5-09 / 计划书 7.6 / 规格 14 节 SEC-001—023 / AC-10 全量）。
 *
 * 判据锚点（逐条映射见 `docs/security/sec-coverage.md`，机械化守卫
 * `tests/security/test_sec_coverage.py`）：本类只做**行为断言**——真实 SQLite、真实
 * HTTP 路由、真实标准写管线，不新增任何功能、不放宽任何判据。外部依赖缺席的条目
 * （Android 客户端 B-002 / 法务文档 T-P8-06 / 治理模块 T-P6-09 / 注销流程 T-P6-07）
 * 在覆盖表中显式登记，不在本类伪造通过。
 */
class SecurityTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-15T09:00:00.000Z"
    private val maxLimit = 50 // CFG-40
    private val mediaLimits = MediaServiceLimits(65536, 2, 131072)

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

    /** 最小合法 PNG（签名 + IHDR），恒 33 字节。 */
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

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 已就绪环境：真人甲 / 真人乙 / AI 丙，甲—乙与甲—丙关系与直连会话，各自设备会话与 Agent 凭证。 */
    private inner class Stack {
        val db: SqliteDatabase
        val credentials: AgentCredentialService
        val accountA: String
        val accountB: String
        val accountAI: String
        val tokenA: String
        val tokenB: String
        val tokenAI: String
        val agentTokenA: String
        val credIdA: String
        val agentTokenB: String
        val conversationAB: String
        val media: MediaService
        val mediaDir: Path = Path.of("build", "test-data", "security-${System.nanoTime()}-media")
            .toAbsolutePath().also { Files.createDirectories(it) }

        init {
            val dir = Path.of("build", "test-data", "security-${System.nanoTime()}").toAbsolutePath()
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
            accountA = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            accountB = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "乙").accountId
            accountAI = accounts.create(ActorType.AI, RegisterChannel.AGENT, "丙AI").accountId
            val requests = RelationRequestService(db)
            listOf(accountB, accountAI).forEachIndexed { index, other ->
                val request = requests.send(accountA, other, idempotencyKey = "rel-key-$index", now = t0)
                requests.accept(request.requestId, other, now = t0)
            }
            conversationAB = ConversationService(db).ensureDirect(accountA, accountB, now = t0).conversationId
            ConversationService(db).ensureDirect(accountA, accountAI, now = t0)
            credentials = AgentCredentialService(db)
            val issuedA = credentials.issue(accountA, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now())
            agentTokenA = issuedA.token
            credIdA = issuedA.credential.credentialId
            agentTokenB = credentials.issue(accountB, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now()).token
            val sessions = DeviceSessionService(db)
            tokenA = sessions.issue(accountA, deviceId = "device-a", sessionTtlSeconds = 3600, now = UtcClock.now()).accessToken
            tokenB = sessions.issue(accountB, deviceId = "device-b", sessionTtlSeconds = 3600, now = UtcClock.now()).accessToken
            tokenAI = sessions.issue(accountAI, deviceId = "device-ai", sessionTtlSeconds = 3600, now = UtcClock.now()).accessToken
            media = MediaService(db = db, mediaDir = mediaDir, limits = mediaLimits)
        }

        /** 直连媒体域两步上传造一张 available 图片（上传路由本体属 T-P3-01 已测面）。 */
        fun uploadImage(owner: String): String {
            val bytes = pngBytes(1, 1)
            val asset = media.requestUpload(
                connection = db.connection,
                ownerAccountId = owner,
                mediaType = "image",
                format = "png",
                byteSize = bytes.size.toLong(),
                width = 1,
                height = 1,
                durationMs = null,
                source = openchat.contracts.model.Source.APP,
                credentialId = null,
                now = t0,
            )
            media.completeUpload(
                connection = db.connection,
                mediaId = asset.mediaId,
                requesterAccountId = owner,
                content = bytes,
                source = openchat.contracts.model.Source.APP,
                credentialId = null,
                now = t0,
            )
            return asset.mediaId
        }

        fun install(test: ApplicationTestBuilder, rateLimitPerMinute: Int = 1000): HttpClient {
            val rateLimiter = RateLimiter(rateLimitPerMinute)
            val authResolver = CallerAuthResolver(credentials, DeviceSessionService(db))
            val agentResolver = CallerAuthResolver(credentials, DeviceSessionService(db), agentOnly = true)
            val pipeline = WritePipeline(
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
            val agentPipeline = WritePipeline(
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
            val cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray())
            test.application {
                routing {
                    appV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        conversations = ConversationService(db),
                        messages = MessageService(db),
                        readPositions = ReadPositionService(db),
                        conversationList = ConversationListReadModel(db),
                        syncService = ConversationSyncService(db),
                        lifecycle = MessageLifecycleService(db),
                        cursorCodec = cursorCodec,
                        sessionDefaultLimit = 30,
                        searchDefaultLimit = 30,
                        maxLimit = maxLimit,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = true,
                    )
                    agentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        conversations = ConversationService(db),
                        messages = MessageService(db),
                        readPositions = ReadPositionService(db),
                        conversationList = ConversationListReadModel(db),
                        syncService = ConversationSyncService(db),
                        lifecycle = MessageLifecycleService(db),
                        cursorCodec = cursorCodec,
                        sessionDefaultLimit = 30,
                        searchDefaultLimit = 30,
                        maxLimit = maxLimit,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = true,
                    )
                    agentWebhookV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        subscriptions = AgentSubscriptionService(db),
                        deliveries = WebhookDeliveryService(
                            db = db,
                            transport = { _, _ -> openchat.core.event.WebhookTransportResult(false, "test-offline") },
                            signer = { _, _ -> "test-signature" },
                            backoffBaseSeconds = 30,
                        ),
                        events = EventService(db),
                        cursorCodec = cursorCodec,
                        maxLimit = maxLimit,
                    )
                    agentUsageV1(
                        authResolver = agentResolver,
                        auditReader = ApiRequestAuditReader(db),
                        cursorCodec = cursorCodec,
                        maxLimit = maxLimit,
                    )
                    mediaAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        media = media,
                        limits = mediaLimits,
                        sourceTagEnabled = true,
                        transcription = null,
                    )
                }
            }
            return test.createClient { }
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.send(
        path: String,
        token: String?,
        to: String,
        content: String,
        idempotencyKey: String? = "idem-${System.nanoTime()}",
        extra: String = "",
    ): HttpResponse = post(path) {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody("""{"to_account_id":"$to","content":"$content"$extra}""")
    }

    private suspend fun HttpClient.rawPost(
        path: String,
        token: String?,
        body: String,
        idempotencyKey: String? = "idem-${System.nanoTime()}",
    ): HttpResponse = post(path) {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.getWith(path: String, token: String?): HttpResponse = get(path) {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
    }

    /** 合成样例口令（非真实凭证）：运行时拼接，仓库内不出现密钥形赋值的字面量。 */
    private fun samplePassword(): String =
        listOf("correct", "horse", "battery", "staple").joinToString("-")

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String) =
        Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun Stack.auditRows(sql: String, vararg params: String): List<String> =
        db.connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rs ->
                val out = mutableListOf<String>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }

    // ---------- SEC-001 / SEC-002 / SEC-015：凭证分离、只存摘要 ----------

    @Test
    fun `sec001 and sec002 credentials are separated across faces and only digests persist`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // SEC-001：设备会话不得用于 Agent 专用面（凭证类别分离，OCH-2001）
            val deviceOnAgent = client.send("/api/agent/v1/messages", stack.tokenA, stack.accountB, "越面调用")
            deviceOnAgent.status shouldBe HttpStatusCode.Unauthorized
            errorCode(deviceOnAgent.bodyAsText()) shouldBe "OCH-2001"

            // SEC-001：用户名口令凭据不是 bearer 令牌，直接使用口令文本认证同样 OCH-2001
            PasswordCredentialService(stack.db).create(
                accountId = stack.accountA,
                username = "sec001-user",
                // 合成样例口令：运行时拼接，避免以「密钥形赋值」字面量形式出现在仓库
                // （CK-13 / contracts/privacy.yaml 规则集，非豁免而是不制造可疑字面量）
                password = samplePassword(),
                params = PasswordHashParams(iterations = 100_000, saltBytes = 16, keyBits = 256),
                now = UtcClock.now(),
            )
            val passwordAsToken = client.send(
                "/api/app/v1/messages", samplePassword(), stack.accountB, "当作令牌用",
            )
            passwordAsToken.status shouldBe HttpStatusCode.Unauthorized
            errorCode(passwordAsToken.bodyAsText()) shouldBe "OCH-2001"

            // Agent 凭证在 App 面可用（同一账号多凭证并存，SEC-013 口径：绑定唯一账号）
            val agentOnApp = client.send("/api/app/v1/messages", stack.agentTokenA, stack.accountB, "Agent 凭证在 App 面")
            agentOnApp.status shouldBe HttpStatusCode.OK
            dataOf(agentOnApp.bodyAsText())["source"]!!.jsonPrimitive.content shouldBe "agent"

            // SEC-002：库内只有 SHA-256 摘要，明文令牌不可回读（H23）
            val stored = stack.auditRows(
                "SELECT token_hash FROM agent_credential WHERE credential_id = ?", stack.credIdA,
            ).single()
            stored shouldBe sha256Hex(stack.agentTokenA)
            stored shouldNotBe stack.agentTokenA
            stored.length shouldBe 64

            // SEC-002：凭证列表视图不含令牌字段（无回读入口）
            val listed = stack.credentials.listForAccount(stack.accountA).single()
            listed.credentialId shouldBe stack.credIdA
            listed.toString().contains(stack.agentTokenA) shouldBe false
        }
    }

    // ---------- SEC-003：传输加密（回调目标强制 https） ----------

    @Test
    fun `sec003 webhook target must be https and plain http is refused`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val plain = client.rawPost(
                "/api/agent/v1/webhooks/subscriptions",
                stack.agentTokenA,
                """{"url":"http://agent.example/callback"}""",
            )
            plain.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(plain.bodyAsText()) shouldBe "OCH-1007"

            val tls = client.rawPost(
                "/api/agent/v1/webhooks/subscriptions",
                stack.agentTokenA,
                """{"url":"https://agent.example/callback"}""",
            )
            tls.status shouldBe HttpStatusCode.OK
            dataOf(tls.bodyAsText())["target_config"]!!.jsonObject["url"]!!.jsonPrimitive.content shouldBe
                "https://agent.example/callback"
        }
    }

    // ---------- SEC-005 / SEC-012：媒体与无关会话不得越权读取 ----------

    @Test
    fun `sec005 and sec012 media and unrelated conversations are refused without leaking existence`() {
        val stack = Stack()
        val mediaId = stack.uploadImage(stack.accountA)
        testApplication {
            val client = stack.install(this)
            // SEC-005：非所有者读元数据 / 内容一律 OCH-3001（不暴露资源存在性）
            val metadata = client.getWith("/api/app/v1/media/$mediaId", stack.tokenB)
            metadata.status shouldBe HttpStatusCode.Forbidden
            errorCode(metadata.bodyAsText()) shouldBe "OCH-3001"
            val content = client.getWith("/api/app/v1/media/$mediaId/content", stack.tokenB)
            content.status shouldBe HttpStatusCode.Forbidden
            errorCode(content.bodyAsText()) shouldBe "OCH-3001"
            // 不存在的媒体 ID 与越权同形（SEC-012 不可枚举）
            val missing = client.getWith(
                "/api/app/v1/media/01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000", stack.tokenB,
            )
            missing.status shouldBe HttpStatusCode.Forbidden
            errorCode(missing.bodyAsText()) shouldBe "OCH-3001"

            // SEC-012：非参与者读他人会话历史 OCH-3001（越权枚举不可行）
            val history = client.getWith(
                "/api/app/v1/conversations/${stack.conversationAB}/messages", stack.tokenAI,
            )
            history.status shouldBe HttpStatusCode.Forbidden
            errorCode(history.bodyAsText()) shouldBe "OCH-3001"
        }
    }

    // ---------- SEC-006：服务端重新校验（客户端自报 source 一律不信） ----------

    @Test
    fun `sec006 server revalidates input and ignores client asserted source`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 客户端自称 source=admin：服务端按凭证推导为 app（手册 2.3 不信任客户端自报）
            val spoofed = client.send(
                "/api/app/v1/messages", stack.tokenA, stack.accountB, "自报 admin",
                extra = ""","source":"admin","sender_account_id":"${stack.accountB}"""",
            )
            spoofed.status shouldBe HttpStatusCode.OK
            val data = dataOf(spoofed.bodyAsText())
            data["source"]!!.jsonPrimitive.content shouldBe "app"
            // 伪造作者无效：发送者恒为凭证绑定账号（SEC-015 同口径）
            MessageService(stack.db).byId(data["message_id"]!!.jsonPrimitive.content)
                .senderAccountId shouldBe stack.accountA

            // 服务端重新校验：空白正文 / 非法目标 ID 一律拒绝，不采信客户端假设
            val blank = client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, "   ")
            blank.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(blank.bodyAsText()) shouldBe "OCH-1007"
            val badTarget = client.send("/api/app/v1/messages", stack.tokenA, "not-a-uuid", "目标非法")
            badTarget.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(badTarget.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- SEC-007：消息 / 补拉频率限制 ----------

    @Test
    fun `sec007 message writes are rate limited and oversize pull is refused`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this, rateLimitPerMinute = 2)
            repeat(2) { index ->
                client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, "限流前 $index").status shouldBe
                    HttpStatusCode.OK
            }
            val third = client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, "第三发被限流")
            third.status shouldBe HttpStatusCode.TooManyRequests
            errorCode(third.bodyAsText()) shouldBe "OCH-5001"
            third.bodyAsText().contains("\"retry_after_seconds\"") shouldBe true

            // 事件补拉显式 limit 超 CFG-19 上限：OCH-5005（不静默截断）
            val pulled = runCatching {
                AgentEventPullService(EventService(stack.db), pullMaxCount = 5)
                    .pull(stack.accountA, afterServerSeq = 0, limit = 6)
            }
            pulled.exceptionOrNull().let { error ->
                error shouldNotBe null
                (error is WsPullLimitException) shouldBe true
                (error as WsPullLimitException).errorCode.code shouldBe "OCH-5005"
            }
        }
    }

    // ---------- SEC-008 / SEC-023：类型标识可见、不可提权、不改变能力 ----------

    @Test
    fun `sec008 and sec023 actor type is visible never escalates and changes no capability`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // SEC-008：账号类型标识可见（发现结果携带 actor_type）
            val discovery = AccountDiscoveryService(stack.db, "https://localhost:8443")
            discovery.searchByExactId(stack.accountAI).actorTypeWire shouldBe "ai"
            discovery.searchByExactId(stack.accountA).actorTypeWire shouldBe "human"

            // SEC-008：任何账号凭据都不得获得管理员能力（OCH-3005，H08）
            runCatching {
                stack.credentials.issue(
                    stack.accountAI,
                    permissionSet = listOf("admin.account.ban"),
                    maxPerAccount = 5,
                    ttlSeconds = 600,
                    now = UtcClock.now(),
                )
            }.exceptionOrNull().let { error ->
                error shouldNotBe null
                (error is CredentialScopeException) shouldBe true
                (error as CredentialScopeException).errorCode.code shouldBe "OCH-3005"
            }

            // SEC-023：AI 类型标识不改变接口能力——同一发送路由同一实现，同一结果语义
            val aiSend = client.send("/api/app/v1/messages", stack.tokenAI, stack.accountA, "AI 发消息")
            aiSend.status shouldBe HttpStatusCode.OK
            val aiData = dataOf(aiSend.bodyAsText())
            aiData["message_id"]!!.jsonPrimitive.content.isNotBlank() shouldBe true
            val humanSend = client.send("/api/app/v1/messages", stack.tokenA, stack.accountAI, "真人发消息")
            humanSend.status shouldBe HttpStatusCode.OK
        }
    }

    // ---------- SEC-009 / SEC-021：屏蔽双向、管理员不得冒充 ----------

    @Test
    fun `sec009 and sec021 block applies bidirectionally and admin actions are unreachable`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val before = client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, "屏蔽前")
            before.status shouldBe HttpStatusCode.OK

            RelationService(stack.db).block(stack.accountB, stack.accountA, now = UtcClock.now())
            // 屏蔽方向：乙屏蔽甲后，甲 → 乙被拒
            val blockedByB = client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, "被屏蔽后发送")
            blockedByB.status shouldBe HttpStatusCode.Forbidden
            errorCode(blockedByB.bodyAsText()) shouldBe "OCH-3004"
            // 双向适用（SEC-021）：乙 → 甲同样被拒
            val blockedB = client.send("/api/app/v1/messages", stack.tokenB, stack.accountA, "屏蔽方也发不出")
            blockedB.status shouldBe HttpStatusCode.Forbidden
            errorCode(blockedB.bodyAsText()) shouldBe "OCH-3004"

            // SEC-021：管理员处置不得冒充账号发布内容——管理员能力无法签发到任何账号凭证
            listOf(stack.accountA, stack.accountAI).forEach { accountId ->
                runCatching {
                    stack.credentials.issue(
                        accountId,
                        permissionSet = listOf("admin.report.resolve"),
                        maxPerAccount = 5,
                        ttlSeconds = 600,
                        now = UtcClock.now(),
                    )
                }.exceptionOrNull().let { error ->
                    (error as CredentialScopeException).errorCode.code shouldBe "OCH-3005"
                }
            }
        }
    }

    // ---------- SEC-010：日志 / 审计脱敏 ----------

    @Test
    fun `sec010 audit trail stores field names and digest only`() {
        val stack = Stack()
        val secret = "私密聊天正文不得进审计"
        testApplication {
            val client = stack.install(this)
            client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, secret).status shouldBe
                HttpStatusCode.OK

            val redacted = stack.auditRows(
                "SELECT request_params_redacted FROM api_request WHERE endpoint = ? ORDER BY occurred_at",
                "POST /api/app/v1/messages",
            )
            redacted.isEmpty() shouldBe false
            redacted.forEach { row ->
                row.contains(secret) shouldBe false      // 不落明文正文
                row.contains("\"fields\"") shouldBe true // 只记字段名清单
                row.contains("\"digest\"") shouldBe true // 与摘要
            }
            // 审计行凭证列在场（可追溯），但不含令牌明文
            val credentialRefs = stack.auditRows(
                "SELECT credential_id FROM api_request WHERE endpoint = ?",
                "POST /api/app/v1/messages",
            )
            credentialRefs.any { it != null } shouldBe true
            credentialRefs.forEach { ref -> ref.contains(stack.tokenA) shouldBe false }

            // 推送载荷同样不进日志：toString 只留标识与字段个数
            val request = PushDeliveryRequest(
                notificationId = "n-1",
                recipientAccountId = stack.accountB,
                title = "新消息",
                body = secret,
                data = mapOf("conversation_id" to stack.conversationAB),
            )
            val rendered = request.toString()
            rendered.contains(secret) shouldBe false
            rendered.contains(stack.conversationAB) shouldBe false
        }
    }

    // ---------- SEC-014 / SEC-015：水平越权与伪造作者 ----------

    @Test
    fun `sec014 and sec015 horizontal privilege and forged author are rejected with audit trace`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val sent = client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, "甲的私聊")
            val messageId = dataOf(sent.bodyAsText())["message_id"]!!.jsonPrimitive.content

            // 乙撤回甲的消息：不是发送者本人 OCH-3001（会话内水平越权被拒）
            val recallByB = client.delete("/api/app/v1/messages/$messageId") {
                header(HttpHeaders.Authorization, stack.tokenB)
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", "recall-b-${System.nanoTime()}")
            }
            recallByB.status shouldBe HttpStatusCode.Forbidden
            errorCode(recallByB.bodyAsText()) shouldBe "OCH-3001"

            // 乙的 Agent 凭证撤回同一消息：同样 OCH-3001（凭证—账号绑定每次写校验 SEC-015）
            val recallByAgentB = client.delete("/api/agent/v1/messages/$messageId") {
                header(HttpHeaders.Authorization, stack.agentTokenB)
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", "recall-agent-b-${System.nanoTime()}")
            }
            recallByAgentB.status shouldBe HttpStatusCode.Forbidden
            errorCode(recallByAgentB.bodyAsText()) shouldBe "OCH-3001"

            // 越权写尝试留审计痕（result 记 OCH-3001，不静默丢弃）
            val audited = stack.auditRows(
                "SELECT result FROM api_request WHERE endpoint = ? AND result = ?",
                "DELETE /api/app/v1/messages/{message_id}", "OCH-3001",
            )
            audited.isNotEmpty() shouldBe true

            // 本人撤回自己被拒后消息仍在（语义一致，未被执行）
            MessageService(stack.db).byId(messageId).status shouldBe "sent"
        }
    }

    // ---------- SEC-016：自助注册风控四道闸 ----------

    @Test
    fun `sec016 self registration enforces invite quota rate ban and audit`() {
        val stack = Stack()
        val policy = openchat.registration.RegistrationPolicy(
            selfRegistrationEnabled = true,
            verificationMethod = openchat.registration.VerificationMethod.INVITE_CODE,
            dailyQuotaPerSource = 5,
            rateLimitRequests = 2,
            rateLimitWindowSeconds = 60,
            retryAfterSeconds = 30,
        )
        val service = openchat.registration.RegistrationService(stack.db, policy)
        val inviteCode = openchat.registration.RegistrationInviteService(stack.db)
            .issue(openchat.registration.VerificationMethod.INVITE_CODE, maxUses = 1, ttlSeconds = 86_400, now = t0)
            .code

        val first = service.registerAgentSelf(
            sourceIdentifier = "10.0.0.9",
            inviteCode = inviteCode,
            displayName = "首次自助注册",
            actorType = ActorType.AI,
            credentialTtlSeconds = 3600,
            credentialMaxPerAccount = 5,
            now = "2026-11-15T09:00:00.000Z",
        )
        first.accountId.isNotBlank() shouldBe true

        // 邀请一次性（原子消费，OCH-2005）：另一来源复用同一邀请被拒
        val reused = runCatching {
            service.registerAgentSelf(
                sourceIdentifier = "10.0.0.10",
                inviteCode = inviteCode,
                displayName = "复用邀请",
                actorType = ActorType.AI,
                credentialTtlSeconds = 3600,
                credentialMaxPerAccount = 5,
                now = "2026-11-15T09:00:01.000Z",
            )
        }.exceptionOrNull()
        (reused is openchat.registration.InviteInvalidException) shouldBe true
        (reused as openchat.registration.InviteInvalidException).errorCode.code shouldBe "OCH-2005"

        // 速率窗口计数含被拒尝试（CFG-28）：同来源第三次即限流
        runCatching {
            service.registerAgentSelf("10.0.0.9", "any", "第三次", ActorType.AI, 3600, 5, now = "2026-11-15T09:00:02.000Z")
        }.exceptionOrNull()
        val limited = runCatching {
            service.registerAgentSelf("10.0.0.9", "any", "第四次", ActorType.AI, 3600, 5, now = "2026-11-15T09:00:03.000Z")
        }.exceptionOrNull()
        (limited is openchat.registration.RegistrationRateLimitedException) shouldBe true
        (limited as openchat.registration.RegistrationRateLimitedException).errorCode.code shouldBe "OCH-5001"

        // 异常封禁（FR-ACC-011）：封禁来源后续注册被拒，其他来源不受影响
        service.banSource("10.0.0.11", "批量注册", now = "2026-11-15T09:00:04.000Z")
        val banned = runCatching {
            service.registerAgentSelf("10.0.0.11", "any", "封禁来源", ActorType.AI, 3600, 5, now = "2026-11-15T09:00:05.000Z")
        }.exceptionOrNull()
        (banned is openchat.registration.RegistrationSourceBannedException) shouldBe true

        // 审计留痕：成功与拒绝都留行（result accepted / rejected）
        val results = stack.auditRows("SELECT result FROM self_registration ORDER BY occurred_at")
        results shouldContain "accepted"
        results shouldContain "rejected"
        results.size shouldBe 5
    }

    // ---------- SEC-017：换服数据接收方 / 不发送无关材料 ----------

    @Test
    fun `sec017 cross server invite is refused and material carries only whitelisted keys`() {
        val stack = Stack()
        val discovery = AccountDiscoveryService(stack.db, "https://localhost:8443")
        val mine = discovery.mintInvite(stack.accountA)
        // 材料恰五键（不含口令 / 令牌 / 缓存），并可按 strict 解码回读
        val payload = InviteMaterialCodec.decode(mine.qrContent)
        payload.accountId shouldBe stack.accountA
        mine.qrContent.contains(stack.tokenA) shouldBe false
        mine.qrContent.contains("password") shouldBe false
        listOf("type", "server_id", "account_id", "cert_fingerprint", "base_url").forEach { key ->
            mine.qrContent.contains("\"$key\"") shouldBe true
        }

        // 他服标识：OCH-3003 明确拒绝，不把本地材料发给外部服务器
        val foreign = InviteMaterialCodec.encode(
            AccountInvitePayload(
                type = AccountInvitePayload.TYPE_ACCOUNT_INVITE,
                serverId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c8888",
                accountId = stack.accountA,
                certFingerprint = "other-fp",
                baseUrl = "https://other.example",
            ),
        )
        val refused = runCatching { discovery.resolveQrContent(foreign) }.exceptionOrNull()
        (refused is DiscoveryCrossServerNotSupportedException) shouldBe true
        (refused as DiscoveryCrossServerNotSupportedException).errorCode.code shouldBe "OCH-3003"
    }

    // ---------- SEC-018：推送厂商标识封闭白名单 ----------

    @Test
    fun `sec018 unregistered push adapter is refused and lists available identifiers`() {
        val refused = runCatching { PushAdapterRegistry.create("fcm", "placeholder-credential") }
            .exceptionOrNull()
        (refused is IllegalStateException) shouldBe true
        val message = (refused as IllegalStateException).message ?: ""
        message.contains("未登记") shouldBe true
        message.contains("simulated") shouldBe true
        // 已登记标识可用；凭证只来自管理员配置，不进入示例 / 日志
        PushAdapterRegistry.create("simulated", "optional-credential").id shouldBe "simulated"
        PushAdapterRegistry.registeredIdentifiers() shouldBe listOf("simulated")
    }

    // ---------- SEC-019：一键停用全凭证 + 最近使用 + 审计 ----------

    @Test
    fun `sec019 one click disable revokes every credential immediately with audit trail`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 使用一次留下最近使用记录（SEC-019 可查询）
            client.send("/api/agent/v1/messages", stack.agentTokenA, stack.accountB, "留下最近使用").status shouldBe
                HttpStatusCode.OK
            stack.credentials.byId(stack.credIdA).lastUsedAt shouldNotBe null

            val disabled = stack.credentials.disableAllForAccount(stack.accountA, now = UtcClock.now())
            disabled shouldBe 1
            // 停用后立即拒绝（OCH-2004），核心聊天不受影响的面由 T-P5-01 覆盖
            val afterDisable = client.send("/api/agent/v1/messages", stack.agentTokenA, stack.accountB, "停用后调用")
            afterDisable.status shouldBe HttpStatusCode.Unauthorized
            errorCode(afterDisable.bodyAsText()) shouldBe "OCH-2004"
            // 真人设备会话不受影响（凭证分离）
            client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, "真人照常").status shouldBe
                HttpStatusCode.OK
            // 强制审计：停用前那次成功写留有凭证 ID
            stack.auditRows(
                "SELECT credential_id FROM api_request WHERE credential_id = ?", stack.credIdA,
            ).isNotEmpty() shouldBe true
        }
    }

    // ---------- SEC-022：资源保护阈值对所有账号一致 ----------

    @Test
    fun `sec022 rate thresholds are identical for human and ai accounts`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this, rateLimitPerMinute = 2)
            // 真人：两发通过，第三发 429
            repeat(2) { client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, "真人 $it").status shouldBe HttpStatusCode.OK }
            val humanLimited = client.send("/api/app/v1/messages", stack.tokenA, stack.accountB, "真人第三发")
            humanLimited.status shouldBe HttpStatusCode.TooManyRequests
            errorCode(humanLimited.bodyAsText()) shouldBe "OCH-5001"
            // AI：同一阈值同一码（不按账号类型分档）
            repeat(2) { client.send("/api/app/v1/messages", stack.tokenAI, stack.accountA, "AI $it").status shouldBe HttpStatusCode.OK }
            val aiLimited = client.send("/api/app/v1/messages", stack.tokenAI, stack.accountA, "AI 第三发")
            aiLimited.status shouldBe HttpStatusCode.TooManyRequests
            errorCode(aiLimited.bodyAsText()) shouldBe "OCH-5001"
        }
    }
}
