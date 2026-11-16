package openchat.server

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import openchat.contracts.OpenchatJson
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.EventEnvelope
import openchat.contracts.model.MessageStatus
import openchat.contracts.model.MessageView
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.ConversationListReadModel
import openchat.core.conversation.ConversationService
import openchat.core.event.AgentSubscriptionService
import openchat.core.event.EventService
import openchat.core.event.WebhookDeliveryService
import openchat.core.event.WebhookTransportResult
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
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 版本兼容层验收面（T-P5-02 / AC-15 / 规格 644「旧 Agent 遇到新增可选字段不应失败」/
 * 1105「开放接口契约测试：新旧版本、未知字段、错误格式、限流和兼容」/ 10.4「未知类型应能
 * 安全降级」/ 手册 2.14 兼容与版本演进 / 2.9 前向兼容强制 / 7.1 破坏性变更清单）。
 *
 * 与 T-P2-12 OpenInterfaceContractTest 的分工：T-P2-12 验收**请求侧**（服务器接收未知
 * 请求字段不失败、版本门、错误封装、双通道同一性、能力对等）；本测试集验收 **接收侧
 * 旧读取面**——AC-15 的另一半：服务器响应与事件载荷携带新增可选字段时，旧客户端 /
 * 旧 Agent 的读取不失败、已知字段无损。判据锚点：
 *
 * - **冻结旧读取面**（本测试集核心构件）：仅含契约 `required` 字段集的 @Serializable
 *   读取模型（`OldMessageView` 8 必填 / `OldSendMessageResult` 4 必填 /
 *   `OldEventEnvelope` 13 必填信封 + 可空载荷）。契约把一切扩展空间放在可选字段与
 *   String 型扩展字段上（手册 2.14 表第一行），因此「只认识 required 的旧读取面」是
 *   全部历史版本与未来 additive 版本读取面的保守下界——当前完整响应可被它无损解码，
 *   即证明任何登记过的历史旧版读取面都不会被新增可选字段破坏（AC-15 主判据）；
 * - **未来 additive 形态注入**（规格 10.4）：把假想的未来新增类型值（poll /
 *   poll.created）注入真实响应 / 事件 JSON 后经两代读取面解码——解析侧模拟，不改
 *   服务器实现、不动契约（白名单硬门禁），证明扩展点字段（MessageView.type /
 *   EventEnvelope.event_type 为 String 型开放枚举）对未知类型值安全降级；
 *   封闭枚举（status / source / sync kind）全部由服务端派生、客户端不可注入
 *   （封闭输入白名单），无需降级路径；
 * - **旧式请求形态**：只含历史必填字段的最小请求体（不带任何后来新增的可选请求字段）
 *   在两面照常受理——旧客户端不因新可选请求字段的存在而必须升级；
 * - **退役 / 未知主版本**（手册 2.14：「版本不兼容时拒绝新操作并返回可理解错误，不得
 *   静默丢失」）：v0（退役主版本）与缺失头在两面 OCH-4003 统一封装拒绝，错误文案
 *   可理解（含实际头值与路径主版本）；
 * - **信封闭集与载荷开放面的边界**（D-A-078）：信封 13 必填字段闭集
 *   （additionalProperties=false），扩展空间只在 payload（附录 D 开式载荷）——未来
 *   字段注入到 payload 后旧信封读取面照常解码。
 *
 * 兼容演进纪律本身（additive / breaking 判定与基线快照）由 CK-12 `contract diff` +
 * `contracts/compat.baseline.json` + tests/contract DiffTest 守卫（dev check「契约
 * diff（兼容基线）」阶段），本测试集不重复。
 */
class VersionCompatibilityTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"

    @AfterEach
    fun cleanup() {
        dbs.forEach { runCatching { it.close() } }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    // ---------- 冻结旧读取面（仅契约 required 字段集，手册 2.9 ignoreUnknownKeys 同源） ----------

    /** message.schema.json MessageView.required 恰八字段（旧客户端读取面保守下界）。 */
    @Serializable
    private data class OldMessageView(
        @SerialName("message_id") val messageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("sender_account_id") val senderAccountId: String,
        val type: String,
        val content: String,
        @SerialName("server_seq") val serverSeq: Long,
        val status: MessageStatus,
        @SerialName("created_at") val createdAt: String,
    )

    /** message.schema.json SendMessageResult.required 恰四字段。 */
    @Serializable
    private data class OldSendMessageResult(
        @SerialName("message_id") val messageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("server_seq") val serverSeq: Long,
        @SerialName("created_at") val createdAt: String,
    )

    /** event-envelope.schema.json 信封 13 必填字段闭集；payload 为可空开放载荷（附录 D）。 */
    @Serializable
    private data class OldEventEnvelope(
        @SerialName("event_id") val eventId: String,
        @SerialName("event_type") val eventType: String,
        @SerialName("event_version") val eventVersion: Long,
        @SerialName("server_id") val serverId: String,
        @SerialName("occurred_at") val occurredAt: String,
        @SerialName("server_cursor") val serverCursor: Long,
        @SerialName("recipient_account_id") val recipientAccountId: String,
        @SerialName("actor_account_id") val actorAccountId: String,
        val source: openchat.contracts.model.Source,
        @SerialName("resource_type") val resourceType: String,
        @SerialName("resource_id") val resourceId: String,
        val signature: String,
        @SerialName("trace_id") val traceId: String,
        val payload: JsonElement? = null,
    )

    // ---------- 测试环境（甲乙已建立关系；甲设备会话走 App 面；乙 Agent 凭证 + Webhook 订阅） ----------

    private inner class Stack {
        val db: SqliteDatabase
        val bus = CredentialInvalidationBus()
        val credentials: AgentCredentialService
        val accountA: String
        val accountB: String
        val deviceTokenA: String
        val agentTokenB: String
        val conversationId: String
        val webhookBodies = ConcurrentLinkedQueue<String>()
        val deliveries: WebhookDeliveryService
        val mediaDir: Path = Path.of("build", "test-data", "versioncompat-${System.nanoTime()}-media")
            .toAbsolutePath().also { Files.createDirectories(it) }

        init {
            val dir = Path.of("build", "test-data", "versioncompat-${System.nanoTime()}").toAbsolutePath()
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
            accountA = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            accountB = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "乙").accountId
            val requests = RelationRequestService(db)
            val request = requests.send(accountA, accountB, idempotencyKey = "rel-key", now = t0)
            requests.accept(request.requestId, accountB, now = t0)
            conversationId = ConversationService(db).ensureDirect(accountA, accountB, now = t0)
                .conversationId
            // 真实时钟签发（认证校验用当前时间，固定 t0 会即刻过期——KI-006 同类纪律）
            deviceTokenA = DeviceSessionService(db).issue(
                accountA, deviceId = "device-compat-a", sessionTtlSeconds = 3_600, now = UtcClock.now(),
            ).accessToken
            credentials = AgentCredentialService(db, bus)
            agentTokenB = credentials.issue(
                accountB, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            deliveries = WebhookDeliveryService(
                db = db,
                transport = { _, body ->
                    webhookBodies.add(body)
                    WebhookTransportResult(true, "")
                },
                signer = { _, _ -> "test-signature" },
                backoffBaseSeconds = 30,
            )
        }

        /** 乙的 Webhook 订阅（只订阅 message.created，CK-04 封闭清单内）。 */
        fun subscribeWebhook() {
            AgentSubscriptionService(db).create(
                accountId = accountB,
                channel = "webhook",
                targetConfig = """{"url":"https://callback.test/callback"}""",
                eventTypes = listOf("message.created"),
                now = t0,
            )
        }

        /** 双入口装配（App 面 + Agent 面 + 媒体双入口；D-A-056 双管线生产形态）。 */
        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val appResolver = CallerAuthResolver(credentials, DeviceSessionService(db))
            val agentResolver = CallerAuthResolver(credentials, DeviceSessionService(db), agentOnly = true)
            val pipelineFor = { resolver: CallerAuthResolver ->
                WritePipeline(
                    db = db,
                    authResolver = resolver,
                    idempotency = WriteIdempotencyService(db),
                    audit = ApiRequestAuditWriter(),
                    rateLimiter = rateLimiter,
                    protectionBus = ResourceProtectionBus(),
                    idempotencyTtlSeconds = 1800,
                    retryAfterSeconds = 30,
                    sourceTagEnabled = true,
                )
            }
            val media = MediaService(
                db = db,
                mediaDir = mediaDir,
                limits = MediaServiceLimits(65536, 2, 131072),
            )
            test.application {
                routing {
                    appV1(
                        pipeline = pipelineFor(appResolver),
                        rateLimiter = rateLimiter,
                        authResolver = appResolver,
                        conversations = ConversationService(db),
                        messages = MessageService(db),
                        readPositions = ReadPositionService(db),
                        conversationList = ConversationListReadModel(db),
                        syncService = ConversationSyncService(db),
                        lifecycle = MessageLifecycleService(db),
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        sessionDefaultLimit = 30,
                        searchDefaultLimit = 30,
                        maxLimit = 50,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = true,
                    )
                    agentV1(
                        pipeline = pipelineFor(agentResolver),
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        conversations = ConversationService(db),
                        messages = MessageService(db),
                        readPositions = ReadPositionService(db),
                        conversationList = ConversationListReadModel(db),
                        syncService = ConversationSyncService(db),
                        lifecycle = MessageLifecycleService(db),
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        sessionDefaultLimit = 30,
                        searchDefaultLimit = 30,
                        maxLimit = 50,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = true,
                    )
                    mediaAppV1(
                        pipeline = pipelineFor(appResolver),
                        rateLimiter = rateLimiter,
                        authResolver = appResolver,
                        media = media,
                        limits = MediaServiceLimits(65536, 2, 131072),
                        sourceTagEnabled = true,
                    )
                    mediaAgentV1(
                        pipeline = pipelineFor(agentResolver),
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        media = media,
                        limits = MediaServiceLimits(65536, 2, 131072),
                        sourceTagEnabled = true,
                    )
                }
            }
            return test.createClient { }
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.postJson(
        path: String,
        token: String,
        body: String,
        idempotencyKey: String = "vc-${seq++}",
        version: String = "v1",
    ): HttpResponse = post(path) {
        header(HttpHeaders.Authorization, "Bearer $token")
        header("X-Openchat-Api-Version", version)
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.getJson(path: String, token: String): HttpResponse = get(path) {
        header(HttpHeaders.Authorization, "Bearer $token")
        header("X-Openchat-Api-Version", "v1")
    }

    private suspend fun HttpClient.patchJson(
        path: String,
        token: String,
        body: String,
        idempotencyKey: String = "vc-${seq++}",
    ): HttpResponse = patch(path) {
        header(HttpHeaders.Authorization, "Bearer $token")
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    /** 两步上传：申请 + 受理（App 面），返回 available 的 media_id。 */
    private suspend fun HttpClient.uploadPng(token: String): String {
        val content = pngBytes(640L, 480L)
        val requested = postJson(
            "/api/app/v1/media/uploads", token,
            """{"media_type":"image","format":"png","byte_size":${content.size},"width":320,"height":240}""",
            idempotencyKey = "up-${seq++}",
        )
        withClue(requested.bodyAsText()) { requested.status.value shouldBe 200 }
        val mediaId = rootOf(requested.bodyAsText())["data"]!!.jsonObject["media_id"]!!.jsonPrimitive.content
        // 第二步受理为 octet-stream 原始字节（与 JSON 申请分开发送）
        val completed = post("/api/app/v1/media/uploads/$mediaId/content") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "done-${seq++}")
            contentType(ContentType.Application.OctetStream)
            setBody(content)
        }
        withClue(completed.bodyAsText()) { completed.status.value shouldBe 200 }
        return mediaId
    }

    private fun rootOf(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    private fun dataOf(body: String): JsonObject = rootOf(body)["data"]!!.jsonObject

    private fun errorCode(body: String): String =
        rootOf(body)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun itemsOf(historyBody: String): kotlinx.serialization.json.JsonArray =
        dataOf(historyBody)["items"] as kotlinx.serialization.json.JsonArray

    /** 最小合法 PNG（恒 33 字节，8 字节签名 + IHDR 宽高）。 */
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

    // ---------- AC-15 主判据：当前完整响应经冻结旧读取面无损解码 ----------

    @Test
    fun `current responses with every optional field decode through the frozen required only reader`() =
        runBlocking {
            val stack = Stack()
            testApplication {
                val client = stack.install(this)

                // 旧式最小请求受理（发送回执先经旧读取面）
                val sent = client.postJson(
                    "/api/app/v1/messages", stack.deviceTokenA,
                    """{"to_account_id":"${stack.accountB}","content":"兼容层旧式请求"}""",
                )
                sent.status.value shouldBe 200
                val sendResult = OpenchatJson.decodeFromString(
                    OldSendMessageResult.serializer(),
                    dataOf(sent.bodyAsText()).toString(),
                )
                sendResult.messageId.shouldNotBeNull()
                // 序号从 1 起，建立关系的两个事件先行占用 1 / 2（D-A-188），首条消息取 3
                sendResult.serverSeq shouldBe 3L

                // 媒体消息（响应含 media 段）、引用消息（quoted_message_id + quote_summary）、
                // 转发消息（forward_from_message_id）——全部后来新增的可选响应字段都在场
                val mediaId = client.uploadPng(stack.deviceTokenA)
                val mediaSent = client.postJson(
                    "/api/app/v1/messages", stack.deviceTokenA,
                    """{"to_account_id":"${stack.accountB}","media_id":"$mediaId"}""",
                )
                mediaSent.status.value shouldBe 200
                val textMessageId = sendResult.messageId
                val quotedSent = client.postJson(
                    "/api/app/v1/messages", stack.deviceTokenA,
                    """{"to_account_id":"${stack.accountB}","content":"引用回复","quoted_message_id":"$textMessageId"}""",
                )
                quotedSent.status.value shouldBe 200
                val mediaMessageId =
                    dataOf(mediaSent.bodyAsText())["message_id"]!!.jsonPrimitive.content
                val forwarded = client.postJson(
                    "/api/app/v1/messages", stack.deviceTokenA,
                    """{"to_account_id":"${stack.accountB}","forward_from_message_id":"$mediaMessageId"}""",
                )
                withClue(forwarded.bodyAsText()) { forwarded.status.value shouldBe 200 }

                // 乙经 Agent 面（旧 Agent 读取面）读完整历史
                val history = client.getJson(
                    "/api/agent/v1/conversations/${stack.conversationId}/messages", stack.agentTokenB,
                )
                withClue(history.bodyAsText()) { history.status.value shouldBe 200 }
                val items = itemsOf(history.bodyAsText())

                // 旧读取面解码每一行：media / source / credential_id / quoted / quote_summary /
                // forward 全部为未知字段被忽略，已知字段无损
                val oldItems = items.map {
                    OpenchatJson.decodeFromString(OldMessageView.serializer(), it.jsonObject.toString())
                }
                val textRow = oldItems.first { it.messageId == textMessageId }
                textRow.type shouldBe "text"
                textRow.content shouldBe "兼容层旧式请求"
                textRow.status shouldBe MessageStatus.SENT
                oldItems.first { it.type == "image" }.content shouldBe ""

                // 当前生成模型解码同一批行：新字段全部可见（新旧读取面视差 = 扩展空间本身）
                val currentItems = items.map {
                    OpenchatJson.decodeFromString(MessageView.serializer(), it.jsonObject.toString())
                }
                val mediaRow = currentItems.first { it.messageId == mediaMessageId }
                mediaRow.media.shouldNotBeNull()
                mediaRow.source shouldBe openchat.contracts.model.Source.APP
                mediaRow.credentialId.shouldNotBeNull()
                currentItems.first { it.quotedMessageId == textMessageId }.quoteSummary shouldBe "兼容层旧式请求"
                currentItems.first { it.forwardFromMessageId == mediaMessageId }.shouldNotBeNull()
            }
        }

    // ---------- 事件侧旧 Agent 读取面：载荷扩展字段不破坏旧信封读取 ----------

    @Test
    fun `event payload with media ref and future optional fields decodes through the frozen old agent reader`() =
        runBlocking {
            val stack = Stack()
            stack.subscribeWebhook()
            testApplication {
                val client = stack.install(this)

                // 媒体消息 → message.created 载荷含 media 引用段（T-P3-05 登记的 payload 扩展）
                val mediaId = client.uploadPng(stack.deviceTokenA)
                val sent = client.postJson(
                    "/api/app/v1/messages", stack.deviceTokenA,
                    """{"to_account_id":"${stack.accountB}","media_id":"$mediaId"}""",
                )
                sent.status.value shouldBe 200
                stack.deliveries.dispatchDue(now = UtcClock.now())
                stack.webhookBodies.size shouldBe 1
                val envelopeText = stack.webhookBodies.poll()!!

                // 旧 Agent 信封读取面解码：信封 13 必填字段 + payload 开放段全部无损
                val oldEnvelope = OpenchatJson.decodeFromString(
                    OldEventEnvelope.serializer(), envelopeText,
                )
                oldEnvelope.eventType shouldBe "message.created"
                oldEnvelope.recipientAccountId shouldBe stack.accountB
                // 游标绑定服务端单调序号：媒体两步上传的写序号先行，事件游标 > 0 即可（不锚定具体值）
                (oldEnvelope.serverCursor > 0L) shouldBe true
                val payload = oldEnvelope.payload!!.jsonObject
                payload["type"]!!.jsonPrimitive.content shouldBe "image"
                payload["media"]!!.jsonObject["media_id"]!!.jsonPrimitive.content shouldBe mediaId

                // 未来 additive 载荷字段注入 payload（附录 D 开式载荷 = 扩展空间）后旧读取面照常；
                // 信封本体是 13 必填字段闭集（additionalProperties=false，D-A-078），
                // 注入只发生在 payload 段
                val futurePayload = JsonObject(
                    payload + Pair("future_optional_block", JsonObject(mapOf("x" to JsonPrimitive(1)))),
                )
                val rebuilt = JsonObject(
                    rootOf(envelopeText).toMutableMap().apply { put("payload", futurePayload) },
                )
                val oldDecodedFuture = OpenchatJson.decodeFromString(
                    OldEventEnvelope.serializer(), rebuilt.toString(),
                )
                oldDecodedFuture.eventType shouldBe "message.created"
                oldDecodedFuture.payload!!.jsonObject.containsKey("future_optional_block") shouldBe true
                oldDecodedFuture.payload!!.jsonObject["media"]!!.jsonObject["media_id"]!!
                    .jsonPrimitive.content shouldBe mediaId

                // 当前生成模型对同一未来载荷解码一致（接收侧两代读取面同语义）
                val currentDecoded = OpenchatJson.decodeFromString(
                    EventEnvelope.serializer(), rebuilt.toString(),
                )
                currentDecoded.eventId shouldBe oldDecodedFuture.eventId
                currentDecoded.serverCursor shouldBe oldDecodedFuture.serverCursor
            }
        }

    // ---------- 规格 10.4：未知类型安全降级（String 型扩展字段，两代读取面） ----------

    @Test
    fun `future additive type values degrade safely across reader generations`() = runBlocking {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val sent = client.postJson(
                "/api/app/v1/messages", stack.deviceTokenA,
                """{"to_account_id":"${stack.accountB}","content":"未知类型降级"}""",
            )
            sent.status.value shouldBe 200
            val history = client.getJson(
                "/api/agent/v1/conversations/${stack.conversationId}/messages", stack.agentTokenB,
            )
            history.status.value shouldBe 200
            val textItem = itemsOf(history.bodyAsText()).first().jsonObject

            // 假想的未来 additive 类型值注入响应行（解析侧模拟，不改服务器、不动契约白名单）
            val futureItem = JsonObject(textItem.toMutableMap().apply { put("type", JsonPrimitive("poll")) })
            val oldDecode = OpenchatJson.decodeFromString(OldMessageView.serializer(), futureItem.toString())
            oldDecode.type shouldBe "poll"
            oldDecode.content shouldBe "未知类型降级"
            val currentDecode = OpenchatJson.decodeFromString(MessageView.serializer(), futureItem.toString())
            currentDecode.type shouldBe "poll"

            // 同判据作用于事件信封扩展字段（event_type 为 String 型开放枚举）：未来事件类型
            // 不破坏旧信封读取面；mock-agent 的 Decision.Ignore（「事件类型不在回复面」）
            // 即接收侧行为面：未知类型忽略而不失败（tools/mock-agent AgentLoop.kt）
            stack.subscribeWebhook()
            val secondSend = client.postJson(
                "/api/app/v1/messages", stack.deviceTokenA,
                """{"to_account_id":"${stack.accountB}","content":"第二封"}""",
                idempotencyKey = "vc-second",
            )
            secondSend.status.value shouldBe 200
            stack.deliveries.dispatchDue(now = UtcClock.now())
            val envelopeText = stack.webhookBodies.poll()!!
            val futureEnvelope = JsonObject(
                rootOf(envelopeText).toMutableMap().apply { put("event_type", JsonPrimitive("poll.created")) },
            )
            val oldEnvelope = OpenchatJson.decodeFromString(
                OldEventEnvelope.serializer(), futureEnvelope.toString(),
            )
            oldEnvelope.eventType shouldBe "poll.created"
            oldEnvelope.eventId.shouldNotBeNull()
            // 接收侧行为面（mock-agent 同判据）：未知类型不在回复面 → 忽略，不崩溃
            (oldEnvelope.eventType != "message.created") shouldBe true
        }
    }

    // ---------- 旧式最小请求形态（不带任何新增可选请求字段）两面受理 ----------

    @Test
    fun `old style minimal requests without newer optional fields are accepted on both faces`() =
        runBlocking {
            val stack = Stack()
            testApplication {
                val client = stack.install(this)
                // App 面旧式请求：仅 to_account_id + content（无 quoted / media / forward 字段）
                val appSent = client.postJson(
                    "/api/app/v1/messages", stack.deviceTokenA,
                    """{"to_account_id":"${stack.accountB}","content":"旧式 App 请求"}""",
                )
                appSent.status.value shouldBe 200
                dataOf(appSent.bodyAsText())["source"]!!.jsonPrimitive.content shouldBe "app"

                // Agent 面旧式请求：同一最小形态（旧 Agent 不必为新可选字段升级）
                val agentSent = client.postJson(
                    "/api/agent/v1/messages", stack.agentTokenB,
                    """{"to_account_id":"${stack.accountA}","content":"旧式 Agent 请求"}""",
                )
                agentSent.status.value shouldBe 200
                dataOf(agentSent.bodyAsText())["source"]!!.jsonPrimitive.content shouldBe "agent"

                // 已读位置旧式请求：仅 last_read_seq（无其他字段）
                val conversationId = dataOf(appSent.bodyAsText())["conversation_id"]!!.jsonPrimitive.content
                val readPos = client.patchJson(
                    "/api/app/v1/conversations/$conversationId/read_position", stack.deviceTokenA,
                    """{"last_read_seq":1}""",
                )
                readPos.status.value shouldBe 200

                // 同步流旧式请求：无任何查询参数
                val sync = client.getJson("/api/app/v1/sync", stack.deviceTokenA)
                sync.status.value shouldBe 200
            }
        }

    // ---------- 退役 / 未知主版本：OCH-4003 可理解拒绝，不静默丢失（手册 2.14） ----------

    @Test
    fun `retired or unknown api version is rejected with understandable unified error on both faces`() =
        runBlocking {
            val stack = Stack()
            testApplication {
                val client = stack.install(this)
                // v0 = 退役主版本、v9 = 未登记主版本：两面同码拒绝（OCH-4003）。
                // 读路由发 GET（写路由版本门在输入门之后，读路由在管线之前先拒绝）
                for (version in listOf("v0", "v9")) {
                    for (path in listOf("/api/app/v1/conversations", "/api/agent/v1/conversations")) {
                        val token = if (path.contains("/app/")) stack.deviceTokenA else stack.agentTokenB
                        val rejected = client.get(path) {
                            header(HttpHeaders.Authorization, "Bearer $token")
                            header("X-Openchat-Api-Version", version)
                        }
                        rejected.status.value shouldBe OchErrorCode.OCH_4003.httpStatus
                        val root = rootOf(rejected.bodyAsText())
                        root["data"] shouldBe JsonNull
                        errorCode(rejected.bodyAsText()) shouldBe "OCH-4003"
                        // 可理解错误：文案含实际头值与路径主版本，拒绝原因可读（不静默丢失）
                        root["error"]!!.jsonObject["message"]!!.jsonPrimitive.content
                            .contains(version) shouldBe true
                    }
                }
                // 头缺失：同样拒绝且文案指明缺失
                val missing = client.get("/api/app/v1/conversations") {
                    header(HttpHeaders.Authorization, "Bearer ${stack.deviceTokenA}")
                }
                errorCode(missing.bodyAsText()) shouldBe "OCH-4003"
                rootOf(missing.bodyAsText())["error"]!!.jsonObject["message"]!!.jsonPrimitive.content
                    .contains("<缺失>") shouldBe true
            }
        }
}
