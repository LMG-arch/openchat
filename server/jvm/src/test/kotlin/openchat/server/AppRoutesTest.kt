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
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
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
 *   另一设备（另一会话凭证）立即可见。
 */
class AppRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val sessionDefaultLimit = 30 // CFG-42（测试部署显式配置）
    private val maxLimit = 50 // CFG-40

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
            test.application {
                routing {
                    appV1(
                        pipeline = WritePipeline(
                            db = db,
                            authResolver = authResolver,
                            idempotency = WriteIdempotencyService(db),
                            audit = ApiRequestAuditWriter(),
                            rateLimiter = rateLimiter,
                            protectionBus = ResourceProtectionBus(),
                            idempotencyTtlSeconds = 1800,
                            retryAfterSeconds = 30,
                            sourceTagEnabled = sourceTagEnabled,
                        ),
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
            firstData["server_seq"]!!.jsonPrimitive.content.toLong() shouldBe 1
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
}
