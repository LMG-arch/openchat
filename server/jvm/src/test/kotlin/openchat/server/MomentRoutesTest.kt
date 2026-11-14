package openchat.server

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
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
import openchat.core.moment.MomentService
import openchat.core.moment.MomentServiceLimits
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * `/api/app/v1` 空间动态 HTTP 路由测试（T-P4-02 / FG-13 / CT-13 / FR-MOM-001—009 /
 * 012—014 / H18 / 附录 11）。
 *
 * 判据锚点：
 * - 发布三形态（FR-MOM-001）：纯文 / 纯图 / 图文，缺省受众全部联系人（FR-MOM-012）；
 *   空动态禁止与超限 OCH-1007；幂等重放返回首次结果、同键异参 OCH-4001（计划书 4.2）；
 * - 图片引用仅限作者自有 available 图片（D-A-073）：非自有 / 不存在同形 OCH-3001；
 *   超过 CFG-37 上限 OCH-1007；媒体段按 position 升序（FR-MOM-009）；
 * - 详情逐次鉴权（FR-MOM-013 / AC-06）：非受众 / 不存在 / 已删除同形 404 OCH-3002
 *   不暴露存在性；修改受众后按新快照重新鉴权（FR-MOM-014 / H18），audience_version
 *   递增可追溯，同快照幂等不产生空版本；
 * - 动态流 / 个人空间（FR-MOM-004 / 005）：发布时间倒序 keyset 游标分页不漏项不重复，
 *   无权限条目不返回不暴露存在性（FR-MOM-015）；
 * - 删除仅限作者（FR-MOM-006）：非作者 OCH-3001，重复删除幂等，行保留审计；
 * - 草稿（FR-MOM-008）：单行 upsert / 恢复 / 清除，无草稿 data 为 JSON null（附录 11）。
 */
class MomentRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val feedDefaultLimit = 10 // CFG-43（测试部署显式配置）
    private val maxLimit = 50 // CFG-40
    private val maxChars = 50 // CFG-36（测试收紧，守卫行为与生产同口径）
    private val maxImages = 2 // CFG-37（测试收紧）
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

    /** 一个已就绪的测试环境：种子身份、三个账号（甲—乙已建立关系、丙无关系）与各自设备会话。 */
    private inner class Stack {
        val db: SqliteDatabase
        val accountA: String
        val accountB: String
        val accountC: String
        val tokenA: String
        val tokenB: String
        val tokenC: String
        val media: MediaService
        val moments: MomentService
        val mediaDir: Path = Path.of("build", "test-data", "momentroutes-${System.nanoTime()}-media")
            .toAbsolutePath().also { Files.createDirectories(it) }

        init {
            val dir = Path.of("build", "test-data", "momentroutes-${System.nanoTime()}").toAbsolutePath()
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
            media = MediaService(db = db, mediaDir = mediaDir, limits = mediaLimits)
            moments = MomentService(
                db = db,
                limits = MomentServiceLimits(maxChars = maxChars, maxImages = maxImages),
                media = media,
            )
            // 动态受众派生授权回接（T-P4-03，与 Main 装配同口径）：媒体读取派生面
            // 追加动态可见性实时判定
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
                        feedDefaultLimit = feedDefaultLimit,
                        maxLimit = maxLimit,
                        sourceTagEnabled = true,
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

    private suspend fun HttpClient.publish(
        token: String?,
        body: String,
        idempotencyKey: String? = "mom-${System.nanoTime()}",
        version: String? = "v1",
    ): HttpResponse = post("/api/app/v1/moments") {
        token?.let { header(HttpHeaders.Authorization, it) }
        version?.let { header("X-Openchat-Api-Version", it) }
        idempotencyKey?.let { header("X-Openchat-Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.updateAudience(
        token: String,
        momentId: String,
        body: String,
        idempotencyKey: String = "aud-${System.nanoTime()}",
    ): HttpResponse = patch("/api/app/v1/moments/$momentId/audience") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.deleteMoment(
        token: String,
        momentId: String,
        idempotencyKey: String = "del-${System.nanoTime()}",
    ): HttpResponse = delete("/api/app/v1/moments/$momentId") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
    }

    private suspend fun HttpClient.get(
        path: String,
        token: String?,
        version: String? = "v1",
    ): HttpResponse = get(path) {
        token?.let { header(HttpHeaders.Authorization, it) }
        version?.let { header("X-Openchat-Api-Version", it) }
    }

    private suspend fun HttpClient.saveDraft(
        token: String,
        body: String,
        idempotencyKey: String = "draft-${System.nanoTime()}",
    ): HttpResponse = post("/api/app/v1/moment_drafts") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String): JsonElement = Json.parseToJsonElement(body).jsonObject["data"]!!

    private fun metaOf(body: String) = Json.parseToJsonElement(body).jsonObject["meta"]!!.jsonObject

    // ---------- 发布（FR-MOM-001 / 003 / 012 / 计划书 4.2 幂等） ----------

    @Test
    fun `publish text moment defaults to all contacts and replays idempotently`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val first = client.publish(stack.tokenA, """{"content":"第一条动态"}""").bodyAsText()
            val data = dataOf(first).jsonObject
            data["moment_id"]!!.jsonPrimitive.content.shouldNotBeNull()
            data["content"]!!.jsonPrimitive.content shouldBe "第一条动态"
            // 缺省受众全部联系人（FR-MOM-012 默认值由接口装配层落实），初始快照版本 1
            data["audience_scope"]!!.jsonPrimitive.content shouldBe "all_contacts"
            data["audience_version"]!!.jsonPrimitive.content.toLong() shouldBe 1L
            data["media"]!!.jsonArray shouldHaveSize 0
            data["source"]!!.jsonPrimitive.content shouldBe "app"

            // 同键同参重放：返回首次结果，不产生第二条动态
            val replayKey = "fixed-moment-key"
            val firstReplay =
                client.publish(stack.tokenA, """{"content":"重放正文"}""", idempotencyKey = replayKey)
            val secondReplay =
                client.publish(stack.tokenA, """{"content":"重放正文"}""", idempotencyKey = replayKey)
            val replayId = dataOf(firstReplay.bodyAsText()).jsonObject["moment_id"]!!.jsonPrimitive.content
            dataOf(secondReplay.bodyAsText()).jsonObject["moment_id"]!!.jsonPrimitive.content shouldBe replayId

            // 同键异参：OCH-4001，不执行第二次写入
            val conflict =
                client.publish(stack.tokenA, """{"content":"不同正文"}""", idempotencyKey = replayKey)
            conflict.status shouldBe HttpStatusCode.Conflict
            errorCode(conflict.bodyAsText()) shouldBe "OCH-4001"
        }
    }

    @Test
    fun `publish rejects empty moment missing gates and invalid path uuid`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 空动态禁止：正文与图片至少其一非空（FR-MOM-001，OCH-1007）
            val empty = client.publish(stack.tokenA, "{}")
            empty.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(empty.bodyAsText()) shouldBe "OCH-1007"

            // 幂等键缺失 OCH-1002（写路由一律走标准写管线）
            val noKey = client.publish(stack.tokenA, """{"content":"你好"}""", idempotencyKey = null)
            noKey.status shouldBe HttpStatusCode.BadRequest
            errorCode(noKey.bodyAsText()) shouldBe "OCH-1002"

            // 未认证 OCH-2001 / 版本门 OCH-4003
            val unauthenticated = client.publish(null, """{"content":"你好"}""")
            unauthenticated.status shouldBe HttpStatusCode.Unauthorized
            errorCode(unauthenticated.bodyAsText()) shouldBe "OCH-2001"
            val noVersion = client.publish(stack.tokenA, """{"content":"你好"}""", version = null)
            noVersion.status shouldBe HttpStatusCode.Conflict
            errorCode(noVersion.bodyAsText()) shouldBe "OCH-4003"

            // 路径参数 moment_id 非法 UUID OCH-1007
            val badUuid = client.get("/api/app/v1/moments/not-a-uuid", stack.tokenA)
            badUuid.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(badUuid.bodyAsText()) shouldBe "OCH-1007"

            // 查询参数未登记 OCH-1005（手册 2.6）
            val unregistered = client.get("/api/app/v1/moments?foo=1", stack.tokenA)
            unregistered.status shouldBe HttpStatusCode.BadRequest
            errorCode(unregistered.bodyAsText()) shouldBe "OCH-1005"

            // limit 超 CFG-40 OCH-1004
            val overLimit = client.get("/api/app/v1/moments?limit=999", stack.tokenA)
            overLimit.status shouldBe HttpStatusCode.BadRequest
            errorCode(overLimit.bodyAsText()) shouldBe "OCH-1004"

            // 正文超 CFG-36 上限 OCH-1007（测试收紧为 50）
            val tooLong = client.publish(stack.tokenA, """{"content":"${"长".repeat(maxChars + 1)}"}""")
            tooLong.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(tooLong.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    @Test
    fun `publish pure image moment carries ordered media refs and guards ownership`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 纯图动态（FR-MOM-001 三形态之二）：media 段按 position 升序（FR-MOM-009 / 附录 F）
            val mine1 = stack.uploadImage(stack.accountA)
            val mine2 = stack.uploadImage(stack.accountA)
            val body = client.publish(
                stack.tokenA,
                """{"media_ids":["$mine1","$mine2"]}""",
            ).bodyAsText()
            val data = dataOf(body).jsonObject
            data["content"]!!.jsonPrimitive.content shouldBe ""
            val mediaRefs = data["media"]!!.jsonArray
            mediaRefs shouldHaveSize 2
            mediaRefs[0].jsonObject["media_id"]!!.jsonPrimitive.content shouldBe mine1
            mediaRefs[0].jsonObject["position"]!!.jsonPrimitive.content.toLong() shouldBe 0L
            mediaRefs[1].jsonObject["media_id"]!!.jsonPrimitive.content shouldBe mine2
            mediaRefs[1].jsonObject["position"]!!.jsonPrimitive.content.toLong() shouldBe 1L

            // 引用他人图片 OCH-3001（仅作者自有 available 图片，D-A-073）
            val foreign = stack.uploadImage(stack.accountB)
            val stolen = client.publish(stack.tokenA, """{"media_ids":["$foreign"]}""")
            stolen.status shouldBe HttpStatusCode.Forbidden
            errorCode(stolen.bodyAsText()) shouldBe "OCH-3001"

            // 引用不存在媒体同形 OCH-3001（不暴露存在性）
            val missing = client.publish(
                stack.tokenA,
                """{"media_ids":["01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000"]}""",
            )
            missing.status shouldBe HttpStatusCode.Forbidden
            errorCode(missing.bodyAsText()) shouldBe "OCH-3001"

            // 超 CFG-37 上限（测试收紧为 2）OCH-1007
            val third = stack.uploadImage(stack.accountA)
            val tooMany = client.publish(
                stack.tokenA,
                """{"media_ids":["$mine1","$mine2","$third"]}""",
            )
            tooMany.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(tooMany.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- 详情逐次鉴权（FR-MOM-013 / AC-06 同形 404） ----------

    @Test
    fun `detail is same shape 404 for non audience missing and deleted moments`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val published = client.publish(
                stack.tokenA,
                """{"content":"指定乙可见","audience":{"scope":"specified","target_account_ids":["${stack.accountB}"]}}""",
            ).bodyAsText()
            val momentId = dataOf(published).jsonObject["moment_id"]!!.jsonPrimitive.content

            // 受众内可见（FR-MOM-013）
            val visible = client.get("/api/app/v1/moments/$momentId", stack.tokenB)
            visible.status shouldBe HttpStatusCode.OK
            dataOf(visible.bodyAsText()).jsonObject["moment_id"]!!.jsonPrimitive.content shouldBe momentId

            // 非受众（丙无关系亦不在指定清单）→ 404 OCH-3002
            val hidden = client.get("/api/app/v1/moments/$momentId", stack.tokenC)
            hidden.status shouldBe HttpStatusCode.NotFound
            errorCode(hidden.bodyAsText()) shouldBe "OCH-3002"

            // 不存在（合法 UUID v7）同形 404 OCH-3002，不暴露存在性
            val missing = client.get(
                "/api/app/v1/moments/01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000",
                stack.tokenC,
            )
            missing.status shouldBe HttpStatusCode.NotFound
            errorCode(missing.bodyAsText()) shouldBe "OCH-3002"
            hidden.bodyAsText().shouldContain(errorCode(missing.bodyAsText()))

            // 作者删除后所有人（含作者）同形 404（status != active 不暴露存在性）
            client.deleteMoment(stack.tokenA, momentId)
            val afterDeleteByAuthor = client.get("/api/app/v1/moments/$momentId", stack.tokenA)
            afterDeleteByAuthor.status shouldBe HttpStatusCode.NotFound
            errorCode(afterDeleteByAuthor.bodyAsText()) shouldBe "OCH-3002"
        }
    }

    // ---------- 修改受众（FR-MOM-014 / H18 新版本快照重新鉴权） ----------

    @Test
    fun `audience update reauths by new snapshot increments version and is idempotent`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val momentId = dataOf(
                client.publish(stack.tokenA, """{"content":"受众演进"}""").bodyAsText(),
            ).jsonObject["moment_id"]!!.jsonPrimitive.content

            // 乙（联系人）初版可见
            client.get("/api/app/v1/moments/$momentId", stack.tokenB).status shouldBe HttpStatusCode.OK

            // 收窄为仅自己：新版本快照保存，audience_version 递增可追溯（H18）
            val narrowed = client.updateAudience(stack.tokenA, momentId, """{"scope":"self_only"}""")
            narrowed.status shouldBe HttpStatusCode.OK
            val narrowedData = dataOf(narrowed.bodyAsText()).jsonObject
            narrowedData["audience_scope"]!!.jsonPrimitive.content shouldBe "self_only"
            narrowedData["audience_version"]!!.jsonPrimitive.content.toLong() shouldBe 2L

            // 修改受众后重新鉴权：乙按新快照立即不可见（FR-MOM-014）
            val reauth = client.get("/api/app/v1/moments/$momentId", stack.tokenB)
            reauth.status shouldBe HttpStatusCode.NotFound
            errorCode(reauth.bodyAsText()) shouldBe "OCH-3002"

            // 与最新快照一致的修改幂等返回，不产生空版本
            val again = client.updateAudience(stack.tokenA, momentId, """{"scope":"self_only"}""")
            again.status shouldBe HttpStatusCode.OK
            dataOf(again.bodyAsText()).jsonObject["audience_version"]!!.jsonPrimitive.content.toLong() shouldBe 2L

            // 非作者修改 OCH-3001（仅限作者本人）
            val notAuthor = client.updateAudience(stack.tokenB, momentId, """{"scope":"all_contacts"}""")
            notAuthor.status shouldBe HttpStatusCode.Forbidden
            errorCode(notAuthor.bodyAsText()) shouldBe "OCH-3001"
        }
    }

    // ---------- 动态流 / 个人空间（FR-MOM-004 / 005 / 015） ----------

    @Test
    fun `feed pages by keyset cursor and hides non visible entries`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 甲发 3 条（缺省全部联系人）；丙发 1 条——乙丙、丙甲均无关系
            val aIds = (1..3).map { index ->
                dataOf(
                    client.publish(stack.tokenA, """{"content":"甲的动态$index"}""").bodyAsText(),
                ).jsonObject["moment_id"]!!.jsonPrimitive.content
            }
            client.publish(stack.tokenC, """{"content":"丙的动态"}""")

            // 乙的动态流只有甲的 3 条（丙的 all_contacts 对非联系人不可见，无权限条目不返回）
            val page1 = client.get("/api/app/v1/moments?limit=2", stack.tokenB).bodyAsText()
            val meta1 = metaOf(page1)
            meta1["has_more"]!!.jsonPrimitive.content.toBoolean() shouldBe true
            val nextCursor = meta1["next_cursor"]!!.jsonPrimitive.content
            val page1Ids = Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(page1)
                .map { it.groupValues[1] }.toList()
            page1Ids shouldHaveSize 2
            page1Ids.forEach { id ->
                if (!aIds.contains(id)) error("动态流出现非甲的条目: $id")
            }

            val page2 = client.get("/api/app/v1/moments?limit=2&cursor=$nextCursor", stack.tokenB)
            val meta2 = metaOf(page2.bodyAsText())
            meta2["has_more"]!!.jsonPrimitive.content.toBoolean() shouldBe false
            val page2Ids = Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(page2.bodyAsText())
                .map { it.groupValues[1] }.toList()
            // 两页拼接 = 甲的全部 3 条，倒序无重复（不漏项、不重复）
            (page1Ids + page2Ids).toSet() shouldBe aIds.toSet()
            (page1Ids + page2Ids) shouldHaveSize 3

            // 丙的动态流只见自己 1 条——甲的动态对非联系人不可见（FR-MOM-015 不泄漏）
            val cFeed = client.get("/api/app/v1/moments", stack.tokenC).bodyAsText()
            val cIds = Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(cFeed)
                .map { it.groupValues[1] }.toList()
            cIds shouldHaveSize 1

            // 伪造游标 OCH-4004
            val forged = client.get("/api/app/v1/moments?cursor=forged", stack.tokenB)
            forged.status shouldBe HttpStatusCode.Conflict
            errorCode(forged.bodyAsText()) shouldBe "OCH-4004"
        }
    }

    @Test
    fun `personal space lists per viewer without exposing hidden entries`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 甲：2 条全部联系人 + 1 条指定丙
            repeat(2) { index -> client.publish(stack.tokenA, """{"content":"公开$index"}""") }
            client.publish(
                stack.tokenA,
                """{"content":"指定丙","audience":{"scope":"specified","target_account_ids":["${stack.accountC}"]}}""",
            )

            // 作者本人：3 条全见（FR-MOM-005）
            val own = client.get("/api/app/v1/accounts/${stack.accountA}/moments", stack.tokenA).bodyAsText()
            Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(own).toList() shouldHaveSize 3

            // 乙（联系人）：2 条公开可见，指定丙的 1 条不返回不暴露（FR-MOM-015）
            val byB = client.get("/api/app/v1/accounts/${stack.accountA}/moments", stack.tokenB).bodyAsText()
            Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(byB).toList() shouldHaveSize 2

            // 丙（非联系人但被指定）：只见指定 1 条
            val byC = client.get("/api/app/v1/accounts/${stack.accountA}/moments", stack.tokenC).bodyAsText()
            Regex("\"moment_id\":\"([0-9a-f-]{36})\"").findAll(byC).toList() shouldHaveSize 1
            byC.shouldContain("指定丙")

            // 路径参数 account_id 非法 UUID OCH-1007
            val badUuid = client.get("/api/app/v1/accounts/not-a-uuid/moments", stack.tokenA)
            badUuid.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(badUuid.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- 删除（FR-MOM-006 仅作者 / 行保留审计） ----------

    @Test
    fun `delete is author only idempotent and retains the row for audit`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val momentId = dataOf(
                client.publish(stack.tokenA, """{"content":"待删"}""").bodyAsText(),
            ).jsonObject["moment_id"]!!.jsonPrimitive.content

            // 非作者删除 OCH-3001，零状态变更
            val notAuthor = client.deleteMoment(stack.tokenB, momentId)
            notAuthor.status shouldBe HttpStatusCode.Forbidden
            errorCode(notAuthor.bodyAsText()) shouldBe "OCH-3001"
            stack.moments.momentById(momentId)!!.status shouldBe "active"

            // 作者删除成功；重复删除幂等成功（媒体域 delete 幂等先例）
            val first = client.deleteMoment(stack.tokenA, momentId)
            first.status shouldBe HttpStatusCode.OK
            val second = client.deleteMoment(stack.tokenA, momentId)
            second.status shouldBe HttpStatusCode.OK

            // 行保留审计（FR-MOM-006）：status=deleted 行仍在库
            stack.moments.momentById(momentId)!!.status shouldBe "deleted"
        }
    }

    // ---------- 动态图片受众派生授权（T-P4-03 / H18 媒体面 / AC-06） ----------

    @Test
    fun `moment image content readable by audience via media routes and revoked immediately`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val image = stack.uploadImage(stack.accountA)
            val bytes = pngBytes(1, 1)
            val sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            val momentId = dataOf(
                client.publish(
                    stack.tokenA,
                    """{"media_ids":["$image"],"audience":{"scope":"specified","target_account_ids":["${stack.accountB}"]}}""",
                ).bodyAsText(),
            ).jsonObject["moment_id"]!!.jsonPrimitive.content

            // 受众乙经媒体路由读取动态图片内容：200 + 逐字节一致 + 校验值头（FR-MED-005）
            val ok = client.get("/api/app/v1/media/$image/content", stack.tokenB)
            ok.status shouldBe HttpStatusCode.OK
            ok.bodyAsBytes().toList() shouldBe bytes.toList()
            ok.headers["X-Openchat-Media-Sha256"] shouldBe sha256

            // 元数据读取同口径放行
            client.get("/api/app/v1/media/$image", stack.tokenB).status shouldBe HttpStatusCode.OK

            // 非受众丙（直接资源 ID）同形 OCH-3001 403，不暴露存在性（AC-06 判据）
            val denied = client.get("/api/app/v1/media/$image/content", stack.tokenC)
            denied.status shouldBe HttpStatusCode.Forbidden
            errorCode(denied.bodyAsText()) shouldBe "OCH-3001"

            // 受众收窄为仅自己：受众成员立即不可读（H18 修改受众重新鉴权，无缓存派生）
            client.updateAudience(stack.tokenA, momentId, """{"scope":"self_only"}""")
            val revoked = client.get("/api/app/v1/media/$image/content", stack.tokenB)
            revoked.status shouldBe HttpStatusCode.Forbidden
            errorCode(revoked.bodyAsText()) shouldBe "OCH-3001"
            client.get("/api/app/v1/media/$image", stack.tokenB).status shouldBe HttpStatusCode.Forbidden
        }
    }

    // ---------- 草稿（FR-MOM-008 / 附录 11 Draft 单行 upsert） ----------

    @Test
    fun `draft upsert restore and clear with null data when absent`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 无草稿：data 为 JSON null（手册 2.4 data 允许 null）
            val absent = client.get("/api/app/v1/moment_drafts", stack.tokenA)
            absent.status shouldBe HttpStatusCode.OK
            dataOf(absent.bodyAsText()).toString() shouldBe "null"

            // 保存草稿
            val saved = client.saveDraft(stack.tokenA, """{"content":"草稿一"}""")
            saved.status shouldBe HttpStatusCode.OK
            dataOf(saved.bodyAsText()).jsonObject["content"]!!.jsonPrimitive.content shouldBe "草稿一"

            // 覆盖式 upsert：仍是单行（附录 11 按所有者单行）
            val overwritten = client.saveDraft(stack.tokenA, """{"content":"草稿二"}""")
            overwritten.status shouldBe HttpStatusCode.OK
            dataOf(overwritten.bodyAsText()).jsonObject["content"]!!.jsonPrimitive.content shouldBe "草稿二"
            stack.db.connection.prepareStatement(
                "SELECT COUNT(*) FROM moment_draft WHERE owner_account_id = ?",
            ).use { statement ->
                statement.setString(1, stack.accountA)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getLong(1) shouldBe 1L
                }
            }

            // 草稿按调用账号隔离：乙恢复自己的草稿不受甲影响
            val absentB = client.get("/api/app/v1/moment_drafts", stack.tokenB)
            dataOf(absentB.bodyAsText()).toString() shouldBe "null"

            // 空草稿禁止 / 超上限禁止 OCH-1007（与发布同口径）
            val empty = client.saveDraft(stack.tokenA, "{}")
            empty.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(empty.bodyAsText()) shouldBe "OCH-1007"
            val tooLong = client.saveDraft(stack.tokenA, """{"content":"${"长".repeat(maxChars + 1)}"}""")
            tooLong.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(tooLong.bodyAsText()) shouldBe "OCH-1007"

            // 清除草稿：data 恒 null；再恢复为 null
            val cleared = client.delete("/api/app/v1/moment_drafts") {
                header(HttpHeaders.Authorization, stack.tokenA)
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", "clear-${System.nanoTime()}")
            }
            cleared.status shouldBe HttpStatusCode.OK
            dataOf(cleared.bodyAsText()).toString() shouldBe "null"
            val afterClear = client.get("/api/app/v1/moment_drafts", stack.tokenA)
            dataOf(afterClear.bodyAsText()).toString() shouldBe "null"
        }
    }
}
