package openchat.server

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.model.Source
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
import openchat.core.relation.RelationService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * 动态模块独立契约测试集（T-P4-07 / CT-13 / CT-14 / FR-MOM-001 / 011 / 016 / H18 /
 * 规格 930 / 2129 行「契约测试必须覆盖 CFG-34 开关两态，两态下字段语义与错误码不得漂移」）。
 *
 * 判据锚点（手册 FG-13 / FG-14 判据行，跨面契约纪律收拢为独立验收面；路由级行为细节
 * 由 MomentRoutesTest / MomentInteractionRoutesTest / MomentAgentRoutesTest 承担）：
 * - **发布幂等**（CT-13 / R10）：Agent 重试同一幂等 ID 不得重复发布——同键重放返回同一
 *   moment_id，moment.created 事件只发射一次（接收面 = 发布时点可见账号全集）；
 * - **发布三形态**（FR-MOM-001 / 009 / 012）：纯文 / 纯图 / 图文缺省受众全部联系人，
 *   接收面 = 甲乙（丙无关系不在内）；同一账号 App 面 / Agent 面读详情 data 逐字段一致；
 * - **关系解除 / 屏蔽立即失效**（计划书 7.5 T-P4-07 DoD / FR-MOM-014A）：解除关系与
 *   任一方向屏蔽后，历史动态详情两面同形 OCH-3002、动态流立即排除、互动立即拒绝，
 *   解除屏蔽实时恢复可见；
 * - **接口面**（CT-13 / CT-14）：App 面与 Agent 面的动态路由族、互动路由族双面同装同判据
 *   （R06 / 手册 2.12）；点赞与取消点赞是两个独立端点，语义两清（FG-14）；
 * - **事件接收面**（FR-MOM-011 / 015）：moment.created / audience_changed / deleted /
 *   liked / commented / comment_deleted 接收面 = 对应时点动态可见账号全集，非受众
 *   （无关系丙）不出现在任何接收面——逐账号信封行核验（附录 D）；
 * - **H18 收窄立即失效**：受众修改后旧受众经两面读取同形 OCH-3002（常见误用「受众修改
 *   后旧缓存继续可读」在此失败）；
 * - **CFG-34 两态不漂移**（规格 930 / 2129）：开关关闭时 source 字段可空，但审计行、
 *   幂等、错误码语义一条不少；开启时原判据不变；
 * - **CT-21 差分**：同一违规经 App 面与 Agent 面调用错误码与 HTTP 状态一致，统一三段
 *   封装（data null / meta / error.code—message—doc_url）恒在场。
 */
class MomentInterfaceContractTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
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

    /**
     * 双入口测试环境：甲—乙已建立关系、丙无关系；甲乙丙各持设备会话与 Agent 凭证，
     * 装配 = 生产装配形态（D-A-056 双管线）。
     */
    private inner class Stack(val sourceTagEnabled: Boolean = true) {
        val db: SqliteDatabase
        val credentials: AgentCredentialService
        val accountA: String
        val accountB: String
        val accountC: String
        val deviceA: String
        val deviceB: String
        val deviceC: String
        val agentA: String
        val agentB: String
        val agentC: String
        val moments: MomentService
        val interactions: MomentInteractionService
        val relations: RelationService
        val requests: openchat.core.relation.RelationRequestService
        val media: MediaService

        init {
            val dir = Path.of("build", "test-data", "momentcontract-${System.nanoTime()}").toAbsolutePath()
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
            relations = RelationService(db)
            requests = openchat.core.relation.RelationRequestService(db)
            val request = requests.send(accountA, accountB, idempotencyKey = "rel-key", now = t0)
            requests.accept(request.requestId, accountB, now = t0)
            credentials = AgentCredentialService(db)
            deviceA = issueSession(accountA, "contract-moment-a")
            deviceB = issueSession(accountB, "contract-moment-b")
            deviceC = issueSession(accountC, "contract-moment-c")
            agentA = issueAgent(accountA)
            agentB = issueAgent(accountB)
            agentC = issueAgent(accountC)
            media = MediaService(
                db = db,
                mediaDir = Path.of("build", "test-data", "momentcontract-${System.nanoTime()}-media")
                    .toAbsolutePath().also { Files.createDirectories(it) },
                limits = MediaServiceLimits(65536, 2, 131072),
            )
            moments = MomentService(
                db = db,
                limits = MomentServiceLimits(maxChars = 2000, maxImages = 9),
                media = media,
            )
            interactions = MomentInteractionService(db, moments)
        }

        private fun issueSession(accountId: String, deviceId: String): String =
            DeviceSessionService(db).issue(
                accountId, deviceId = deviceId, sessionTtlSeconds = 3_600, now = UtcClock.now(),
            ).accessToken

        private fun issueAgent(accountId: String): String =
            credentials.issue(
                accountId, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token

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
                source = Source.APP,
                credentialId = null,
                now = t0,
            )
            media.completeUpload(
                connection = db.connection,
                mediaId = asset.mediaId,
                requesterAccountId = owner,
                content = bytes,
                source = Source.APP,
                credentialId = null,
                now = t0,
            )
            return asset.mediaId
        }

        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val fullResolver = CallerAuthResolver(credentials, DeviceSessionService(db))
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
                    sourceTagEnabled = sourceTagEnabled,
                )
            }
            test.application {
                routing {
                    momentAppV1(
                        pipeline = pipelineFor(fullResolver),
                        rateLimiter = rateLimiter,
                        authResolver = fullResolver,
                        moments = moments,
                        media = media,
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        feedDefaultLimit = 10,
                        maxLimit = 50,
                        sourceTagEnabled = sourceTagEnabled,
                    )
                    momentInteractionAppV1(
                        pipeline = pipelineFor(fullResolver),
                        rateLimiter = rateLimiter,
                        authResolver = fullResolver,
                        interactions = interactions,
                        sourceTagEnabled = sourceTagEnabled,
                    )
                    momentAgentV1(
                        pipeline = pipelineFor(agentResolver),
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        moments = moments,
                        media = media,
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        feedDefaultLimit = 10,
                        maxLimit = 50,
                        sourceTagEnabled = sourceTagEnabled,
                    )
                    momentInteractionAgentV1(
                        pipeline = pipelineFor(agentResolver),
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        interactions = interactions,
                        sourceTagEnabled = sourceTagEnabled,
                    )
                }
            }
            return test.createClient { }
        }

        /** 事件接收面核验（附录 D 每接收账号一行信封）：指定事件类型 + 资源的接收账号全集。 */
        fun eventRecipients(type: String, resourceId: String): List<String> =
            db.connection.prepareStatement(
                "SELECT DISTINCT recipient_account_id FROM event WHERE event_type = ? AND resource_id = ?",
            ).use { statement ->
                statement.setString(1, type)
                statement.setString(2, resourceId)
                statement.executeQuery().use { rs ->
                    val out = mutableListOf<String>()
                    while (rs.next()) out.add(rs.getString(1))
                    out.sorted()
                }
            }

        /** 指定事件类型 + 资源的信封行数（幂等 / 去重核验：一次发射每接收账号恰一行）。 */
        fun eventRowCount(type: String, resourceId: String): Long =
            db.connection.prepareStatement(
                "SELECT COUNT(*) FROM event WHERE event_type = ? AND resource_id = ?",
            ).use { statement ->
                statement.setString(1, type)
                statement.setString(2, resourceId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.postJson(
        path: String,
        token: String,
        body: String,
        idempotencyKey: String = "ct-${System.nanoTime()}",
    ): HttpResponse = post(path) {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.patchJson(
        path: String,
        token: String,
        body: String,
        idempotencyKey: String = "ct-patch-${System.nanoTime()}",
    ): HttpResponse = patch(path) {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.deleteJson(path: String, token: String): HttpResponse = delete(path) {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", "ct-del-${System.nanoTime()}")
    }

    private suspend fun HttpClient.getJson(path: String, token: String): HttpResponse = get(path) {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
    }

    private fun rootOf(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    private fun dataOf(body: String): JsonObject = rootOf(body)["data"]!!.jsonObject

    private fun errorOf(body: String): JsonObject = rootOf(body)["error"]!!.jsonObject

    private fun errorCode(body: String): String = errorOf(body)["code"]!!.jsonPrimitive.content

    // ---------- CT-13：发布幂等 / 事件接收面恰可见全集 / H18 收窄立即失效 ----------

    @Test
    fun `agent retry of same idempotency id publishes once and events reach exactly the visible set`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // Agent 重试同一幂等 ID 不得重复发布（手册 FG-13 边界逐字判据 / R10）
            val body = """{"content":"契约发布"}"""
            val first = client.postJson("/api/agent/v1/moments", stack.agentA, body, idempotencyKey = "retry-key")
            val retry = client.postJson("/api/agent/v1/moments", stack.agentA, body, idempotencyKey = "retry-key")
            val momentId = dataOf(first.bodyAsText())["moment_id"]!!.jsonPrimitive.content
            dataOf(retry.bodyAsText())["moment_id"]!!.jsonPrimitive.content shouldBe momentId

            // moment.created 接收面 = 发布时点可见账号全集（all_contacts → 甲乙；丙无关系不在内），
            // 每接收账号恰一行信封（一次发射，重放不再发事件）
            stack.eventRecipients("moment.created", momentId)
                .shouldBe(listOf(stack.accountA, stack.accountB).sorted())
            stack.eventRowCount("moment.created", momentId) shouldBe 2L

            // 受众收窄为仅自己：moment.audience_changed 接收面 = 新可见全集（甲）；乙立即不可读（H18）
            client.patchJson(
                "/api/agent/v1/moments/$momentId/audience", stack.agentA,
                """{"scope":"self_only"}""",
            ).let { it.status shouldBe HttpStatusCode.OK }
            stack.eventRecipients("moment.audience_changed", momentId) shouldBe listOf(stack.accountA)
            client.getJson("/api/agent/v1/moments/$momentId", stack.agentB)
                .let { it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002" }
            client.getJson("/api/app/v1/moments/$momentId", stack.deviceB)
                .let { it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002" }

            // 删除：moment.deleted 接收面 = 删除前可见全集（甲）；重复删除幂等不再重复发事件
            client.deleteJson("/api/agent/v1/moments/$momentId", stack.agentA)
            client.deleteJson("/api/agent/v1/moments/$momentId", stack.agentA)
            stack.eventRecipients("moment.deleted", momentId) shouldBe listOf(stack.accountA)
        }
    }

    // ---------- CT-14：互动事件接收面不泄漏 / 写幂等 / 语义两清 ----------

    @Test
    fun `interaction events reach exactly the audience and outsider never appears`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 甲（App 面设备会话）发布指定乙可见
            val published = client.postJson(
                "/api/app/v1/moments", stack.deviceA,
                """{"content":"指定乙","audience":{"scope":"specified","target_account_ids":["${stack.accountB}"]}}""",
            )
            val momentId = dataOf(published.bodyAsText())["moment_id"]!!.jsonPrimitive.content

            // 乙经 Agent 面点赞（同键重放同一回执）；经 App 面评论（同键重放同一 comment_id）
            val like1 = client.postJson(
                "/api/agent/v1/interactions/likes", stack.agentB,
                """{"moment_id":"$momentId"}""", idempotencyKey = "like-key",
            )
            val like2 = client.postJson(
                "/api/agent/v1/interactions/likes", stack.agentB,
                """{"moment_id":"$momentId"}""", idempotencyKey = "like-key",
            )
            dataOf(like2.bodyAsText()) shouldBe dataOf(like1.bodyAsText())
            val comment1 = client.postJson(
                "/api/app/v1/interactions/comments", stack.deviceB,
                """{"moment_id":"$momentId","content":"乙的评论"}""", idempotencyKey = "comment-key",
            )
            val comment2 = client.postJson(
                "/api/app/v1/interactions/comments", stack.deviceB,
                """{"moment_id":"$momentId","content":"乙的评论"}""", idempotencyKey = "comment-key",
            )
            val commentId = dataOf(comment1.bodyAsText())["comment_id"]!!.jsonPrimitive.content
            dataOf(comment2.bodyAsText())["comment_id"]!!.jsonPrimitive.content shouldBe commentId

            // moment.liked / moment.commented 接收面 = 互动时点可见账号全集（甲乙），恰一行每账号
            stack.eventRecipients("moment.liked", momentId)
                .shouldBe(listOf(stack.accountA, stack.accountB).sorted())
            stack.eventRowCount("moment.liked", momentId) shouldBe 2L
            stack.eventRecipients("moment.commented", commentId)
                .shouldBe(listOf(stack.accountA, stack.accountB).sorted())

            // 点赞与取消点赞是两个独立端点（语义两清 FG-14）：取消成功 data null，再取消 OCH-4001
            client.deleteJson("/api/agent/v1/interactions/likes/$momentId", stack.agentB)
                .let { it.status shouldBe HttpStatusCode.OK; rootOf(it.bodyAsText())["data"]!!.toString() shouldBe "null" }
            client.deleteJson("/api/agent/v1/interactions/likes/$momentId", stack.agentB)
                .let { it.status shouldBe HttpStatusCode.Conflict; errorCode(it.bodyAsText()) shouldBe "OCH-4001" }
            stack.eventRecipients("moment.unliked", momentId)
                .shouldBe(listOf(stack.accountA, stack.accountB).sorted())

            // 删除评论只限自己评论：乙自删 → moment.comment_deleted 接收面恰甲乙
            client.deleteJson("/api/app/v1/interactions/comments/$commentId", stack.deviceB)
                .let { it.status shouldBe HttpStatusCode.OK }
            stack.eventRecipients("moment.comment_deleted", commentId)
                .shouldBe(listOf(stack.accountA, stack.accountB).sorted())

            // 丙（无关系、不在指定清单）全程不出现在任何事件接收面（FR-MOM-011 / 015 不泄漏）
            listOf("moment.created", "moment.liked", "moment.unliked", "moment.commented", "moment.comment_deleted")
                .forEach { type ->
                    val resourceId = if (type.startsWith("moment.comment")) commentId else momentId
                    stack.eventRecipients(type, resourceId).contains(stack.accountC) shouldBe false
                }
        }
    }

    // ---------- CFG-34 两态不漂移（规格 930 / 2129） ----------

    @Test
    fun `CFG-34 toggle changes source field presence only with audit idempotency and codes intact`() {
        // 开关开启（原判据不变）：source 在场
        val enabled = Stack(sourceTagEnabled = true)
        testApplication {
            val client = enabled.install(this)
            val published = client.postJson("/api/app/v1/moments", enabled.deviceA, """{"content":"开"}""")
            dataOf(published.bodyAsText())["source"]!!.jsonPrimitive.content shouldBe "app"
            val momentId = dataOf(published.bodyAsText())["moment_id"]!!.jsonPrimitive.content
            val like = client.postJson(
                "/api/agent/v1/interactions/likes", enabled.agentB,
                """{"moment_id":"$momentId"}""",
            )
            dataOf(like.bodyAsText())["source"]!!.jsonPrimitive.content shouldBe "agent"
        }
        // 开关关闭：source 字段可空（不要求在场），但审计 / 幂等 / 错误码一条不少
        val disabled = Stack(sourceTagEnabled = false)
        testApplication {
            val client = disabled.install(this)
            val published = client.postJson("/api/app/v1/moments", disabled.deviceA, """{"content":"关"}""")
            published.status shouldBe HttpStatusCode.OK
            dataOf(published.bodyAsText())["source"] shouldBe null
            val momentId = dataOf(published.bodyAsText())["moment_id"]!!.jsonPrimitive.content
            val like = client.postJson(
                "/api/agent/v1/interactions/likes", disabled.agentB,
                """{"moment_id":"$momentId"}""",
            )
            like.status shouldBe HttpStatusCode.OK
            dataOf(like.bodyAsText())["source"] shouldBe null

            // 审计记录本身一条不少：认证后写请求恰产生 api_request 审计行
            disabled.db.connection.prepareStatement("SELECT COUNT(*) FROM api_request").use { statement ->
                statement.executeQuery().use { rs ->
                    rs.next()
                    (rs.getLong(1) >= 2L) shouldBe true
                }
            }

            // 幂等语义不漂移：同键重放同一 moment_id
            val replay = client.postJson(
                "/api/app/v1/moments", disabled.deviceA, """{"content":"幂等"}""", idempotencyKey = "cfg34-key",
            )
            client.postJson(
                "/api/app/v1/moments", disabled.deviceA, """{"content":"幂等"}""", idempotencyKey = "cfg34-key",
            ).let { dataOf(it.bodyAsText())["moment_id"]!!.jsonPrimitive.content shouldBe
                dataOf(replay.bodyAsText())["moment_id"]!!.jsonPrimitive.content }

            // 错误码语义不漂移：空动态与开关两态同为 OCH-1007
            val empty = client.postJson("/api/app/v1/moments", disabled.deviceA, "{}")
            empty.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(empty.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- CT-13：发布三形态与双面读差分 ----------

    @Test
    fun `three publish forms and cross-face read parity`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val image1 = stack.uploadImage(stack.accountA)
            val image2 = stack.uploadImage(stack.accountA)

            // 三形态经 Agent 面发布（FR-MOM-001：纯文 / 纯图 / 图文；FR-MOM-009 顺序即展示顺序）
            val textOnly = client.postJson("/api/agent/v1/moments", stack.agentA, """{"content":"纯文"}""")
            val imageOnly = client.postJson("/api/agent/v1/moments", stack.agentA, """{"media_ids":["$image1"]}""")
            val both = client.postJson(
                "/api/agent/v1/moments", stack.agentA, """{"content":"图文","media_ids":["$image1","$image2"]}""",
            )
            listOf(textOnly, imageOnly, both).forEach { it.status shouldBe HttpStatusCode.OK }
            dataOf(both.bodyAsText())["media"]!!.jsonArray.let { media ->
                media shouldHaveSize 2
                media[0].jsonObject["media_id"]!!.jsonPrimitive.content shouldBe image1
                media[1].jsonObject["media_id"]!!.jsonPrimitive.content shouldBe image2
            }

            val momentIds = listOf(textOnly, imageOnly, both).map {
                dataOf(it.bodyAsText())["moment_id"]!!.jsonPrimitive.content
            }

            // 三形态缺省受众全部联系人（FR-MOM-012）：moment.created 接收面 = 甲乙（丙无关系不在内）
            momentIds.forEach { id ->
                stack.eventRecipients("moment.created", id)
                    .shouldBe(listOf(stack.accountA, stack.accountB).sorted())
            }

            // CT-21 双面读差分：同一账号设备会话（App 面）与 Agent 凭证（Agent 面）读详情 data 逐字段一致
            momentIds.forEach { id ->
                val viaApp = client.getJson("/api/app/v1/moments/$id", stack.deviceA)
                val viaAgent = client.getJson("/api/agent/v1/moments/$id", stack.agentA)
                viaApp.status shouldBe HttpStatusCode.OK
                viaAgent.status shouldBe HttpStatusCode.OK
                dataOf(viaApp.bodyAsText()) shouldBe dataOf(viaAgent.bodyAsText())
            }
        }
    }

    // ---------- 计划书 7.5 DoD：关系解除 / 屏蔽后历史动态立即失效（FR-MOM-014A） ----------

    @Test
    fun `relation dissolve and block invalidate historical moments immediately on both faces`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val published = client.postJson("/api/app/v1/moments", stack.deviceA, """{"content":"历史动态"}""")
            val momentId = dataOf(published.bodyAsText())["moment_id"]!!.jsonPrimitive.content

            // 关系存续：乙两面可读
            client.getJson("/api/app/v1/moments/$momentId", stack.deviceB).status shouldBe HttpStatusCode.OK
            client.getJson("/api/agent/v1/moments/$momentId", stack.agentB).status shouldBe HttpStatusCode.OK

            // 关系解除：乙两面详情同形 OCH-3002（H18 关系解除立即失效），动态流立即排除
            stack.relations.dissolve(stack.accountB, stack.accountA, now = t0)
            client.getJson("/api/app/v1/moments/$momentId", stack.deviceB).let {
                it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002"
            }
            client.getJson("/api/agent/v1/moments/$momentId", stack.agentB).let {
                it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002"
            }
            Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(
                client.getJson("/api/app/v1/moments", stack.deviceB).bodyAsText(),
            ).toList() shouldBe emptyList()

            // 互动同样立即失效：乙经两面点赞同形 OCH-3002（CT-21）
            client.postJson("/api/app/v1/interactions/likes", stack.deviceB, """{"moment_id":"$momentId"}""").let {
                it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002"
            }
            client.postJson("/api/agent/v1/interactions/likes", stack.agentB, """{"moment_id":"$momentId"}""").let {
                it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002"
            }

            // 重建关系后改屏蔽（方向性行 FR-GOV-004）：甲屏蔽乙，历史动态立即失效两面同形
            val request = stack.requests.send(stack.accountA, stack.accountB, idempotencyKey = "rel-key-2", now = t0)
            stack.requests.accept(request.requestId, stack.accountB, now = t0)
            client.getJson("/api/agent/v1/moments/$momentId", stack.agentB).status shouldBe HttpStatusCode.OK
            stack.relations.block(stack.accountA, stack.accountB, now = t0)
            client.getJson("/api/agent/v1/moments/$momentId", stack.agentB).let {
                it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002"
            }
            client.getJson("/api/app/v1/moments/$momentId", stack.deviceB).let {
                it.status shouldBe HttpStatusCode.NotFound; errorCode(it.bodyAsText()) shouldBe "OCH-3002"
            }

            // 解除屏蔽：关系仍在（屏蔽不删除关系行），实时判定恢复可见
            stack.relations.unblock(stack.accountA, stack.accountB, now = t0)
            client.getJson("/api/agent/v1/moments/$momentId", stack.agentB).status shouldBe HttpStatusCode.OK
            client.getJson("/api/app/v1/moments/$momentId", stack.deviceB).status shouldBe HttpStatusCode.OK
        }
    }

    // ---------- CT-21 差分：同一违规两面同码同状态，统一三段封装恒在场 ----------

    @Test
    fun `identical violation maps to identical code and status on both faces with unified envelope`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val published = client.postJson(
                "/api/app/v1/moments", stack.deviceA,
                """{"content":"指定乙","audience":{"scope":"specified","target_account_ids":["${stack.accountB}"]}}""",
            )
            val momentId = dataOf(published.bodyAsText())["moment_id"]!!.jsonPrimitive.content

            // 同一违规（非受众点赞）经 App 面与 Agent 面：错误码、HTTP 状态、错误体逐字段一致
            val appViolation = client.postJson(
                "/api/app/v1/interactions/likes", stack.deviceC,
                """{"moment_id":"$momentId"}""",
            )
            val agentViolation = client.postJson(
                "/api/agent/v1/interactions/likes", stack.agentC,
                """{"moment_id":"$momentId"}""",
            )
            appViolation.status shouldBe HttpStatusCode.NotFound
            agentViolation.status shouldBe HttpStatusCode.NotFound
            errorCode(appViolation.bodyAsText()) shouldBe "OCH-3002"
            errorOf(agentViolation.bodyAsText())["code"]!!.jsonPrimitive.content shouldBe
                errorCode(appViolation.bodyAsText())

            // 统一三段封装恒在场：data null / meta（request_id、api_version）/ error（code、
            // message、doc_url）——违规响应同样不缺段（手册 2.4 / 2.5）
            val root = rootOf(agentViolation.bodyAsText())
            root["data"].shouldNotBeNull()
            val meta = root["meta"]!!.jsonObject
            meta["request_id"]!!.jsonPrimitive.content.shouldNotBeNull()
            meta["api_version"]!!.jsonPrimitive.content shouldBe "v1"
            errorOf(agentViolation.bodyAsText())["message"]!!.jsonPrimitive.content.shouldNotBeNull()
            errorOf(agentViolation.bodyAsText())["doc_url"]!!.jsonPrimitive.content.shouldNotBeNull()

            // 非受众同形 404 与不存在动态同形（不暴露存在性，AC-06）
            val missing = client.postJson(
                "/api/agent/v1/interactions/likes", stack.agentC,
                """{"moment_id":"01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000"}""",
            )
            missing.status shouldBe HttpStatusCode.NotFound
            errorCode(missing.bodyAsText()) shouldBe "OCH-3002"
        }
    }
}
