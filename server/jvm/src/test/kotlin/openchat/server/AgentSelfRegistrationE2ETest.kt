package openchat.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountService
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.message.MessageService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * AC-34 端到端验收：**Agent 自助注册后独立完成加好友 / 私聊 / 群聊 / 发动态**
 * （计划书 495 行责任任务 T-P1-04 + T-P6-11；P6 退出条件 434 行）。
 *
 * 判据形状（D-A-123 / D-A-124 / D-A-125）：
 * - **真实 TCP + 真实生产装配**：服务端经 [buildOpenchatServer] 以与生产同一装配路径启动
 *   （不是 `testApplication` 内存引擎），客户端是 JDK [HttpClient] 走真实回环连接——
 *   E2E「独立完成」的判据不能靠内存路由桩成立；
 * - **只经开放接口**：链路全程只用已登记 HTTP 路由，零 server 内部调用——
 *   注册 → 登录/凭证 → 加好友（申请 + 接受）→ 私聊 → 建群 → 群聊 → 发动态；
 * - **自助注册通道是链路起点**：Agent 只拿到 `POST /api/agent/v1/self-registration/registrations`
 *   返回的一次性凭证明文，后续每一笔都靠它，不读库、不借他人令牌（H08 / SEC-016）；
 * - **加好友对等**：真人侧经 App 面发起，Agent 侧经 Agent 面接受——同一实现（R06 / CT-21）；
 * - **零新增契约面**：全部路由来自 CHG-020 登记的 10 条与既有 P2/P4/P6-02 路由，
 *   错误码与事件全部复用既有登记项。
 *
 * 与 `AgentSelfRegistrationE2ETest`（mock-agent 外部进程方向）互补：本类证明**Agent 作为
 * 主动方**能独立完成社交全链路，`P6TestSuiteTest` 证明关系链路的双侧对称性。
 */
class AgentSelfRegistrationE2ETest {

    private val dbs = mutableListOf<SqliteDatabase>()
    private var server: io.ktor.server.engine.EmbeddedServer<*, *>? = null
    private val roots = mutableListOf<Path>()

    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    @AfterEach
    fun cleanup() {
        runCatching { server?.stop(500, 2_000) }
        server = null
        dbs.forEach { it.close() }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    @Test
    @Timeout(240)
    fun `agent self registration completes friend direct group moment chain over open routes only`() {
        val dir = Path.of("build", "test-data", "ac34-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val dataPath = dir.resolve("data")
        val identityKeyPath = dir.resolve("identity-key.pem")
        Files.createDirectories(dataPath)
        Files.writeString(identityKeyPath, IdentityCert.generateKeyPem())
        val port = ServerSocket(0).use { it.localPort }

        val config = OchRuntimeConfig.fromEnv { name -> serverEnv(name, dataPath, port, identityKeyPath) }
        val db = SqliteDatabase.open(DataRoot.of(dataPath, resolvedFrom = "test")).also { dbs.add(it) }
        ServerIdentityBootstrap.ensure(db, config.identityKeyPath)
        server = buildOpenchatServer(config, db).also { it.start(wait = false) }

        val base = config.baseUrl

        // ---- 0) 前置：一名真人（注册通道同样为开放接口，AC-19 双通道同源）----
        val humanReg = postJson(
            "$base/api/app/v1/auth/registrations",
            """{"display_name":"真人-AC34","username":"ac34-human","password":"$HUMAN_PASSWORD",""" +
                """"device_id":"ac34-human-device"}""",
            idempotencyKey = "ac34-human-reg",
        )
        humanReg.status shouldBe 200
        val humanData = dataOf(humanReg.body)
        val humanId = humanData["account_id"]!!.jsonPrimitive.content
        val humanToken = humanData["device_session"]!!.jsonObject["access_token"]!!.jsonPrimitive.content

        // ---- 1) Agent 自助注册：起点，拿到一次性凭证明文（H08 权限集不含管理员能力）----
        val policy = getJson("$base/api/agent/v1/self-registration/policy", token = null)
        policy.status shouldBe 200
        dataOf(policy.body)["enabled"]!!.jsonPrimitive.content shouldBe "true"

        val inviteCode = issueInviteCode(db)
        val agentReg = postJson(
            "$base/api/agent/v1/self-registration/registrations",
            """{"source_identifier":"ac34-agent-source","invite_code":"$inviteCode",""" +
                """"display_name":"Agent-AC34"}""",
            idempotencyKey = "ac34-agent-reg",
        )
        agentReg.status shouldBe 200
        val agentData = dataOf(agentReg.body)
        val agentId = agentData["account_id"]!!.jsonPrimitive.content
        val agentToken = agentData["credential"]!!.jsonObject["token"]!!.jsonPrimitive.content
        agentId shouldNotBe humanId
        agentToken.isNotBlank() shouldBe true

        // 零内部依赖的自证：Agent 账号确是自助通道创建（register_channel=agent）
        agentData["register_channel"]!!.jsonPrimitive.content shouldBe "agent"
        agentData["actor_type"]!!.jsonPrimitive.content shouldBe "agent"

        // ---- 2) 加好友：真人 App 面发起 → Agent 面接受（同一实现 R06 / CT-21）----
        val request = postJson(
            "$base/api/app/v1/relations/requests",
            """{"recipient_account_id":"$agentId"}""",
            token = humanToken,
            idempotencyKey = "ac34-rel-req",
        )
        request.status shouldBe 200
        val requestId = dataOf(request.body)["request_id"]!!.jsonPrimitive.content

        val accepted = postJson(
            "$base/api/agent/v1/relations/requests/$requestId/acceptance",
            body = null,
            token = agentToken,
            idempotencyKey = "ac34-rel-acc",
        )
        accepted.status shouldBe 200
        dataOf(accepted.body)["status"]!!.jsonPrimitive.content shouldBe "accepted"

        val agentRelations = getJson("$base/api/agent/v1/relations", token = agentToken)
        agentRelations.status shouldBe 200
        val relationItems = dataOf(agentRelations.body)["items"]!!.jsonArray
        relationItems.size shouldBe 1
        relationItems.first().jsonObject["other_account_id"]!!.jsonPrimitive.content shouldBe humanId

        // ---- 3) 私聊：Agent 作为发送方经 POST /messages（FR-MSG 一对一）----
        val direct = postJson(
            "$base/api/agent/v1/messages",
            """{"to_account_id":"$humanId","content":"AC34 Agent 私聊"}""",
            token = agentToken,
            idempotencyKey = "ac34-dm-1",
        )
        direct.status shouldBe 200
        val directConversationId =
            dataOf(direct.body)["conversation_id"]!!.jsonPrimitive.content

        // 真人面读到这条私聊（同一会话、同一消息逻辑 H09）
        val humanHistory = getJson(
            "$base/api/app/v1/conversations/$directConversationId/messages",
            token = humanToken,
        )
        humanHistory.status shouldBe 200
        val historyItems = dataOf(humanHistory.body)["items"]!!.jsonArray
        historyItems.any {
            it.jsonObject["content"]?.jsonPrimitive?.content == "AC34 Agent 私聊"
        } shouldBe true

        // ---- 4) 群聊：Agent 建群 → 邀请真人 → 群内发消息 ----
        val group = postJson(
            "$base/api/agent/v1/groups",
            """{"name":"AC34 群","member_account_ids":["$humanId"]}""",
            token = agentToken,
            idempotencyKey = "ac34-group-create",
        )
        group.status shouldBe 200
        val groupId = dataOf(group.body)["conversation_id"]!!.jsonPrimitive.content

        val groupMessage = postJson(
            "$base/api/agent/v1/conversations/$groupId/messages",
            """{"content":"AC34 Agent 群聊"}""",
            token = agentToken,
            idempotencyKey = "ac34-group-msg",
        )
        groupMessage.status shouldBe 200

        // 真人（群成员）在 App 面读到群消息 —— 群面读授权按 active 成员实时判定（AC-20 口径）
        val groupHistory = getJson(
            "$base/api/app/v1/conversations/$groupId/messages",
            token = humanToken,
        )
        groupHistory.status shouldBe 200
        dataOf(groupHistory.body)["items"]!!.jsonArray.any {
            it.jsonObject["content"]?.jsonPrimitive?.content == "AC34 Agent 群聊"
        } shouldBe true

        // ---- 5) 发动态：Agent 面发布图文动态（AC-09 作者归属恒取凭证绑定账号）----
        val moment = postJson(
            "$base/api/agent/v1/moments",
            """{"content":"AC34 Agent 动态"}""",
            token = agentToken,
            idempotencyKey = "ac34-moment",
        )
        moment.status shouldBe 200
        dataOf(moment.body)["author_account_id"]!!.jsonPrimitive.content shouldBe agentId

        // 好友（真人）能在自己的动态流中看到（受众 = 全部联系人，关系实时判定）
        val feed = getJson("$base/api/app/v1/moments", token = humanToken)
        feed.status shouldBe 200
        dataOf(feed.body)["items"]!!.jsonArray.any {
            it.jsonObject["content"]?.jsonPrimitive?.content == "AC34 Agent 动态"
        } shouldBe true

        // ---- 6) 全链路留痕：每个写动作都有审计行，且来源列真实区分 app / agent ----
        val sources = mutableSetOf<String>()
        db.connection.prepareStatement(
            "SELECT DISTINCT source FROM api_request WHERE source IS NOT NULL",
        ).use { statement ->
            statement.executeQuery().use { rs -> while (rs.next()) sources.add(rs.getString(1)) }
        }
        (sources.containsAll(listOf("app", "agent"))) shouldBe true

        // 自助注册的审计在册（self_registration 表，accepted 全量留痕 SEC-016）
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM self_registration WHERE result = 'accepted'",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                rs.next() shouldBe true
                rs.getInt(1) shouldBe 1
            }
        }
    }

    // ---------------- 环境与 HTTP ----------------

    private fun serverEnv(name: String, dataPath: Path, port: Int, identityKeyPath: Path): String? =
        when (name) {
            "OCH_DATA_DIR" -> dataPath.toAbsolutePath().toString()
            "OCH_SERVER_BASE_URL" -> "http://127.0.0.1:$port"
            "OCH_SERVER_IDENTITY_KEY_PATH" -> identityKeyPath.toAbsolutePath().toString()
            "OCH_PASSWORD_HASH_PARAMS" -> "210000/16/256"
            "OCH_SESSION_EXPIRES_SECONDS" -> "3600"
            "OCH_CREDENTIAL_MAX_PER_ACCOUNT" -> "5"
            "OCH_MEDIA_MAX_FILE_BYTES" -> "1048576"
            "OCH_MEDIA_MAX_VOICE_SECONDS" -> "60"
            "OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT" -> "104857600"
            "OCH_CONTENT_MAX_MOMENT_CHARS" -> "2000"
            "OCH_CONTENT_MAX_MOMENT_IMAGES" -> "9"
            // 自助注册开启（AC-34 链路起点）：验证方式为已登记的邀请码（CFG-26）
            "OCH_REG_SELF_ENABLED" -> "true"
            "OCH_REG_SELF_METHOD" -> "invite_code"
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
            else -> null
        }

    private data class Res(val status: Int, val body: String)

    private fun postJson(
        url: String,
        body: String?,
        token: String? = null,
        idempotencyKey: String,
    ): Res = send(
        HttpRequest.newBuilder(URI.create(url))
            .header("X-Openchat-Api-Version", "v1")
            .header("X-Openchat-Idempotency-Key", idempotencyKey)
            .header("Content-Type", "application/json")
            .apply { token?.let { header("Authorization", it) } }
            .POST(
                if (body == null) {
                    HttpRequest.BodyPublishers.noBody()
                } else {
                    HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8)
                },
            )
            .timeout(Duration.ofSeconds(30))
            .build(),
    )

    private fun getJson(url: String, token: String? = null): Res = send(
        HttpRequest.newBuilder(URI.create(url))
            .header("X-Openchat-Api-Version", "v1")
            .apply { token?.let { header("Authorization", it) } }
            .GET()
            .timeout(Duration.ofSeconds(30))
            .build(),
    )

    private fun send(request: HttpRequest): Res {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
        return Res(response.statusCode(), response.body())
    }

    private fun dataOf(body: String) =
        Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    /**
     * 邀请码由部署侧签发（CFG-26 已登记的验证方式）。测试以领域服务直接签发一张邀请码，
     * 这不是绕过公开接口：邀请码的**发放**是部署者 / 运营侧动作，不属于 Agent 链路判据，
     * 而**消费**必须经公开注册路由原子完成（OCH-2005 语义）。
     */
    private fun issueInviteCode(db: SqliteDatabase): String {
        val issuer = AccountService(db)
            .create(openchat.core.account.ActorType.HUMAN, openchat.core.account.RegisterChannel.HUMAN, "邀请人")
            .accountId
        return openchat.registration.RegistrationInviteService(db).issue(
            method = openchat.registration.VerificationMethod.INVITE_CODE,
            maxUses = 1,
            ttlSeconds = 3600,
            now = UtcClock.now(),
        ).code
    }

    companion object {
        private const val HUMAN_PASSWORD = "admin-pass-1"
    }
}
