package openchat.server

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.moment.MomentInteractionService
import openchat.core.moment.MomentService
import openchat.core.moment.MomentServiceLimits
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * `/api/agent/v1` 空间动态与互动 HTTP 路由测试（T-P4-05 / FR-MOM-001 / 011 / 016 /
 * AC-09 / CT-21 / R06）。
 *
 * 判据锚点：
 * - 作者归属明确（AC-09）：Agent 以绑定账号身份发布动态，author_account_id 恒取凭证
 *   绑定账号（服务端从凭证推导，不采信请求体）；CFG-34 开启时 source=agent 来源标注
 *   可见（FR-MOM-011 / 规格 1131 行判据）；
 * - 能力对等（R06 / 手册 2.12 / CT-21）：Agent 面与 App 面同一实现同一判据——同一
 *   动态在两面读取的 data 段逐字段一致；接收方无论由真人还是 Agent 驱动均可点赞 / 评论
 *   （FR-MOM-011）；账号类型不参与受众过滤（FR-MOM-016，域层 T-P4-01 判定路由同口径）；
 * - 入口类别隔离（D-A-056 先例）：agentOnly 解析器不回退设备会话库，设备会话调用
 *   Agent 入口 OCH-2001；
 * - 幂等与受众收窄立即失效（H18）：同键重放返回首次结果；修改受众后旧受众经 Agent 面
 *   立即同形 OCH-3002。
 */
class MomentAgentRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val feedDefaultLimit = 10 // CFG-43（测试部署显式配置）
    private val maxLimit = 50 // CFG-40
    private val maxChars = 50 // CFG-36（测试收紧，守卫行为与生产同口径）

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

    /** 一个已就绪的测试环境：甲—乙已建立关系、丙无关系；各持 Agent 凭证与设备会话。 */
    private inner class Stack {
        val db: SqliteDatabase
        val credentials: AgentCredentialService
        val accountA: String
        val accountB: String
        val accountC: String
        val agentTokenA: String
        val agentTokenB: String
        val agentTokenC: String
        val deviceTokenA: String
        val deviceTokenB: String
        val moments: MomentService
        val media: MediaService

        init {
            val dir = Path.of("build", "test-data", "momentagent-${System.nanoTime()}").toAbsolutePath()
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
            accountC = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "丙").accountId
            val requests = openchat.core.relation.RelationRequestService(db)
            val request = requests.send(accountA, accountB, idempotencyKey = "rel-key", now = t0)
            requests.accept(request.requestId, accountB, now = t0)
            credentials = AgentCredentialService(db)
            agentTokenA = issueAgent(accountA)
            agentTokenB = issueAgent(accountB)
            agentTokenC = issueAgent(accountC)
            deviceTokenA = DeviceSessionService(db).issue(
                accountA,
                deviceId = "device-agent-moment-a",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
            deviceTokenB = DeviceSessionService(db).issue(
                accountB,
                deviceId = "device-agent-moment-b",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
            media = MediaService(
                db = db,
                mediaDir = Path.of("build", "test-data", "momentagent-${System.nanoTime()}-media")
                    .toAbsolutePath().also { Files.createDirectories(it) },
                limits = MediaServiceLimits(65536, 2, 131072),
            )
            moments = MomentService(
                db = db,
                limits = MomentServiceLimits(maxChars = maxChars, maxImages = 2),
                media = media,
            )
        }

        private fun issueAgent(accountId: String): String {
            seq += 1
            // 以真实时钟签发（认证校验用当前时间，固定 t0 会即刻过期）
            return credentials.issue(
                accountId, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
        }

        /** App 面与 Agent 面同装（与 Main 装配同口径：共用领域服务，两套认证适配层）。 */
        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val appResolver = CallerAuthResolver(credentials, DeviceSessionService(db))
            val agentResolver = CallerAuthResolver(credentials, DeviceSessionService(db), agentOnly = true)
            val appPipeline = WritePipeline(
                db = db,
                authResolver = appResolver,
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
            val interactions = MomentInteractionService(db, moments)
            test.application {
                routing {
                    momentAppV1(
                        pipeline = appPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = appResolver,
                        moments = moments,
                        media = media,
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        feedDefaultLimit = feedDefaultLimit,
                        maxLimit = maxLimit,
                        sourceTagEnabled = true,
                    )
                    momentInteractionAppV1(
                        pipeline = appPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = appResolver,
                        interactions = interactions,
                        sourceTagEnabled = true,
                    )
                    momentAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        moments = moments,
                        media = media,
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        feedDefaultLimit = feedDefaultLimit,
                        maxLimit = maxLimit,
                        sourceTagEnabled = true,
                    )
                    momentInteractionAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        interactions = interactions,
                        sourceTagEnabled = true,
                    )
                }
            }
            return test.createClient { }
        }
    }

    // ---------- 便捷请求（Agent 面） ----------

    private suspend fun HttpClient.agentPublish(
        token: String?,
        body: String,
        idempotencyKey: String? = "agent-mom-${System.nanoTime()}",
    ): HttpResponse = post("/api/agent/v1/moments") {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.agentGet(path: String, token: String?): HttpResponse = get(path) {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
    }

    private suspend fun HttpClient.appGet(path: String, token: String): HttpResponse = get(path) {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
    }

    private suspend fun HttpClient.agentLike(token: String, momentId: String): HttpResponse =
        post("/api/agent/v1/interactions/likes") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "agent-like-$momentId-${System.nanoTime()}")
            contentType(ContentType.Application.Json)
            setBody("""{"moment_id":"$momentId"}""")
        }

    private suspend fun HttpClient.agentUnlike(token: String, momentId: String): HttpResponse =
        delete("/api/agent/v1/interactions/likes/$momentId") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "agent-unlike-$momentId-${System.nanoTime()}")
        }

    private suspend fun HttpClient.agentComment(token: String, momentId: String, content: String): HttpResponse =
        post("/api/agent/v1/interactions/comments") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "agent-comment-$momentId-${System.nanoTime()}")
            contentType(ContentType.Application.Json)
            setBody("""{"moment_id":"$momentId","content":"$content"}""")
        }

    private suspend fun HttpClient.agentDeleteComment(token: String, commentId: String): HttpResponse =
        delete("/api/agent/v1/interactions/comments/$commentId") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "agent-cdel-$commentId-${System.nanoTime()}")
        }

    private suspend fun HttpClient.agentUpdateAudience(token: String, momentId: String, body: String): HttpResponse =
        patch("/api/agent/v1/moments/$momentId/audience") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "agent-aud-$momentId-${System.nanoTime()}")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpClient.agentDeleteMoment(token: String, momentId: String): HttpResponse =
        delete("/api/agent/v1/moments/$momentId") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "agent-del-$momentId-${System.nanoTime()}")
        }

    private suspend fun HttpClient.agentSaveDraft(token: String, body: String): HttpResponse =
        post("/api/agent/v1/moment_drafts") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "agent-draft-${System.nanoTime()}")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpClient.agentClearDraft(token: String): HttpResponse =
        delete("/api/agent/v1/moment_drafts") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "agent-dclear-${System.nanoTime()}")
        }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String): JsonElement = Json.parseToJsonElement(body).jsonObject["data"]!!

    // ---------- 发布与作者归属（AC-09 / FR-MOM-001 / CT-21 差分） ----------

    @Test
    fun `agent publish attributes author to bound account and both faces read the same view`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 设备会话与 Agent 入口类别不匹配：OCH-2001，不回退设备会话库（D-A-056 先例）
            val deviceSession = client.agentPublish(stack.deviceTokenA, """{"content":"设备会话"}""")
            deviceSession.status shouldBe HttpStatusCode.Unauthorized
            errorCode(deviceSession.bodyAsText()) shouldBe "OCH-2001"

            // Agent 凭证发布：作者归属 = 凭证绑定账号（AC-09 作者归属明确），source = agent 可见
            val published = client.agentPublish(
                stack.agentTokenA,
                """{"content":"Agent 发布的动态","audience":{"scope":"all_contacts"}}""",
            )
            published.status shouldBe HttpStatusCode.OK
            val data = dataOf(published.bodyAsText()).jsonObject
            val momentId = data["moment_id"]!!.jsonPrimitive.content
            data["author_account_id"]!!.jsonPrimitive.content shouldBe stack.accountA
            data["source"]!!.jsonPrimitive.content shouldBe "agent"
            data["audience_scope"]!!.jsonPrimitive.content shouldBe "all_contacts"
            data["audience_version"]!!.jsonPrimitive.content.toLong() shouldBe 1L

            // 同键重放返回首次结果（同一管线同一幂等口径）
            val fixed = client.agentPublish(stack.agentTokenA, """{"content":"固定"}""", idempotencyKey = "agent-fixed")
            val replay = client.agentPublish(stack.agentTokenA, """{"content":"固定"}""", idempotencyKey = "agent-fixed")
            dataOf(replay.bodyAsText()).jsonObject["moment_id"]!!.jsonPrimitive.content shouldBe
                dataOf(fixed.bodyAsText()).jsonObject["moment_id"]!!.jsonPrimitive.content

            // CT-21 差分：同一动态在 App 面（设备会话）与 Agent 面（凭证）读取的 data 段逐字段一致
            val appView = dataOf(client.appGet("/api/app/v1/moments/$momentId", stack.deviceTokenA).bodyAsText())
            val agentView = dataOf(client.agentGet("/api/agent/v1/moments/$momentId", stack.agentTokenA).bodyAsText())
            appView shouldBe agentView

            // 未认证 OCH-2001 / 版本门 OCH-4003
            val unauthenticated = client.agentPublish(null, """{"content":"你好"}""")
            unauthenticated.status shouldBe HttpStatusCode.Unauthorized
            errorCode(unauthenticated.bodyAsText()) shouldBe "OCH-2001"
            val noVersion = client.post("/api/agent/v1/moments") {
                header(HttpHeaders.Authorization, stack.agentTokenA)
                header("X-Openchat-Idempotency-Key", "no-version")
                contentType(ContentType.Application.Json)
                setBody("""{"content":"你好"}""")
            }
            noVersion.status shouldBe HttpStatusCode.Conflict
            errorCode(noVersion.bodyAsText()) shouldBe "OCH-4003"

            // 空动态禁止与 App 面同口径 OCH-1007（同一领域守卫）
            val empty = client.agentPublish(stack.agentTokenA, "{}")
            empty.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(empty.bodyAsText()) shouldBe "OCH-1007"
            val tooLong = client.agentPublish(stack.agentTokenA, """{"content":"${"长".repeat(maxChars + 1)}"}""")
            errorCode(tooLong.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- 互动能力对等（FR-MOM-011 / 016 / 013 / 015） ----------

    @Test
    fun `agent driven account can like and comment while non audience stays same shape 404`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 甲经 Agent 面发布指定乙可见的动态（受众候选含任意账号类型的联系人，FR-MOM-016）
            val published = client.agentPublish(
                stack.agentTokenA,
                """{"content":"指定乙","audience":{"scope":"specified","target_account_ids":["${stack.accountB}"]}}""",
            )
            val momentId = dataOf(published.bodyAsText()).jsonObject["moment_id"]!!.jsonPrimitive.content

            // 乙由 Agent 驱动点赞（FR-MOM-011 接收方无论真人还是 Agent 驱动均可互动）：
            // 回执操作账号 = 绑定账号乙，source = agent
            val like = client.agentLike(stack.agentTokenB, momentId)
            like.status shouldBe HttpStatusCode.OK
            val likeData = dataOf(like.bodyAsText()).jsonObject
            likeData["moment_id"]!!.jsonPrimitive.content shouldBe momentId
            likeData["account_id"]!!.jsonPrimitive.content shouldBe stack.accountB
            likeData["source"]!!.jsonPrimitive.content shouldBe "agent"

            // 重复点赞 OCH-4001（moment_like 唯一约束，与 App 面同一领域守卫）
            val duplicate = client.agentLike(stack.agentTokenB, momentId)
            duplicate.status shouldBe HttpStatusCode.Conflict
            errorCode(duplicate.bodyAsText()) shouldBe "OCH-4001"

            // 乙由 Agent 驱动评论：作者归属 = 绑定账号乙
            val comment = client.agentComment(stack.agentTokenB, momentId, "Agent 的评论")
            comment.status shouldBe HttpStatusCode.OK
            val commentData = dataOf(comment.bodyAsText()).jsonObject
            val commentId = commentData["comment_id"]!!.jsonPrimitive.content
            commentData["author_account_id"]!!.jsonPrimitive.content shouldBe stack.accountB
            commentData["source"]!!.jsonPrimitive.content shouldBe "agent"

            // 丙（无关系、不在指定清单）经 Agent 面点赞 / 评论同形 404 OCH-3002，
            // 与不存在动态同形不暴露存在性（FR-MOM-013 / 015）
            val hidden = client.agentLike(stack.agentTokenC, momentId)
            hidden.status shouldBe HttpStatusCode.NotFound
            errorCode(hidden.bodyAsText()) shouldBe "OCH-3002"
            val hiddenComment = client.agentComment(stack.agentTokenC, momentId, "丙想评论")
            hiddenComment.status shouldBe HttpStatusCode.NotFound
            errorCode(hiddenComment.bodyAsText()) shouldBe "OCH-3002"
            val missing = client.agentLike(stack.agentTokenC, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000")
            missing.status shouldBe HttpStatusCode.NotFound
            errorCode(missing.bodyAsText()) shouldBe "OCH-3002"
            hidden.bodyAsText().let { errorCode(missing.bodyAsText()) shouldBe errorCode(it) }

            // 删除评论只限自己评论：甲（动态作者）删乙的评论同形 OCH-3001；乙自删 data null
            val notOwn = client.agentDeleteComment(stack.agentTokenA, commentId)
            notOwn.status shouldBe HttpStatusCode.Forbidden
            errorCode(notOwn.bodyAsText()) shouldBe "OCH-3001"
            val ownDelete = client.agentDeleteComment(stack.agentTokenB, commentId)
            ownDelete.status shouldBe HttpStatusCode.OK
            dataOf(ownDelete.bodyAsText()).toString() shouldBe "null"

            // 乙由 Agent 驱动取消点赞；未点赞取消 OCH-4001（语义两清与 App 面同口径）
            client.agentUnlike(stack.agentTokenB, momentId).status shouldBe HttpStatusCode.OK
            val unlikeAgain = client.agentUnlike(stack.agentTokenB, momentId)
            unlikeAgain.status shouldBe HttpStatusCode.Conflict
            errorCode(unlikeAgain.bodyAsText()) shouldBe "OCH-4001"
        }
    }

    // ---------- 修改受众 / 删除 / 动态流与个人空间（H18 / FR-MOM-004 / 005） ----------

    @Test
    fun `agent audience narrowing revokes immediately and feed and space are per viewer`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val momentId = dataOf(
                client.agentPublish(stack.agentTokenA, """{"content":"受众演进"}""").bodyAsText(),
            ).jsonObject["moment_id"]!!.jsonPrimitive.content

            // 乙（联系人）初版可见（App 面 / Agent 面同口径）
            client.appGet("/api/app/v1/moments/$momentId", stack.deviceTokenB).status shouldBe HttpStatusCode.OK

            // 甲经 Agent 面收窄为仅自己：audience_version 递增（H18 新版本快照重新鉴权）
            val narrowed = client.agentUpdateAudience(stack.agentTokenA, momentId, """{"scope":"self_only"}""")
            narrowed.status shouldBe HttpStatusCode.OK
            dataOf(narrowed.bodyAsText()).jsonObject["audience_version"]!!.jsonPrimitive.content.toLong() shouldBe 2L

            // 乙立即不可见：App 面 / Agent 面读取同形 OCH-3002（收回权限立即生效）
            val revokedApp = client.appGet("/api/app/v1/moments/$momentId", stack.deviceTokenB)
            revokedApp.status shouldBe HttpStatusCode.NotFound
            errorCode(revokedApp.bodyAsText()) shouldBe "OCH-3002"
            val revokedAgent = client.agentGet("/api/agent/v1/moments/$momentId", stack.agentTokenB)
            revokedAgent.status shouldBe HttpStatusCode.NotFound
            errorCode(revokedAgent.bodyAsText()) shouldBe "OCH-3002"

            // 非作者经 Agent 面修改受众 OCH-3001（仅作者本人）
            val notAuthor = client.agentUpdateAudience(stack.agentTokenB, momentId, """{"scope":"all_contacts"}""")
            notAuthor.status shouldBe HttpStatusCode.Forbidden
            errorCode(notAuthor.bodyAsText()) shouldBe "OCH-3001"

            // 甲再发 2 条公开动态；乙的 Agent 面动态流含甲的可见动态（无关系丙不泄漏）
            client.agentPublish(stack.agentTokenA, """{"content":"公开一"}""")
            client.agentPublish(stack.agentTokenA, """{"content":"公开二"}""")
            val bFeed = client.agentGet("/api/agent/v1/moments", stack.agentTokenB).bodyAsText()
            Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(bFeed).toList() shouldHaveSize 2
            val cFeed = client.agentGet("/api/agent/v1/moments", stack.agentTokenC).bodyAsText()
            Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(cFeed).toList() shouldHaveSize 0

            // 个人空间按观察者分化：乙看甲的空间只有 2 条公开（self_only 的 1 条不返回）
            val space = client.agentGet(
                "/api/agent/v1/accounts/${stack.accountA}/moments",
                stack.agentTokenB,
            ).bodyAsText()
            Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(space).toList() shouldHaveSize 2

            // 作者删除（Agent 面）：重复删除幂等；删除后两面读取同形 404（行保留审计）
            client.agentDeleteMoment(stack.agentTokenA, momentId).status shouldBe HttpStatusCode.OK
            client.agentDeleteMoment(stack.agentTokenA, momentId).status shouldBe HttpStatusCode.OK
            client.appGet("/api/app/v1/moments/$momentId", stack.deviceTokenA)
                .let { it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002" }
            client.agentGet("/api/agent/v1/moments/$momentId", stack.agentTokenA)
                .let { it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002" }
        }
    }

    // ---------- 草稿（FR-MOM-008 双入口同实现） ----------

    @Test
    fun `agent draft upsert restore and clear mirror app face`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 无草稿：data 为 JSON null（手册 2.4 data 允许 null）
            val absent = client.agentGet("/api/agent/v1/moment_drafts", stack.agentTokenA)
            absent.status shouldBe HttpStatusCode.OK
            dataOf(absent.bodyAsText()).toString() shouldBe "null"

            // 保存 / 覆盖式 upsert
            val saved = client.agentSaveDraft(stack.agentTokenA, """{"content":"Agent 草稿"}""")
            saved.status shouldBe HttpStatusCode.OK
            dataOf(saved.bodyAsText()).jsonObject["content"]!!.jsonPrimitive.content shouldBe "Agent 草稿"
            client.agentSaveDraft(stack.agentTokenA, """{"content":"覆盖稿"}""")
            client.agentGet("/api/agent/v1/moment_drafts", stack.agentTokenA).bodyAsText()
                .let { dataOf(it).jsonObject["content"]!!.jsonPrimitive.content shouldBe "覆盖稿" }

            // 空草稿禁止与发布同口径 OCH-1007 / 超上限同口径
            val empty = client.agentSaveDraft(stack.agentTokenA, "{}")
            empty.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(empty.bodyAsText()) shouldBe "OCH-1007"

            // 草稿按绑定账号隔离：乙恢复自己的草稿不受甲影响
            dataOf(client.agentGet("/api/agent/v1/moment_drafts", stack.agentTokenB).bodyAsText())
                .toString() shouldBe "null"

            // 清除草稿：data 恒 null；重复清除幂等
            client.agentClearDraft(stack.agentTokenA).let {
                it.status shouldBe HttpStatusCode.OK
                dataOf(it.bodyAsText()).toString() shouldBe "null"
            }
            client.agentClearDraft(stack.agentTokenA).status shouldBe HttpStatusCode.OK
            dataOf(client.agentGet("/api/agent/v1/moment_drafts", stack.agentTokenA).bodyAsText())
                .toString() shouldBe "null"
        }
    }
}
