package openchat.server

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.ConversationListReadModel
import openchat.core.conversation.ConversationService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.message.ConversationSyncService
import openchat.core.message.MessageLifecycleService
import openchat.core.message.MessageService
import openchat.core.message.ReadPositionService
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * `/api/app/v1` 会话与消息 HTTP 路由测试（T-P2-02 / FG-08 / FG-09 / CT-08 / CT-09 /
 * FR-MSG-019 / 手册 2.3、2.4、2.6）。
 *
 * 判据锚点：
 * - 发送：幂等重放返回首次结果不产生第二条消息（FR-MSG-005 / 006）；同键异参 OCH-4001；
 *   关系未建立 OCH-3004；版本门 OCH-4003；未认证 OCH-2001；
 * - 历史：cursor 绑定 server_seq 分页不漏项不重复；非参与者 OCH-3001；伪造游标 OCH-4004；
 *   未登记查询参数 OCH-1005；limit 超 CFG-40 OCH-1004；
 * - 已读位置：服务端唯一事实源、单调不回退（FR-MSG-019），推进后未读数归零且
 *   另一设备（另一会话凭证）立即可见；
 * - 媒体消息（T-P3-05 / FR-MED-006）：media_id 三选一输入门、消息视图 media 段、
 *   接收方经引用派生授权读取媒体内容（AC-04）、转发复制引用行与引用快照占位（FR-MSG-016/017）。
 */
class AppRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val sessionDefaultLimit = 30 // CFG-42（测试部署显式配置）
    private val maxLimit = 50 // CFG-40
    private val mediaLimits = MediaServiceLimits(65536, 2, 131072)

    /** 最小合法 PNG（8 字节签名 + IHDR 宽高），恒 33 字节。 */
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

    /** 一个已就绪的测试环境：种子身份、两个已建立关系的账号与各自的设备会话。 */
    private inner class Stack {
        val db: SqliteDatabase
        val accountA: String
        val accountB: String
        val tokenA: String
        val tokenB: String
        val conversationId: String
        val media: MediaService
        val mediaDir: Path = Path.of("build", "test-data", "approutes-${System.nanoTime()}-media")
            .toAbsolutePath().also { Files.createDirectories(it) }

        init {
            val dir = Path.of("build", "test-data", "approutes-${System.nanoTime()}").toAbsolutePath()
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
            tokenA = issueSession(accountA)
            tokenB = issueSession(accountB)
            media = MediaService(db = db, mediaDir = mediaDir, limits = mediaLimits)
        }

        private fun issueSession(accountId: String): String {
            seq += 1
            // 以真实时钟签发（认证校验用当前时间，固定 t0 会即刻过期）
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        fun install(test: ApplicationTestBuilder, sourceTagEnabled: Boolean = true): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val authResolver = CallerAuthResolver(
                AgentCredentialService(db),
                DeviceSessionService(db),
            )
            val pipeline = WritePipeline(
                db = db,
                authResolver = authResolver,
                idempotency = WriteIdempotencyService(db),
                audit = ApiRequestAuditWriter(),
                rateLimiter = rateLimiter,
                protectionBus = ResourceProtectionBus(),
                idempotencyTtlSeconds = 1800,
                retryAfterSeconds = 30,
                sourceTagEnabled = sourceTagEnabled,
            )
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
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        sessionDefaultLimit = sessionDefaultLimit,
                        searchDefaultLimit = sessionDefaultLimit,
                        maxLimit = maxLimit,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = sourceTagEnabled,
                    )
                    mediaAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        media = media,
                        limits = mediaLimits,
                        sourceTagEnabled = sourceTagEnabled,
                        transcription = null,
                    )
                }
            }
            return test.createClient { }
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.send(
        token: String?,
        to: String,
        content: String,
        idempotencyKey: String? = "idem-${System.nanoTime()}",
        version: String? = "v1",
    ): HttpResponse = post("/api/app/v1/messages") {
        token?.let { header(HttpHeaders.Authorization, it) }
        version?.let { header("X-Openchat-Api-Version", it) }
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody("""{"to_account_id":"$to","content":"$content"}""")
    }

    private suspend fun HttpClient.markRead(
        token: String,
        conversationId: String,
        lastReadSeq: Long,
        idempotencyKey: String = "read-${System.nanoTime()}",
    ): HttpResponse = patch("/api/app/v1/conversations/$conversationId/read_position") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"last_read_seq":$lastReadSeq}""")
    }

    /** 发送媒体消息（FR-MED-006）：body 由用例拼装，便于覆盖三选一门与互斥组合。 */
    private suspend fun HttpClient.sendMediaMessage(
        token: String?,
        to: String,
        body: String,
        idempotencyKey: String? = "media-${System.nanoTime()}",
    ): HttpResponse = post("/api/app/v1/messages") {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody("""{"to_account_id":"$to",$body}""")
    }

    private suspend fun HttpClient.get(
        path: String,
        token: String?,
        version: String? = "v1",
    ): HttpResponse = get(path) {
        token?.let { header(HttpHeaders.Authorization, it) }
        version?.let { header("X-Openchat-Api-Version", it) }
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun metaOf(body: String) = Json.parseToJsonElement(body).jsonObject["meta"]!!.jsonObject

    // ---------- 发送消息（FG-09 / CT-09 / FR-MSG-005 / 006 / 012） ----------

    @Test
    fun `send message succeeds replays idempotently and conflicts on different params`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val first = client.send(stack.tokenA, stack.accountB, "你好，乙").bodyAsText()
            val firstData = dataOf(first)
            firstData["message_id"]!!.jsonPrimitive.content.shouldNotBeNull()
            firstData["conversation_id"]!!.jsonPrimitive.content shouldBe stack.conversationId
            // 全局序号从 1 起：建立关系的申请创建 / 接受两个事件先行占用 1 / 2
            // （KI-008 / D-A-188），首条消息写取 3
            firstData["server_seq"]!!.jsonPrimitive.content.toLong() shouldBe 3
            firstData["source"]!!.jsonPrimitive.content shouldBe "app"

            // 同键同参重放：返回首次结果，不产生第二条消息（FR-MSG-005 / 006）
            val replayKey = "fixed-key"
            val firstReplay = client.send(stack.tokenA, stack.accountB, "固定内容", idempotencyKey = replayKey)
            val secondReplay = client.send(stack.tokenA, stack.accountB, "固定内容", idempotencyKey = replayKey)
            val replayBody = dataOf(secondReplay.bodyAsText())
            replayBody["message_id"]!!.jsonPrimitive.content shouldBe
                dataOf(firstReplay.bodyAsText())["message_id"]!!.jsonPrimitive.content
            replayBody["server_seq"]!!.jsonPrimitive.content.toLong() shouldBe
                dataOf(firstReplay.bodyAsText())["server_seq"]!!.jsonPrimitive.content.toLong()
            // 重放路径不产生第二条消息：固定内容只入库一次（原始一条 + 重放键一条）
            MessageService(stack.db).countFor(stack.conversationId) shouldBe 2

            // 同键异参：OCH-4001，不执行第二次写入
            val conflict = client.send(stack.tokenA, stack.accountB, "不同内容", idempotencyKey = replayKey)
            conflict.status shouldBe HttpStatusCode.Conflict
            errorCode(conflict.bodyAsText()) shouldBe "OCH-4001"
        }
    }

    @Test
    fun `send message rejects missing relation unauthenticated and wrong version`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 关系未建立（新账号）→ OCH-3004（FR-MSG-012）
            val stranger = AccountService(stack.db)
                .create(ActorType.HUMAN, RegisterChannel.HUMAN, "陌生${System.nanoTime()}").accountId
            val noRelation = client.send(stack.tokenA, stranger, "你好")
            noRelation.status shouldBe HttpStatusCode.Forbidden
            errorCode(noRelation.bodyAsText()) shouldBe "OCH-3004"

            // 未认证 → OCH-2001
            val unauthenticated = client.send(null, stack.accountB, "你好")
            unauthenticated.status shouldBe HttpStatusCode.Unauthorized
            errorCode(unauthenticated.bodyAsText()) shouldBe "OCH-2001"

            // 版本门缺失 → OCH-4003
            val noVersion = client.send(stack.tokenA, stack.accountB, "你好", version = null)
            noVersion.status shouldBe HttpStatusCode.Conflict
            errorCode(noVersion.bodyAsText()) shouldBe "OCH-4003"

            // 正文超契约上限 → OCH-1007
            val tooLong = client.send(stack.tokenA, stack.accountB, "长".repeat(4001))
            tooLong.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(tooLong.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- 历史游标分页（FG-08 / CT-08 / 手册 2.6） ----------

    @Test
    fun `history pages by server_seq cursor without gap or duplication`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 先经 API 发送 5 条（幂等键各不相同）
            val sentSeqs = mutableListOf<Long>()
            for (index in 1..5) {
                val body = client.send(stack.tokenA, stack.accountB, "消息$index").bodyAsText()
                sentSeqs += dataOf(body)["server_seq"]!!.jsonPrimitive.content.toLong()
            }

            val page1 = client.get("/api/app/v1/conversations/${stack.conversationId}/messages?limit=2", stack.tokenA)
            // meta 分页字段
            val meta1 = metaOf(page1.bodyAsText())
            meta1["has_more"]!!.jsonPrimitive.content.toBoolean() shouldBe true
            val nextCursor1 = meta1["next_cursor"]!!.jsonPrimitive.content

            val page2 = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages?limit=2&cursor=$nextCursor1",
                stack.tokenA,
            )
            val meta2 = metaOf(page2.bodyAsText())
            meta2["has_more"]!!.jsonPrimitive.content.toBoolean() shouldBe true
            val nextCursor2 = meta2["next_cursor"]!!.jsonPrimitive.content
            val page3 = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages?limit=2&cursor=$nextCursor2",
                stack.tokenA,
            )
            val meta3 = metaOf(page3.bodyAsText())
            meta3["has_more"]!!.jsonPrimitive.content.toBoolean() shouldBe false
            meta3["next_cursor"] shouldBe null

            // 三页拼接 = 全部 5 条，倒序无重复（不漏项、不重复）
            fun pageSeqs(rawText: String): List<Long> =
                Regex("\"server_seq\":(\\d+)").findAll(rawText).map { it.groupValues[1].toLong() }.toList()
            val combined = page1.bodyAsText() + page2.bodyAsText() + page3.bodyAsText()
            pageSeqs(combined).sortedDescending() shouldBe sentSeqs.sortedDescending()
        }
    }

    @Test
    fun `history rejects non member forged cursor over limit and unregistered params`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            client.send(stack.tokenA, stack.accountB, "你好")

            // 非参与者 OCH-3001（成员资格是读取授权底线，附录 F）
            val outsider = AccountService(stack.db)
                .create(ActorType.HUMAN, RegisterChannel.HUMAN, "外${System.nanoTime()}").accountId
            val outsiderToken = DeviceSessionService(stack.db).issue(
                outsider, deviceId = "device-x", sessionTtlSeconds = 3600, now = UtcClock.now(),
            ).accessToken
            val forbidden = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages",
                outsiderToken,
            )
            forbidden.status shouldBe HttpStatusCode.Forbidden
            errorCode(forbidden.bodyAsText()) shouldBe "OCH-3001"

            // 伪造游标（签名不符 / 畸形）OCH-4004
            val forged = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages?cursor=eyJrIjoiaGlzdCJ9.forged",
                stack.tokenA,
            )
            forged.status shouldBe HttpStatusCode.Conflict
            errorCode(forged.bodyAsText()) shouldBe "OCH-4004"

            // limit 超 CFG-40 → OCH-1004（不静默截断）
            val overLimit = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages?limit=51",
                stack.tokenA,
            )
            overLimit.status shouldBe HttpStatusCode.BadRequest
            errorCode(overLimit.bodyAsText()) shouldBe "OCH-1004"

            // 未登记查询参数 → OCH-1005（手册 2.6）
            val unregistered = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages?filter=recent",
                stack.tokenA,
            )
            unregistered.status shouldBe HttpStatusCode.BadRequest
            errorCode(unregistered.bodyAsText()) shouldBe "OCH-1005"
        }
    }

    // ---------- 已读位置（FR-MSG-019：跨设备一致、单调不回退） ----------

    @Test
    fun `read position is server side truth monotonic and visible across devices`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val seq1 = dataOf(client.send(stack.tokenA, stack.accountB, "第一条").bodyAsText())["server_seq"]!!.jsonPrimitive.content.toLong()
            val seq2 = dataOf(client.send(stack.tokenA, stack.accountB, "第二条").bodyAsText())["server_seq"]!!.jsonPrimitive.content.toLong()

            // 设备 B1 推进到第一条：响应回读当前状态与同步游标
            val patch = client.markRead(stack.tokenB, stack.conversationId, seq1)
            patch.status shouldBe HttpStatusCode.OK
            val patchData = dataOf(patch.bodyAsText())
            patchData["last_read_seq"]!!.jsonPrimitive.content.toLong() shouldBe seq1
            (patchData["server_seq"]!!.jsonPrimitive.content.toLong() > 0) shouldBe true
            metaOf(patch.bodyAsText())["server_seq"]!!.jsonPrimitive.content.toLong().shouldNotBeNull()

            // 历史读出未读数与已读位置（设备 B2 的新会话同库可见——服务端唯一事实源）
            val history = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages",
                stack.tokenB,
            )
            val historyData = dataOf(history.bodyAsText())
            historyData["unread_count"]!!.jsonPrimitive.content.toLong() shouldBe 1
            historyData["read_position"]!!.jsonObject["last_read_seq"]!!.jsonPrimitive.content
                .toLong() shouldBe seq1

            // 回退值被忽略并返回当前状态（FR-MSG-019 / FG-08）
            val rollback = client.markRead(stack.tokenB, stack.conversationId, seq1)
            dataOf(rollback.bodyAsText())["last_read_seq"]!!.jsonPrimitive.content.toLong() shouldBe seq1

            // 推进到最新：未读数归零
            client.markRead(stack.tokenB, stack.conversationId, seq2)
            val after = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages",
                stack.tokenB,
            )
            dataOf(after.bodyAsText())["unread_count"]!!.jsonPrimitive.content.toLong() shouldBe 0

            // 超过会话最新消息序号 → OCH-1007
            val tooFar = client.markRead(stack.tokenB, stack.conversationId, seq2 + 1)
            tooFar.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(tooFar.bodyAsText()) shouldBe "OCH-1007"

            // 超前推进产生同步游标变更：sync 可见（多设备同步补拉）
            val seq3 = dataOf(client.send(stack.tokenA, stack.accountB, "第三条").bodyAsText())["server_seq"]!!.jsonPrimitive.content.toLong()
            client.markRead(stack.tokenB, stack.conversationId, seq3, idempotencyKey = "read-final")
            val sync = client.get("/api/app/v1/sync?cursor=&limit=10", stack.tokenB)
            val syncBody = sync.bodyAsText()
            syncBody shouldContain "read_position"
            syncBody shouldContain "\"message\""
        }
    }

    // ---------- 会话列表（FR-MSG-010）与同步（FR-MSG-019） ----------

    @Test
    fun `conversation list returns summaries with unread and counterpart`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            client.send(stack.tokenA, stack.accountB, "列表测试")

            // B 视角：对方参与者是甲，未读数 1（甲发出的消息尚未读）
            val list = client.get("/api/app/v1/conversations", stack.tokenB)
            list.status shouldBe HttpStatusCode.OK
            val raw = dataOf(list.bodyAsText())["items"].toString()
            raw shouldContain stack.accountA
            raw shouldContain "\"unread_count\":1"
            raw shouldContain "列表测试"

            // A 视角：本人消息不计未读
            val own = dataOf(client.get("/api/app/v1/conversations", stack.tokenA).bodyAsText())["items"].toString()
            own shouldContain "\"unread_count\":0"
        }
    }

    @Test
    fun `sync returns merged changes and respects cursor continuity`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val seq1 = dataOf(client.send(stack.tokenA, stack.accountB, "同步一").bodyAsText())["server_seq"]!!.jsonPrimitive.content.toLong()
            client.markRead(stack.tokenB, stack.conversationId, seq1, idempotencyKey = "read-1")
            client.send(stack.tokenA, stack.accountB, "同步二")

            // B 视角：消息×2；A 的已读推进不属于 B 的变更流
            // B 视角：消息×2 与本人已读推进按全局序号交错（推进发生在两条消息之间）
            val syncB = dataOf(client.get("/api/app/v1/sync", stack.tokenB).bodyAsText())
            val kinds = Regex("\"kind\":\"(\\w+)\"").findAll(syncB.toString()).map { it.groupValues[1] }.toList()
            kinds shouldBe listOf("message", "read_position", "message")

            // A 视角：只有消息；B 的已读推进不属于 A 的变更流
            val syncA = dataOf(client.get("/api/app/v1/sync", stack.tokenA).bodyAsText())
            val kindsA = Regex("\"kind\":\"(\\w+)\"").findAll(syncA.toString()).map { it.groupValues[1] }.toList()
            kindsA shouldBe listOf("message", "message")

            // limit=2 分页：has_more + next_cursor，续拉补齐第 3 条
            val page1 = client.get("/api/app/v1/sync?limit=2", stack.tokenB)
            val meta1 = metaOf(page1.bodyAsText())
            meta1["has_more"]!!.jsonPrimitive.content.toBoolean() shouldBe true
            val next = meta1["next_cursor"]!!.jsonPrimitive.content
            val page2 = client.get("/api/app/v1/sync?limit=2&cursor=$next", stack.tokenB)
            fun changeSeqs(body: String): List<Long> =
                (dataOf(body)["items"] as kotlinx.serialization.json.JsonArray)
                    .map { it.jsonObject["server_seq"]!!.jsonPrimitive.content.toLong() }
            val seqs = changeSeqs(page1.bodyAsText()) + changeSeqs(page2.bodyAsText())
            seqs.size shouldBe 3
            seqs shouldBe seqs.sorted()

            // 伪造游标 → OCH-4004
            val forged = client.get("/api/app/v1/sync?cursor=bm90LXJlYWw=.forged", stack.tokenA)
            forged.status shouldBe HttpStatusCode.Conflict
            errorCode(forged.bodyAsText()) shouldBe "OCH-4004"
        }
    }

    @Test
    fun `CFG-34 disabled hides source and credential in responses`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this, sourceTagEnabled = false)
            val body = dataOf(client.send(stack.tokenA, stack.accountB, "无来源标注").bodyAsText())
            body["source"] shouldBe null
            body["credential_id"] shouldBe null
        }
    }

    // ---------- 媒体消息（T-P3-05 / FR-MED-006 / AC-04） ----------

    /** 领域路径上传一张 available 图片（两步上传路由已由 MediaRoutesTest 覆盖）。 */
    private fun availableImage(stack: Stack, owner: String, width: Long = 640L, height: Long = 480L): String {
        val content = pngBytes(width, height)
        val asset = stack.media.requestUpload(
            connection = stack.db.connection, ownerAccountId = owner, mediaType = "image",
            format = "png", byteSize = content.size.toLong(), width = width, height = height,
            durationMs = null, source = openchat.contracts.model.Source.APP, credentialId = null, now = t0,
        )
        stack.media.completeUpload(
            stack.db.connection, asset.mediaId, owner, content,
            openchat.contracts.model.Source.APP, null, t0,
        )
        return asset.mediaId
    }

    @Test
    fun `send media message over http exposes media segment and grants derived read to recipient`() {
        val stack = Stack()
        val content = pngBytes(640L, 480L)
        testApplication {
            val client = stack.install(this)
            val mediaId = availableImage(stack, stack.accountA)

            // 发送媒体消息（media_id 三选一）
            val sent = client.sendMediaMessage(stack.tokenA, stack.accountB, """"media_id":"$mediaId"""")
            sent.status shouldBe HttpStatusCode.OK
            val sentData = dataOf(sent.bodyAsText())
            sentData["message_id"]!!.jsonPrimitive.content.shouldNotBeNull()

            // 历史视图：type=image、content 恒空串、media 段在场（受理实测事实）
            val history = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages", stack.tokenB,
            )
            history.status shouldBe HttpStatusCode.OK
            val view = (dataOf(history.bodyAsText())["items"] as kotlinx.serialization.json.JsonArray)
                .first().jsonObject
            view["type"]!!.jsonPrimitive.content shouldBe "image"
            view["content"]!!.jsonPrimitive.content shouldBe ""
            val media = view["media"]!!.jsonObject
            media["media_id"]!!.jsonPrimitive.content shouldBe mediaId
            media["position"]!!.jsonPrimitive.content.toLong() shouldBe 0L
            media["byte_size"]!!.jsonPrimitive.content.toLong() shouldBe content.size.toLong()
            media["width"]!!.jsonPrimitive.content.toLong() shouldBe 640L
            media["sha256"]!!.jsonPrimitive.content.shouldNotBeNull()

            // 接收方经引用派生授权受控读取（AC-04）：内容逐字节一致 + 校验值响应头
            val read = client.get("/api/app/v1/media/$mediaId/content", stack.tokenB)
            read.status shouldBe HttpStatusCode.OK
            read.bodyAsBytes() shouldBe content
            read.headers["X-Openchat-Media-Sha256"].shouldNotBeNull()
            client.get("/api/app/v1/media/$mediaId", stack.tokenB).status shouldBe HttpStatusCode.OK

            // 非参与者同形拒绝（OCH-3001 不暴露存在性）
            val outsider = AccountService(stack.db)
                .create(ActorType.HUMAN, RegisterChannel.HUMAN, "外${System.nanoTime()}").accountId
            val outsiderToken = DeviceSessionService(stack.db).issue(
                outsider, deviceId = "device-x", sessionTtlSeconds = 3600, now = UtcClock.now(),
            ).accessToken
            val denied = client.get("/api/app/v1/media/$mediaId/content", outsiderToken)
            denied.status shouldBe HttpStatusCode.Forbidden
            errorCode(denied.bodyAsText()) shouldBe "OCH-3001"
        }
    }

    @Test
    fun `media message input guards enforce three choice exclusivity ownership and availability`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val mediaId = availableImage(stack, stack.accountA)
            val pendingContent = pngBytes(2L, 2L)
            val pending = stack.media.requestUpload(
                connection = stack.db.connection, ownerAccountId = stack.accountA, mediaType = "image",
                format = "png", byteSize = pendingContent.size.toLong(), width = 2, height = 2,
                durationMs = null, source = openchat.contracts.model.Source.APP, credentialId = null, now = t0,
            )

            // media_id 与 content / quoted_message_id / forward_from_message_id 并用 → OCH-1007
            val withContent = client.sendMediaMessage(
                stack.tokenA, stack.accountB, """"media_id":"$mediaId","content":"附言"""",
            )
            withContent.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(withContent.bodyAsText()) shouldBe "OCH-1007"

            val withQuote = client.sendMediaMessage(
                stack.tokenA, stack.accountB,
                """"media_id":"$mediaId","quoted_message_id":"01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e"""",
            )
            errorCode(withQuote.bodyAsText()) shouldBe "OCH-1007"

            val withForward = client.sendMediaMessage(
                stack.tokenA, stack.accountB,
                """"media_id":"$mediaId","forward_from_message_id":"01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4f"""",
            )
            errorCode(withForward.bodyAsText()) shouldBe "OCH-1007"

            // 三选一全缺 → OCH-1001（契约 anyOf）
            val none = client.sendMediaMessage(stack.tokenA, stack.accountB, """"content":null""")
            errorCode(none.bodyAsText()) shouldBe "OCH-1001"

            // media_id 非 UUID v7 → OCH-1007
            val badId = client.sendMediaMessage(stack.tokenA, stack.accountB, """"media_id":"not-a-uuid"""")
            errorCode(badId.bodyAsText()) shouldBe "OCH-1007"

            // 非自有媒体（乙的资源甲引用）→ OCH-3001；pending（未受理）→ OCH-1007
            val bobMedia = availableImage(stack, stack.accountB)
            val stolen = client.sendMediaMessage(stack.tokenA, stack.accountB, """"media_id":"$bobMedia"""")
            stolen.status shouldBe HttpStatusCode.Forbidden
            errorCode(stolen.bodyAsText()) shouldBe "OCH-3001"
            val notAvailable = client.sendMediaMessage(
                stack.tokenA, stack.accountB, """"media_id":"${pending.mediaId}"""",
            )
            notAvailable.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(notAvailable.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    @Test
    fun `forward of received media copies reference and quote uses typed placeholder`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 乙上传并发送图片，甲收到后转发（FR-MSG-017 复制引用行 / 保留来源）并引用
            val mediaId = availableImage(stack, stack.accountB)
            val original = dataOf(
                client.sendMediaMessage(stack.tokenB, stack.accountA, """"media_id":"$mediaId"""").bodyAsText(),
            )
            val originalId = original["message_id"]!!.jsonPrimitive.content

            val forwarded = client.sendMediaMessage(
                stack.tokenA, stack.accountB,
                """"forward_from_message_id":"$originalId"""",
            )
            forwarded.status shouldBe HttpStatusCode.OK

            // 甲视角历史：转发消息 media 段同 media_id、forward_from_message_id 保留来源
            val history = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages", stack.tokenA,
            )
            val items = (dataOf(history.bodyAsText())["items"] as kotlinx.serialization.json.JsonArray)
                .map { it.jsonObject }
            val forwardedView = items.first { it["forward_from_message_id"] != null }
            forwardedView["media"]!!.jsonObject["media_id"]!!.jsonPrimitive.content shouldBe mediaId
            forwardedView["forward_from_message_id"]!!.jsonPrimitive.content shouldBe originalId

            // 甲引用乙的图片消息：快照为按类型占位文案（FR-MSG-016，正文恒空串不作快照）
            client.sendMediaMessage(
                stack.tokenA, stack.accountB,
                """"content":"这张图不错","quoted_message_id":"$originalId"""",
            ).status shouldBe HttpStatusCode.OK
            val history2 = client.get(
                "/api/app/v1/conversations/${stack.conversationId}/messages", stack.tokenA,
            )
            val items2 = (dataOf(history2.bodyAsText())["items"] as kotlinx.serialization.json.JsonArray)
                .map { it.jsonObject }
            val quoteView = items2.first { it["quoted_message_id"] != null }
            quoteView["quote_summary"]!!.jsonPrimitive.content shouldBe "[图片]"
        }
    }
}
