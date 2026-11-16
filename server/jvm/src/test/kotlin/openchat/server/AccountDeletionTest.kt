package openchat.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.model.Source
import openchat.core.account.AccountDeletionService
import openchat.core.account.AccountPresenceService
import openchat.core.account.AccountService
import openchat.core.account.AccountStatus
import openchat.core.account.ActorType
import openchat.core.account.PresenceState
import openchat.core.account.PushTokenService
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.ConversationService
import openchat.core.event.EventService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.infra.wire
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.message.MessageService
import openchat.core.moment.MomentAudienceScope
import openchat.core.moment.MomentAudienceSpec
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
import java.time.Instant

/**
 * 账号自助注销验收（T-P6-07 / FG-05 / CT-05 / CT-21 / H15 / AC-36 /
 * FR-STS-003 / FR-STS-004 / FR-ACC-016 / CFG-29 / 13.7 / 附录 K / D-A-112—116）。
 *
 * 判据锚点：
 * - **不强制真人二次确认**（FR-STS-003）：二次确认是机器可校验的**一次性凭证**（第一步签发、
 *   第二步消费），不是人工审批；App 面与 Agent 面四条能力同一实现（CT-21）；
 * - **冷却期可撤销**（AC-36 / CFG-29）：申请后账号仍在库、数据一条不删，`GET` 显示 cooling +
 *   剩余秒数；`DELETE` 撤销后回到 none，数据仍完整；
 * - **幂等二次确认**（H15）：同一凭证第二次提交 OCH-1007；冷却中重复申请 OCH-4002（409）；
 * - **到期未撤销即完成**（D-A-113）：冷却到期后 `completeDue` 幂等完成——`account.status` →
 *   `deactivated` 终态、凭证与会话全吊销、按 D-A-114 清理账号自有数据、发射
 *   `account.deletion_completed`（既有登记类型，零新增事件）；
 * - **强审计留痕**（FR-STS-004）：注销行 / 确认行都带 source 与 credential_id；
 *   `api_request` 审计行逐条在场；
 * - **路径不带 account_id**：四条能力只能作用于调用者自身（SEC-012 / SEC-015）。
 */
class AccountDeletionTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"

    /** CFG-29 测试取值：冷却 3600 秒（真实值 86400 在部署配置里；语义与判据不受取值影响）。 */
    private val cooldownSeconds = 3600L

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

    private inner class Stack {
        val db: SqliteDatabase
        val accountA: String
        val accountB: String
        val tokenA: String
        val tokenB: String
        val agentTokenA: String
        val deletions: AccountDeletionService

        init {
            val dir = Path.of("build", "test-data", "accountdeletion-${System.nanoTime()}").toAbsolutePath()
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
            accountB = accounts.create(ActorType.AI, RegisterChannel.AGENT, "乙").accountId
            tokenA = issueSession(accountA)
            tokenB = issueSession(accountB)
            agentTokenA = AgentCredentialService(db).issue(
                accountA, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            deletions = AccountDeletionService(db = db, cooldownSeconds = cooldownSeconds)
        }

        private fun issueSession(accountId: String): String {
            seq += 1
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "deletion-device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val sessions = DeviceSessionService(db)
            val credentials = AgentCredentialService(db)
            val authResolver = CallerAuthResolver(credentials, sessions)
            val agentResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            test.application {
                routing {
                    accountDeletionAppV1(
                        db = db,
                        deletions = deletions,
                        pipeline = newPipeline(authResolver, rateLimiter),
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                    )
                    accountDeletionAgentV1(
                        db = db,
                        deletions = deletions,
                        pipeline = newPipeline(agentResolver, rateLimiter),
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                    )
                }
            }
            return test.createClient { }
        }

        private fun newPipeline(authResolver: CallerAuthResolver, rateLimiter: RateLimiter) =
            WritePipeline(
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

        /** 直接以标准写管线形态发一条消息（不走 HTTP，隔离注销路由与消息面）。 */
        fun sendDirect(senderAccountId: String, recipientAccountId: String, text: String): String {
            RelationService(db).establish(senderAccountId, recipientAccountId)
            val conversation = ConversationService(db).ensureDirect(senderAccountId, recipientAccountId)
            return db.transaction { connection ->
                val serverSeq = ServerSequenceAllocator.next(connection, UtcClock.now())
                MessageService(db).sendText(
                    connection = connection,
                    conversationId = conversation.conversationId,
                    senderAccountId = senderAccountId,
                    content = text,
                    serverSeq = serverSeq,
                    source = Source.APP,
                    credentialId = null,
                ).messageId
            }
        }

        fun media(): MediaService = MediaService(
            db = db,
            mediaDir = db.dataRoot.mediaDir,
            limits = MediaServiceLimits(
                maxFileBytes = 20L * 1024 * 1024,
                maxVoiceSeconds = 300,
                storageBytesPerAccount = 100L * 1024 * 1024,
            ),
        )

        /** 直接在写事务内完成两步上传，返回媒体 ID（隔离媒体路由，只验注销清理）。 */
        fun uploadImage(ownerAccountId: String): String {
            val content = pngBytes(4, 4)
            return db.transaction { connection ->
                val media = media()
                val asset = media.requestUpload(
                    connection = connection,
                    ownerAccountId = ownerAccountId,
                    mediaType = "image",
                    format = "png",
                    byteSize = content.size.toLong(),
                    width = 4,
                    height = 4,
                    durationMs = null,
                    source = Source.APP,
                    credentialId = null,
                )
                media.completeUpload(
                    connection = connection,
                    mediaId = asset.mediaId,
                    requesterAccountId = ownerAccountId,
                    content = content,
                    source = Source.APP,
                    credentialId = null,
                ).mediaId
            }
        }

        fun publishMoment(authorAccountId: String): String =
            db.transaction { connection ->
                MomentService(
                    db = db,
                    limits = MomentServiceLimits(maxChars = 2000, maxImages = 9),
                    media = media(),
                ).publish(
                    connection = connection,
                    authorAccountId = authorAccountId,
                    content = "注销前的动态",
                    mediaIds = emptyList(),
                    audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
                    source = Source.APP,
                    credentialId = null,
                ).momentId
            }

        fun rowCount(sql: String, vararg params: String): Long =
            db.connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setString(index + 1, value) }
                statement.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.issueConfirmation(
        token: String,
        base: String = "/api/app/v1",
        idempotencyKey: String = "conf-${System.nanoTime()}",
    ): HttpResponse = post("$base/accounts/deletion/confirmation") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
    }

    private suspend fun HttpClient.requestDeletion(
        token: String,
        confirmationToken: String,
        base: String = "/api/app/v1",
        idempotencyKey: String = "req-${System.nanoTime()}",
    ): HttpResponse = post("$base/accounts/deletion") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"confirmation_token":"$confirmationToken"}""")
    }

    private suspend fun HttpClient.cancelDeletion(
        token: String,
        base: String = "/api/app/v1",
        idempotencyKey: String = "cancel-${System.nanoTime()}",
    ): HttpResponse = delete("$base/accounts/deletion") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
    }

    private suspend fun HttpClient.readDeletion(
        token: String,
        base: String = "/api/app/v1",
        version: String? = "v1",
    ): HttpResponse = get("$base/accounts/deletion") {
        header(HttpHeaders.Authorization, token)
        version?.let { header("X-Openchat-Api-Version", it) }
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun field(body: String, name: String): String =
        dataOf(body)[name]!!.jsonPrimitive.content

    /** 最小合法 PNG（8 字节签名 + IHDR 宽高，33 字节）。 */
    private fun pngBytes(width: Long, height: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf((width shr 24).toByte(), (width shr 16).toByte(), (width shr 8).toByte(), width.toByte()))
        out.write(byteArrayOf((height shr 24).toByte(), (height shr 16).toByte(), (height shr 8).toByte(), height.toByte()))
        out.write(byteArrayOf(0x08, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        return out.toByteArray()
    }

    // ---------- ① 两步流程 + 事件与来源（FR-STS-004 / H15） ----------

    @Test
    fun `confirmation then request enters cooldown without deleting anything and emits started event`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 前置：有关系的对方、消息、动态 —— 冷却期一条都不能少
            val messageId = stack.sendDirect(stack.accountB, stack.accountA, "冷却前")
            val momentId = stack.publishMoment(stack.accountA)
            val beforeCounts = mutableMapOf(
                "message" to stack.rowCount("SELECT COUNT(*) FROM message"),
                "moment" to stack.rowCount("SELECT COUNT(*) FROM moment"),
                "relation" to stack.rowCount("SELECT COUNT(*) FROM relation"),
            )

            // 初始无进行中注销：status = none（读面同时下不可恢复提示）
            val initial = client.readDeletion(stack.tokenA)
            initial.status shouldBe HttpStatusCode.OK
            field(initial.bodyAsText(), "status") shouldBe "none"
            dataOf(initial.bodyAsText())["irreversible_notice"]!!.jsonPrimitive.content
                .shouldContain("不可恢复")

            // 第一步：签发一次性确认凭证（明文只在此返回一次）
            val issued = client.issueConfirmation(stack.tokenA)
            issued.status shouldBe HttpStatusCode.OK
            val confirmationToken = field(issued.bodyAsText(), "confirmation_token")
            confirmationToken.length shouldBe 64
            field(issued.bodyAsText(), "expires_at").isNotBlank() shouldBe true
            val scope = dataOf(issued.bodyAsText())["affected_scope"]!!.jsonArray.size
            (scope >= 1) shouldBe true

            // 库内只存摘要：明文不得落库（SEC-020 防凭证被截获后重放）
            stack.rowCount(
                "SELECT COUNT(*) FROM account_deletion_confirmation WHERE token_hash = ?",
                confirmationToken,
            ) shouldBe 0L
            stack.rowCount(
                "SELECT COUNT(*) FROM account_deletion_confirmation WHERE token_hash = ?",
                AccountDeletionService.sha256Hex(confirmationToken),
            ) shouldBe 1L

            // 第二步：凭凭证正式申请 → 进入冷却期
            val requested = client.requestDeletion(stack.tokenA, confirmationToken)
            requested.status shouldBe HttpStatusCode.OK
            field(requested.bodyAsText(), "status") shouldBe "cooling"
            field(requested.bodyAsText(), "cooldown_seconds") shouldBe cooldownSeconds.toString()
            (field(requested.bodyAsText(), "remaining_seconds").toLong() > 0) shouldBe true

            // 冷却期：账号仍 active（撤销无需回退状态，D-A-116），数据一条不删
            AccountService(stack.db).byId(stack.accountA).status shouldBe AccountStatus.ACTIVE
            stack.rowCount("SELECT COUNT(*) FROM message") shouldBe beforeCounts["message"]
            stack.rowCount("SELECT COUNT(*) FROM moment") shouldBe beforeCounts["moment"]
            stack.rowCount("SELECT COUNT(*) FROM relation") shouldBe beforeCounts["relation"]
            stack.rowCount("SELECT COUNT(*) FROM message WHERE message_id = ?", messageId) shouldBe 1L
            stack.rowCount("SELECT COUNT(*) FROM moment WHERE moment_id = ?", momentId) shouldBe 1L

            // 事件 account.deletion_started（既有登记类型）：接收面 = 账号自身，载荷含冷却快照
            val events = EventService(stack.db).eventsAfter(stack.accountA, 0, 200)
                .filter { it.eventType == "account.deletion_started" }
            events.size shouldBe 1
            events.single().recipientAccountId shouldBe stack.accountA
            events.single().actorAccountId shouldBe stack.accountA
            events.single().source.wire() shouldBe "app"
            events.single().resourceType shouldBe "account"
            val payload = Json.parseToJsonElement(events.single().payload!!).jsonObject
            payload["account_id"]!!.jsonPrimitive.content shouldBe stack.accountA
            payload["cooldown_seconds"]!!.jsonPrimitive.content shouldBe cooldownSeconds.toString()
            payload["source"]!!.jsonPrimitive.content shouldBe "app"

            // 强审计：注销行带 source / credential_id；写入经标准写管线留审计行
            stack.db.connection.prepareStatement(
                "SELECT source, credential_id FROM account_deletion WHERE account_id = ?",
            ).use { statement ->
                statement.setString(1, stack.accountA)
                statement.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    rs.getString("source") shouldBe "app"
                    rs.getString("credential_id").isNotBlank() shouldBe true
                }
            }
            stack.rowCount(
                "SELECT COUNT(*) FROM api_request WHERE endpoint = 'POST /api/app/v1/accounts/deletion'",
            ) shouldBe 1L
        }
    }

    // ---------- ② 幂等二次确认 / 冷却中重复申请 / 凭证一次性 ----------

    @Test
    fun `confirmation token is single use and cooldown rejects duplicate request`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val token = field(client.issueConfirmation(stack.tokenA).bodyAsText(), "confirmation_token")
            client.requestDeletion(stack.tokenA, token, idempotencyKey = "dup-first")
                .status shouldBe HttpStatusCode.OK

            // 凭证已被消费：库内 consumed_at 已写（一次性，H15——不是布尔 confirm 标记）
            stack.rowCount(
                "SELECT COUNT(*) FROM account_deletion_confirmation WHERE account_id = ? " +
                    "AND consumed_at IS NOT NULL",
                stack.accountA,
            ) shouldBe 1L

            // 冷却期内用同一凭证重放：冷却中优先（OCH-4002／409，可撤销），不产生第二条注销事实
            val reused = client.requestDeletion(stack.tokenA, token, idempotencyKey = "dup-second")
            reused.status shouldBe HttpStatusCode.Conflict
            errorCode(reused.bodyAsText()) shouldBe "OCH-4002"

            // 冷却期内重新签发凭证并再次申请：仍是 OCH-4002——不因新凭证跳过冷却
            val second = field(client.issueConfirmation(stack.tokenA).bodyAsText(), "confirmation_token")
            val again = client.requestDeletion(stack.tokenA, second, idempotencyKey = "dup-third")
            again.status shouldBe HttpStatusCode.Conflict
            errorCode(again.bodyAsText()) shouldBe "OCH-4002"

            // 冷却行仍只有一条，且只发射过一次 account.deletion_started
            stack.rowCount(
                "SELECT COUNT(*) FROM account_deletion WHERE account_id = ?", stack.accountA,
            ) shouldBe 1L
            EventService(stack.db).eventsAfter(stack.accountA, 0, 200)
                .count { it.eventType == "account.deletion_started" } shouldBe 1

            // 撤销后旧凭证彻底失效：不得凭撤销前的凭证重新进入冷却（OCH-1007／422）
            client.cancelDeletion(stack.tokenA, idempotencyKey = "dup-cancel").status shouldBe HttpStatusCode.OK
            val afterCancel = client.requestDeletion(stack.tokenA, token, idempotencyKey = "dup-after-cancel")
            afterCancel.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(afterCancel.bodyAsText()) shouldBe "OCH-1007"

            // 伪造凭证（格式合法但未签发）→ 同形 OCH-1007，不暴露是哪一种不匹配
            val forged = "0".repeat(64)
            val forgedResponse = client.requestDeletion(stack.tokenA, forged, idempotencyKey = "dup-forged")
            forgedResponse.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(forgedResponse.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- ③ 冷却期可撤销（AC-36） ----------

    @Test
    fun `cancel during cooldown returns to none and keeps all data`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val messageId = stack.sendDirect(stack.accountB, stack.accountA, "撤销前")
            val momentId = stack.publishMoment(stack.accountA)
            val before = mutableMapOf(
                "message" to stack.rowCount("SELECT COUNT(*) FROM message"),
                "moment" to stack.rowCount("SELECT COUNT(*) FROM moment"),
                "relation" to stack.rowCount("SELECT COUNT(*) FROM relation"),
                "account_profile" to stack.rowCount("SELECT COUNT(*) FROM account_profile"),
            )

            val token = field(client.issueConfirmation(stack.tokenA).bodyAsText(), "confirmation_token")
            client.requestDeletion(stack.tokenA, token).status shouldBe HttpStatusCode.OK
            field(client.readDeletion(stack.tokenA).bodyAsText(), "status") shouldBe "cooling"

            // 撤销：回到 none，数据逐表零变化
            val cancelled = client.cancelDeletion(stack.tokenA)
            cancelled.status shouldBe HttpStatusCode.OK
            field(cancelled.bodyAsText(), "status") shouldBe "none"
            field(client.readDeletion(stack.tokenA).bodyAsText(), "status") shouldBe "none"
            AccountService(stack.db).byId(stack.accountA).status shouldBe AccountStatus.ACTIVE

            before.forEach { (table, count) ->
                stack.rowCount("SELECT COUNT(*) FROM $table") shouldBe count
            }
            stack.rowCount("SELECT COUNT(*) FROM message WHERE message_id = ?", messageId) shouldBe 1L
            stack.rowCount("SELECT COUNT(*) FROM moment WHERE moment_id = ?", momentId) shouldBe 1L

            // 撤销后旧凭证作废：再用它申请 → OCH-1007（不得凭撤销前的凭证重新进入冷却）
            val reused = client.requestDeletion(stack.tokenA, token, idempotencyKey = "after-cancel")
            reused.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(reused.bodyAsText()) shouldBe "OCH-1007"

            // 无进行中申请时再次撤销：OCH-3001（不存在同形，不暴露申请历史）
            val cancelAgain = client.cancelDeletion(stack.tokenA, idempotencyKey = "cancel-again")
            cancelAgain.status shouldBe HttpStatusCode.Forbidden
            errorCode(cancelAgain.bodyAsText()) shouldBe "OCH-3001"

            // 撤销后还能重新走完整流程（可恢复，AC-36）
            val fresh = field(client.issueConfirmation(stack.tokenA).bodyAsText(), "confirmation_token")
            client.requestDeletion(stack.tokenA, fresh, idempotencyKey = "re-request")
                .status shouldBe HttpStatusCode.OK
            field(client.readDeletion(stack.tokenA).bodyAsText(), "status") shouldBe "cooling"
        }
    }

    // ---------- ④ 到期完成：终态 + 全吊销 + 数据删除规则 + 完成事件（DoD / D-A-114） ----------

    @Test
    fun `completion at cooldown end revokes credentials sessions and purges owned data`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 前置：自有媒体（含磁盘文件）、动态、发给对方的消息、对方发来的消息、群成员行
            val ownMedia = stack.uploadImage(stack.accountA)
            val ownMediaPath = stack.db.dataRoot.mediaDir.resolve("originals/$ownMedia")
            Files.exists(ownMediaPath) shouldBe true
            stack.publishMoment(stack.accountA)
            val ownMessageId = stack.sendDirect(stack.accountA, stack.accountB, "我发的")
            val othersMessageId = stack.sendDirect(stack.accountB, stack.accountA, "对方发的")

            // 推送令牌（D-A-208）：注销前登记一条活跃令牌，注销后必须一并撤销（FR-STS-004 全吊销）
            stack.db.transaction { connection ->
                PushTokenService(stack.db).registerInWrite(
                    connection = connection,
                    accountId = stack.accountA,
                    token = "tk-deletion-device",
                    platform = "android",
                    provider = "fcm",
                    deviceId = "device-a",
                    source = Source.APP,
                    credentialId = null,
                )
            }

            val deviceSessionsBefore = stack.rowCount(
                "SELECT COUNT(*) FROM device_session WHERE account_id = ? AND revoked_at IS NULL",
                stack.accountA,
            )
            val credentialsBefore = stack.rowCount(
                "SELECT COUNT(*) FROM agent_credential WHERE account_id = ? AND revoked_at IS NULL",
                stack.accountA,
            )
            deviceSessionsBefore shouldBe 1L
            credentialsBefore shouldBe 1L

            val token = field(client.issueConfirmation(stack.tokenA).bodyAsText(), "confirmation_token")
            client.requestDeletion(stack.tokenA, token).status shouldBe HttpStatusCode.OK

            // 服务端时间推进到冷却之后（只经服务端时间判定，客户端不得自述）
            val startedAt = field(client.readDeletion(stack.tokenA).bodyAsText(), "started_at")
            val afterCooldown = Instant.parse(startedAt).plusSeconds(cooldownSeconds + 60).toString()

            // D-A-113 双通道之「到期推进」：幂等（重复调用不重复清理、不重复发事件）
            stack.deletions.completeDue(afterCooldown) shouldBe 1
            stack.deletions.completeDue(afterCooldown) shouldBe 0

            // 1) 账号终态 deactivated（13.7：不可回退）
            AccountService(stack.db).byId(stack.accountA).status shouldBe AccountStatus.DEACTIVATED
            // 2) 在线状态对外同形于离线（不暴露「已注销」这一事实）
            AccountPresenceService(stack.db).byId(stack.accountA).presenceState shouldBe PresenceState.OFFLINE
            // 3) 凭证与会话全吊销（FR-STS-004 / 13.7）
            stack.rowCount(
                "SELECT COUNT(*) FROM device_session WHERE account_id = ? AND revoked_at IS NULL",
                stack.accountA,
            ) shouldBe 0L
            stack.rowCount(
                "SELECT COUNT(*) FROM agent_credential WHERE account_id = ? AND revoked_at IS NULL",
                stack.accountA,
            ) shouldBe 0L
            // 推送令牌同口径全撤销（D-A-208）：活跃 0 行，行保留可追溯（撤销不删除）
            stack.rowCount(
                "SELECT COUNT(*) FROM push_token WHERE account_id = ? AND revoked_at IS NULL",
                stack.accountA,
            ) shouldBe 0L
            stack.rowCount(
                "SELECT COUNT(*) FROM push_token WHERE account_id = ?",
                stack.accountA,
            ) shouldBe 1L

            // 4) 数据删除规则（D-A-114）：该删的归零 —— 自有资料 / 动态 / 媒体 / 关系
            stack.rowCount("SELECT COUNT(*) FROM account_profile WHERE account_id = ?", stack.accountA) shouldBe 0L
            stack.rowCount("SELECT COUNT(*) FROM moment WHERE author_account_id = ?", stack.accountA) shouldBe 0L
            stack.rowCount("SELECT COUNT(*) FROM media_asset WHERE owner_account_id = ?", stack.accountA) shouldBe 0L
            stack.rowCount(
                "SELECT COUNT(*) FROM relation WHERE account_a_id = ? OR account_b_id = ?",
                stack.accountA, stack.accountA,
            ) shouldBe 0L
            stack.rowCount("SELECT COUNT(*) FROM password_credential WHERE account_id = ?", stack.accountA) shouldBe 0L
            stack.rowCount("SELECT COUNT(*) FROM message_read_position WHERE account_id = ?", stack.accountA) shouldBe 0L
            // 受控存储文件随资产行一起移除（提交后删文件）
            Files.exists(ownMediaPath) shouldBe false

            // 5) 该留的完整：账号行作墓碑，他人历史与不可变事件行一一保留（强审计）
            stack.rowCount("SELECT COUNT(*) FROM account WHERE account_id = ?", stack.accountA) shouldBe 1L
            stack.rowCount("SELECT COUNT(*) FROM message WHERE message_id = ?", othersMessageId) shouldBe 1L
            stack.rowCount("SELECT COUNT(*) FROM message WHERE message_id = ?", ownMessageId) shouldBe 1L
            (stack.rowCount("SELECT COUNT(*) FROM event WHERE recipient_account_id = ?", stack.accountA) >= 2L) shouldBe true

            // 6) 完成事件 account.deletion_completed（既有登记类型）+ 注销行转终态
            val completed = EventService(stack.db).eventsAfter(stack.accountA, 0, 400)
                .filter { it.eventType == "account.deletion_completed" }
            completed.size shouldBe 1
            completed.single().recipientAccountId shouldBe stack.accountA
            Json.parseToJsonElement(completed.single().payload!!).jsonObject["account_id"]!!
                .jsonPrimitive.content shouldBe stack.accountA
            stack.rowCount(
                "SELECT COUNT(*) FROM account_deletion WHERE account_id = ? AND status = 'completed' " +
                    "AND completed_at IS NOT NULL",
                stack.accountA,
            ) shouldBe 1L

            // 7) 终态不可撤销、不可重复申请（13.7 单向状态机）
            val afterCancel = client.cancelDeletion(stack.tokenA, idempotencyKey = "post-complete-cancel")
            afterCancel.status shouldBe HttpStatusCode.Unauthorized // 会话已被吊销（401 凭证已吊销）
        }
    }

    // ---------- ⑤ 双面对等 + 自身边界 + 输入门（CT-21 / SEC-012） ----------

    @Test
    fun `both faces share one implementation and only caller state is addressable`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // Agent 面走完整流程（FR-STS-003 保留能力；账号类型不改变能力 SEC-023）
            val agentToken = field(
                client.issueConfirmation(stack.agentTokenA, base = "/api/agent/v1").bodyAsText(),
                "confirmation_token",
            )
            val agentRequested = client.requestDeletion(
                stack.agentTokenA, agentToken, base = "/api/agent/v1", idempotencyKey = "agent-request",
            )
            agentRequested.status shouldBe HttpStatusCode.OK
            field(agentRequested.bodyAsText(), "status") shouldBe "cooling"
            // source 由服务端按凭证类型推导：Agent 面落 agent
            stack.peerSource(stack.accountA) shouldBe "agent"

            // CT-21 差分：同一状态下两面 data 逐字段一致（R06 / 手册 2.12）
            val appRead = client.readDeletion(stack.tokenA)
            val agentRead = client.readDeletion(stack.agentTokenA, base = "/api/agent/v1")
            appRead.status shouldBe HttpStatusCode.OK
            agentRead.status shouldBe HttpStatusCode.OK
            dataOf(appRead.bodyAsText()) shouldBe dataOf(agentRead.bodyAsText())

            // 状态是账号级事实：A 的注销与 B 无关，B 读自身仍是 none
            field(client.readDeletion(stack.tokenB).bodyAsText(), "status") shouldBe "none"

            // 路径不带 account_id：带了未登记查询参数一律 OCH-1005（无他人入口）
            val withParam = client.get("/api/app/v1/accounts/deletion?account_id=${stack.accountB}") {
                header(HttpHeaders.Authorization, stack.tokenA)
                header("X-Openchat-Api-Version", "v1")
            }
            withParam.status shouldBe HttpStatusCode.BadRequest
            errorCode(withParam.bodyAsText()) shouldBe "OCH-1005"

            // 版本门 OCH-4003（契约字典 409）；无凭证 401；写缺幂等键 OCH-1002
            val badVersion = client.readDeletion(stack.tokenA, version = "v9")
            badVersion.status shouldBe HttpStatusCode.Conflict
            errorCode(badVersion.bodyAsText()) shouldBe "OCH-4003"
            client.get("/api/app/v1/accounts/deletion") {
                header("X-Openchat-Api-Version", "v1")
            }.status shouldBe HttpStatusCode.Unauthorized
            val noKey = client.post("/api/app/v1/accounts/deletion") {
                header(HttpHeaders.Authorization, stack.tokenA)
                header("X-Openchat-Api-Version", "v1")
                contentType(ContentType.Application.Json)
                setBody("""{"confirmation_token":"${"a".repeat(64)}"}""")
            }
            errorCode(noKey.bodyAsText()) shouldBe "OCH-1002"

            // Agent 专用入口不受理设备会话凭证（OCH-2001，凭证类别与入口不匹配）
            val deviceOnAgent = client.readDeletion(stack.tokenA, base = "/api/agent/v1")
            deviceOnAgent.status shouldBe HttpStatusCode.Unauthorized
        }
    }

    // ---------- 辅助 ----------

    /** 注销行 / 确认行的 source（强审计留痕口径）。 */
    private fun Stack.peerSource(accountId: String): String =
        db.connection.prepareStatement("SELECT source FROM account_deletion WHERE account_id = ?").use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString("source") else "<none>" }
        }
}
