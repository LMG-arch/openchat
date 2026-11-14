package openchat.server

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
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
 * `/api/app/v1` 动态互动 HTTP 路由测试（T-P4-04 / FG-14 / CT-14 / FR-MOM-007 / 010 /
 * 011 / 013 / 015 / H18 / 附录 11）。
 *
 * 判据锚点：
 * - 可见性继承原动态受众（FR-MOM-015）：非受众点赞 / 评论同形 404 OCH-3002 不暴露
 *   存在性；受众收窄后原受众互动立即失效（H18 逐次鉴权实时判定）；
 * - 通知与事件不泄漏给无权限账号（FR-MOM-011 / 015）：互动事件接收面 = 事件时点
 *   动态可见账号全集（event 表逐账号接收面行核验）；
 * - 点赞与取消点赞语义两清（FG-14）：重复点赞 / 未点赞取消 OCH-4001；
 * - 删除评论只限自己评论（FR-MOM-007）：非本人 / 已删除同形 OCH-3001，软删除行保留
 *   审计不覆盖原文；
 * - 幂等（计划书 4.2）：同键重放返回首次结果，同键异参 OCH-4001。
 */
class MomentInteractionRoutesTest {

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

    /** 一个已就绪的测试环境：种子身份、三个账号（甲—乙已建立关系、丙无关系）与各自设备会话。 */
    private inner class Stack {
        val db: SqliteDatabase
        val accountA: String
        val accountB: String
        val accountC: String
        val tokenA: String
        val tokenB: String
        val tokenC: String
        val moments: MomentService
        val interactions: MomentInteractionService
        val media: MediaService

        init {
            val dir = Path.of("build", "test-data", "momentinteract-${System.nanoTime()}").toAbsolutePath()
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
            tokenA = issueSession(accountA)
            tokenB = issueSession(accountB)
            tokenC = issueSession(accountC)
            media = MediaService(
                db = db,
                mediaDir = Path.of("build", "test-data", "momentinteract-${System.nanoTime()}-media")
                    .toAbsolutePath().also { Files.createDirectories(it) },
                limits = MediaServiceLimits(65536, 2, 131072),
            )
            moments = MomentService(
                db = db,
                limits = MomentServiceLimits(maxChars = 50, maxImages = 2),
                media = media,
            )
            interactions = MomentInteractionService(db, moments)
            media.attachMomentVisibility { viewerAccountId, mediaId ->
                moments.canViewMedia(viewerAccountId, mediaId)
            }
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

        fun install(test: ApplicationTestBuilder): HttpClient {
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
                sourceTagEnabled = true,
            )
            test.application {
                routing {
                    momentAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        moments = moments,
                        media = media,
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        feedDefaultLimit = 10,
                        maxLimit = 50,
                        sourceTagEnabled = true,
                    )
                    momentInteractionAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        interactions = interactions,
                        sourceTagEnabled = true,
                    )
                }
            }
            return test.createClient { }
        }

        /** 直发动态（发布路由本体属 T-P4-02 已测面），返回 moment_id。 */
        suspend fun publish(client: HttpClient, token: String, body: String): String {
            val response = client.post("/api/app/v1/moments") {
                header(HttpHeaders.Authorization, token)
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", "mom-${System.nanoTime()}")
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            return Json.parseToJsonElement(response.bodyAsText()).jsonObject["data"]!!
                .jsonObject["moment_id"]!!.jsonPrimitive.content
        }

        /** 事件接收面核验（附录 D 每接收账号一行信封）：指定事件类型的接收账号全集。 */
        fun eventRecipients(type: String, resourceId: String): List<String> =
            db.connection.prepareStatement(
                "SELECT DISTINCT recipient_account_id FROM event WHERE event_type = ? AND resource_id = ?",
            ).use { statement ->
                statement.setString(1, type)
                statement.setString(2, resourceId)
                statement.executeQuery().use { rs ->
                    val rows = mutableListOf<String>()
                    while (rs.next()) rows.add(rs.getString(1))
                    rows
                }
            }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.like(
        token: String?,
        momentId: String,
        idempotencyKey: String? = "like-${System.nanoTime()}",
    ): HttpResponse = post("/api/app/v1/interactions/likes") {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody("""{"moment_id":"$momentId"}""")
    }

    private suspend fun HttpClient.unlike(
        token: String?,
        momentId: String,
        idempotencyKey: String? = "unlike-${System.nanoTime()}",
    ): HttpResponse = delete("/api/app/v1/interactions/likes/$momentId") {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
    }

    private suspend fun HttpClient.comment(
        token: String?,
        momentId: String,
        content: String,
        idempotencyKey: String? = "comment-${System.nanoTime()}",
    ): HttpResponse = post("/api/app/v1/interactions/comments") {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody("""{"moment_id":"$momentId","content":"$content"}""")
    }

    private suspend fun HttpClient.deleteComment(
        token: String?,
        commentId: String,
        idempotencyKey: String = "delcomment-${System.nanoTime()}",
    ): HttpResponse = delete("/api/app/v1/interactions/comments/$commentId") {
        token?.let { header(HttpHeaders.Authorization, it) }
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!

    // ---------- 点赞（FR-MOM-010 / 计划书 4.2 幂等） ----------

    @Test
    fun `like returns receipt duplicate conflicts replays and rejects non audience`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val momentId = stack.publish(client, stack.tokenA, """{"content":"可点赞"}""")

            // 点赞回执：moment_id / account_id / source / created_at（附录 11 Like 字段）
            val firstResponse = client.like(stack.tokenB, momentId)
            firstResponse.status shouldBe HttpStatusCode.OK
            val data = dataOf(firstResponse.bodyAsText()).jsonObject
            data["moment_id"]!!.jsonPrimitive.content shouldBe momentId
            data["account_id"]!!.jsonPrimitive.content shouldBe stack.accountB
            data["source"]!!.jsonPrimitive.content shouldBe "app"
            data["created_at"]!!.jsonPrimitive.content.length shouldBe 24

            // 重复点赞 OCH-4001（moment_like PK 唯一约束，附录 11「需唯一约束」）
            val duplicate = client.like(stack.tokenB, momentId)
            duplicate.status shouldBe HttpStatusCode.Conflict
            errorCode(duplicate.bodyAsText()) shouldBe "OCH-4001"

            // 同键同参重放：返回首次点赞回执（幂等存储），不产生重复业务结果（AC-11）
            val fixedKey = "fixed-like-key"
            val otherMoment = stack.publish(client, stack.tokenA, """{"content":"另一条"}""")
            val firstReplay = client.like(stack.tokenB, otherMoment, idempotencyKey = fixedKey)
            firstReplay.status shouldBe HttpStatusCode.OK
            val secondReplay = client.like(stack.tokenB, otherMoment, idempotencyKey = fixedKey)
            secondReplay.status shouldBe HttpStatusCode.OK
            dataOf(firstReplay.bodyAsText()).jsonObject["created_at"]!!.jsonPrimitive.content shouldBe
                dataOf(secondReplay.bodyAsText()).jsonObject["created_at"]!!.jsonPrimitive.content

            // 同键异参：OCH-4001
            val thirdMoment = stack.publish(client, stack.tokenA, """{"content":"第三条"}""")
            val conflict = client.like(stack.tokenB, thirdMoment, idempotencyKey = fixedKey)
            conflict.status shouldBe HttpStatusCode.Conflict
            errorCode(conflict.bodyAsText()) shouldBe "OCH-4001"

            // 非受众（丙无关系）点赞：同形 404 OCH-3002 不暴露存在性（FR-MOM-015 继承受众）
            val hidden = stack.publish(
                client,
                stack.tokenA,
                """{"content":"指定乙","audience":{"scope":"specified","target_account_ids":["${stack.accountB}"]}}""",
            )
            val denied = client.like(stack.tokenC, hidden)
            denied.status shouldBe HttpStatusCode.NotFound
            errorCode(denied.bodyAsText()) shouldBe "OCH-3002"

            // 幂等键缺失 OCH-1002 / 未认证 OCH-2001 / body 缺必填字段 OCH-1007
            val noKey = client.like(stack.tokenB, momentId, idempotencyKey = null)
            noKey.status shouldBe HttpStatusCode.BadRequest
            errorCode(noKey.bodyAsText()) shouldBe "OCH-1002"
            val unauthenticated = client.like(null, momentId)
            unauthenticated.status shouldBe HttpStatusCode.Unauthorized
            errorCode(unauthenticated.bodyAsText()) shouldBe "OCH-2001"
            val missingField = client.post("/api/app/v1/interactions/likes") {
                header(HttpHeaders.Authorization, stack.tokenB)
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", "missing-${System.nanoTime()}")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            missingField.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(missingField.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    @Test
    fun `unlike is semantically separate deletes the like and rejects unknown unlike`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val momentId = stack.publish(client, stack.tokenA, """{"content":"待取消"}""")

            // 未点赞取消：OCH-4001（点赞与取消点赞语义两清，FG-14）
            val notLiked = client.unlike(stack.tokenB, momentId)
            notLiked.status shouldBe HttpStatusCode.Conflict
            errorCode(notLiked.bodyAsText()) shouldBe "OCH-4001"

            // 点赞后取消：data 为 JSON null（手册 2.4）
            client.like(stack.tokenB, momentId)
            val removed = client.unlike(stack.tokenB, momentId)
            removed.status shouldBe HttpStatusCode.OK
            dataOf(removed.bodyAsText()).toString() shouldBe "null"

            // 取消后可再次点赞（删行语义，附录 11 Like 状态表）
            client.like(stack.tokenB, momentId).status shouldBe HttpStatusCode.OK
            stack.interactions.likedBy(momentId, stack.accountB) shouldBe true

            // 取消后事件接收面：moment.liked / moment.unliked 都只达动态可见账号（甲乙）
            stack.eventRecipients("moment.liked", momentId)
                .shouldContainExactlyInAnyOrder(stack.accountA, stack.accountB)
            stack.eventRecipients("moment.unliked", momentId)
                .shouldContainExactlyInAnyOrder(stack.accountA, stack.accountB)

            // 非受众取消点赞同形 404 OCH-3002（可见性继承原动态受众，不暴露存在性）
            val hidden = stack.publish(
                client,
                stack.tokenA,
                """{"content":"指定乙","audience":{"scope":"specified","target_account_ids":["${stack.accountB}"]}}""",
            )
            client.like(stack.tokenB, hidden)
            val denied = client.unlike(stack.tokenC, hidden)
            denied.status shouldBe HttpStatusCode.NotFound
            errorCode(denied.bodyAsText()) shouldBe "OCH-3002"

            // 路径参数非法 UUID OCH-1007
            val badUuid = client.unlike(stack.tokenB, "not-a-uuid")
            badUuid.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(badUuid.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- 评论（FR-MOM-010 / 015：可见性继承原动态受众） ----------

    @Test
    fun `comment inherits audience deletion is author only and row is retained for audit`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val momentId = stack.publish(
                client,
                stack.tokenA,
                """{"content":"可评论","audience":{"scope":"specified","target_account_ids":["${stack.accountB}"]}}""",
            )

            // 非受众评论同形 404 OCH-3002（FR-MOM-015）
            val denied = client.comment(stack.tokenC, momentId, "丙想评论")
            denied.status shouldBe HttpStatusCode.NotFound
            errorCode(denied.bodyAsText()) shouldBe "OCH-3002"

            // 受众评论回执：comment_id / moment_id / author_account_id / content / source
            val postedResponse = client.comment(stack.tokenB, momentId, "乙的评论")
            postedResponse.status shouldBe HttpStatusCode.OK
            val data = dataOf(postedResponse.bodyAsText()).jsonObject
            val commentId = data["comment_id"]!!.jsonPrimitive.content
            data["moment_id"]!!.jsonPrimitive.content shouldBe momentId
            data["author_account_id"]!!.jsonPrimitive.content shouldBe stack.accountB
            data["content"]!!.jsonPrimitive.content shouldBe "乙的评论"
            data["source"]!!.jsonPrimitive.content shouldBe "app"

            // 空白正文 OCH-1007
            val blank = client.comment(stack.tokenB, momentId, "   ")
            blank.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(blank.bodyAsText()) shouldBe "OCH-1007"

            // 评论事件接收面 = 评论时点可见账号全集（甲乙），丙收不到（FR-MOM-011 / 015）
            stack.eventRecipients("moment.commented", commentId)
                .shouldContainExactlyInAnyOrder(stack.accountA, stack.accountB)

            // 动态作者不能删他人评论（删除评论只限自己评论，FG-14 / FR-MOM-007）
            val notMine = client.deleteComment(stack.tokenA, commentId)
            notMine.status shouldBe HttpStatusCode.Forbidden
            errorCode(notMine.bodyAsText()) shouldBe "OCH-3001"

            // 评论作者删除自己评论：data null；再删同形 OCH-3001（已删除不暴露存在性）
            val removed = client.deleteComment(stack.tokenB, commentId)
            removed.status shouldBe HttpStatusCode.OK
            dataOf(removed.bodyAsText()).toString() shouldBe "null"
            val again = client.deleteComment(stack.tokenB, commentId)
            again.status shouldBe HttpStatusCode.Forbidden
            errorCode(again.bodyAsText()) shouldBe "OCH-3001"

            // 软删除审计：行保留 status=deleted，原文不覆盖（M027 口径）
            stack.db.connection.prepareStatement(
                "SELECT content, status FROM moment_comment WHERE comment_id = ?",
            ).use { statement ->
                statement.setString(1, commentId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getString("content") shouldBe "乙的评论"
                    rs.getString("status") shouldBe "deleted"
                }
            }

            // 评论删除事件接收面 = 删除时点可见账号全集
            stack.eventRecipients("moment.comment_deleted", commentId)
                .shouldContainExactlyInAnyOrder(stack.accountA, stack.accountB)

            // 路径参数非法 UUID OCH-1007
            val badUuid = client.deleteComment(stack.tokenB, "not-a-uuid")
            badUuid.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(badUuid.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- 受众收窄立即失效（H18 / FR-MOM-014A 互动面） ----------

    @Test
    fun `audience narrowing revokes interaction immediately for former audience`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val momentId = stack.publish(client, stack.tokenA, """{"content":"先公开后收窄"}""")

            // 乙（联系人）先点赞评论成功
            client.like(stack.tokenB, momentId).status shouldBe HttpStatusCode.OK
            client.comment(stack.tokenB, momentId, "收窄前的评论").status shouldBe HttpStatusCode.OK

            // 收窄为仅自己：乙的后续互动立即失效（逐次鉴权按最新快照，无缓存）
            client.patchAudience(stack.tokenA, momentId)
            val narrowedLike = client.like(stack.tokenB, momentId)
            narrowedLike.status shouldBe HttpStatusCode.NotFound
            errorCode(narrowedLike.bodyAsText()) shouldBe "OCH-3002"

            // 已存在的点赞取消也被拒（requireVisible 先于业务语义判定，同形 404）
            val narrowedUnlike = client.unlike(stack.tokenB, momentId)
            narrowedUnlike.status shouldBe HttpStatusCode.NotFound
            errorCode(narrowedUnlike.bodyAsText()) shouldBe "OCH-3002"

            // 丙全程不可见：从未出现在任何互动事件接收面（通知与事件不泄漏 FR-MOM-015）
            stack.eventRecipients("moment.liked", momentId).let { recipients ->
                recipients.contains(stack.accountC) shouldBe false
            }
        }
    }

    private suspend fun HttpClient.patchAudience(token: String, momentId: String) {
        patch("/api/app/v1/moments/$momentId/audience") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "aud-${System.nanoTime()}")
            contentType(ContentType.Application.Json)
            setBody("""{"scope":"self_only"}""")
        }
    }
}
