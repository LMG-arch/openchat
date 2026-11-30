package openchat.server

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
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
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.PushTokenService
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.PasswordCredentialService
import openchat.core.auth.PasswordHashParams
import openchat.core.conversation.GroupAccessGuard
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.message.MessageService
import openchat.core.moment.MomentAudienceScope
import openchat.core.moment.MomentAudienceSpec
import openchat.core.moment.MomentService
import openchat.core.moment.MomentServiceLimits
import openchat.core.relation.RelationService
import openchat.governance.AdminAuthService
import openchat.governance.BlockService
import openchat.governance.ModerationService
import openchat.governance.ReportService
import openchat.group.GroupLimits
import openchat.group.GroupMemberService
import openchat.group.GroupService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 治理域验收（T-P6-09 / FG-17 / CT-17 / FG-14 / CT-14 / FR-GOV-001—005 / SEC-009 /
 * SEC-021 / H17 / AC-13 / AC-37）。
 *
 * 判据锚点：
 * - **双向适用、四种主体组合一视同仁**（FR-GOV-001 / SEC-023 / H11 / AC-37）：
 *   真人↔真人、真人↔AI、AI↔真人、AI↔AI 的举报与屏蔽走同一段判定，不按账号类型分档；
 * - **群内互动同样可举报**（本任务 DoD）：群消息 `resource_type=message` + `conversation_id`
 *   与一对一同表同口径，成员资格经 `GroupAccessGuard` 实时判定；
 * - **处置不冒充账号**（SEC-021 / 本任务 DoD）：管理面处置只追加 `moderation_action` 流水
 *   与举报状态，不产生任何消息 / 动态业务行，被处置内容的作者归属与正文逐字节不变；
 * - **封禁即时生效**（AC-13 / FR-GOV-005）：封禁同事务吊销该账号全部 Agent 凭证与设备会话，
 *   下一笔写即 OCH_2003 / OCH-2003；
 * - **同形拒绝**（SEC-009）：不可访问资源与不存在同形 OCH-3001，不暴露存在性；
 * - **管理面隔离**（H08）：`/api/admin/v1` 只接受管理员令牌，账号凭证在管理面 401，
 *   管理员令牌在 app 面同样 401（两侧互不越界）。
 */
class GovernanceTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val readDefaultLimit = 10
    private val maxLimit = 50
    private val adminUsername = "01948a2b-7c3d-7f21-9d4e-00000000adm1"
    private val adminPassword = "admin-pass-1"
    private val hashParams = PasswordHashParams(
        iterations = PasswordHashParams.MIN_ITERATIONS,
        saltBytes = PasswordHashParams.MIN_SALT_BYTES,
        keyBits = PasswordHashParams.MIN_KEY_BITS,
    )
    private val mediaLimits = MediaServiceLimits(65536, 60, 131072)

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

    /**
     * 测试环境：5 个账号（甲真人 / 乙真人 / 丙 AI / 丁 AI / 管理员账号）+ 关系（甲-乙 / 甲-丙 /
     * 丙-丁）+ 一个含甲乙丙的群 + 动态服务。管理员账号经既有口令通道创建（不自动建号口径）。
     */
    private inner class Stack {
        val db: SqliteDatabase
        val humanA: String
        val humanB: String
        val aiC: String
        val aiD: String
        val adminAccount: String
        val tokenA: String
        val tokenB: String
        val tokenC: String
        val tokenD: String
        val adminSessionToken: String
        val agentTokenB: String
        val agentTokenC: String
        val mediaDir: Path = Path.of("build", "test-data", "governance-${System.nanoTime()}-media")
            .toAbsolutePath().also { Files.createDirectories(it) }
        val moments: MomentService
        val reports: ReportService
        val moderation: ModerationService
        val blocks: BlockService
        val adminAuth: AdminAuthService
        val credentials: AgentCredentialService
        val sessions: DeviceSessionService

        init {
            val dir = Path.of("build", "test-data", "governance-${System.nanoTime()}").toAbsolutePath()
            Files.createDirectories(dir)
            roots.add(dir)
            db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
            credentials = AgentCredentialService(db)
            sessions = DeviceSessionService(db)
            db.connection.prepareStatement(
                "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                    "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
                    "'active', ?, ?)",
            ).use { statement ->
                statement.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c7777")
                statement.setString(2, t0)
                statement.setString(3, t0)
                statement.executeUpdate()
            }
            val accounts = AccountService(db)
            humanA = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            humanB = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "乙").accountId
            aiC = accounts.create(ActorType.AI, RegisterChannel.AGENT, "丙").accountId
            aiD = accounts.create(ActorType.AI, RegisterChannel.AGENT, "丁").accountId
            adminAccount = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "管理员").accountId
            // 管理员口令经既有 M011 强 KDF 通道创建（不新增表 / 不新增 CFG 变量）
            PasswordCredentialService(db).create(
                accountId = adminAccount,
                username = adminUsername,
                password = adminPassword,
                params = hashParams,
                now = t0,
            )
            val relations = RelationService(db)
            relations.establish(humanA, humanB, now = t0)
            relations.establish(humanA, aiC, now = t0)
            relations.establish(aiC, aiD, now = t0)
            tokenA = issueSession(humanA)
            tokenB = issueSession(humanB)
            tokenC = issueSession(aiC)
            tokenD = issueSession(aiD)
            adminSessionToken = issueSession(adminAccount)
            agentTokenB = credentials.issue(humanB, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now()).token
            agentTokenC = credentials.issue(aiC, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now()).token
            val media = MediaService(db = db, mediaDir = mediaDir, limits = mediaLimits)
            moments = MomentService(
                db = db,
                limits = MomentServiceLimits(maxChars = 200, maxImages = 2),
                media = media,
            )
            media.attachMomentVisibility { viewer, mediaId -> moments.canViewMedia(viewer, mediaId) }
            reports = ReportService(db, moments, GroupAccessGuard(db))
            moderation = ModerationService(db, credentials, sessions)
            blocks = BlockService(db)
            adminAuth = AdminAuthService(
                db = db,
                adminAccountName = adminUsername,
                hmacKey = "governance-test-hmac-key".toByteArray(),
            )
        }

        private fun issueSession(accountId: String): String {
            seq += 1
            return sessions.issue(
                accountId,
                deviceId = "gov-device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val authResolver = CallerAuthResolver(credentials, sessions)
            val agentResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            val pipeline = newPipeline(authResolver, rateLimiter)
            val agentPipeline = newPipeline(agentResolver, rateLimiter)
            val cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray())
            test.application {
                routing {
                    governanceAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        reports = reports,
                        moderation = moderation,
                        blocks = blocks,
                        cursorCodec = cursorCodec,
                        readDefaultLimit = readDefaultLimit,
                        maxLimit = maxLimit,
                    )
                    governanceAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        reports = reports,
                        moderation = moderation,
                        blocks = blocks,
                        cursorCodec = cursorCodec,
                        readDefaultLimit = readDefaultLimit,
                        maxLimit = maxLimit,
                    )
                    governanceAdminV1(
                        db = db,
                        adminAuth = adminAuth,
                        reports = reports,
                        moderation = moderation,
                        cursorCodec = cursorCodec,
                        readDefaultLimit = readDefaultLimit,
                        maxLimit = maxLimit,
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
                rateLimiter = rateLimiter,
                audit = ApiRequestAuditWriter(),
                protectionBus = ResourceProtectionBus(),
                idempotencyTtlSeconds = 1800,
                retryAfterSeconds = 30,
                sourceTagEnabled = true,
            )

        /** 直连领域服务造一条已建立关系的私聊消息（消息路由本体已在 T-P2 覆盖），返回会话 ID。 */
        fun sendDirect(sender: String, recipient: String, text: String): String {
            val conversation = openchat.core.conversation.ConversationService(db).ensureDirect(sender, recipient)
            sendInConversation(conversation.conversationId, sender, text)
            return conversation.conversationId
        }

        /** 在既有会话内直连发一条消息（不重建会话，用于屏蔽后行为断言）。 */
        fun sendInConversation(conversationId: String, sender: String, text: String): String =
            db.transaction { connection ->
                val serverSeq = ServerSequenceAllocator.next(connection, UtcClock.now())
                MessageService(db).sendText(
                    connection = connection,
                    conversationId = conversationId,
                    senderAccountId = sender,
                    content = text,
                    serverSeq = serverSeq,
                    source = Source.APP,
                    credentialId = null,
                ).messageId
            }

        /** 直连领域服务发布一条全部联系人可见的动态（动态路由本体已在 T-P4 覆盖）。 */
        fun publishMoment(author: String, content: String): String = db.transaction { connection ->
            moments.publish(
                connection = connection,
                authorAccountId = author,
                content = content,
                mediaIds = emptyList(),
                audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
                source = Source.APP,
                credentialId = null,
            ).momentId
        }

        /** 直连领域服务建群并拉入初始成员，再发一条群消息；返回 (conversationId, messageId)。 */
        fun groupWithMessage(creator: String, members: List<String>, sender: String, text: String): Pair<String, String> {
            val limits = GroupLimits(maxMembersPerGroup = 50, maxGroupsPerAccount = 10)
            val conversationId = db.transaction { connection ->
                GroupService(db, limits).create(
                    connection = connection,
                    creatorAccountId = creator,
                    name = "治理测试群",
                    initialMemberRefs = members,
                    source = Source.APP,
                    credentialId = null,
                ).conversationId
            }
            val messageId = db.transaction { connection ->
                val serverSeq = ServerSequenceAllocator.next(connection, UtcClock.now())
                MessageService(db).sendText(
                    connection = connection,
                    conversationId = conversationId,
                    senderAccountId = sender,
                    content = text,
                    serverSeq = serverSeq,
                    source = Source.APP,
                    credentialId = null,
                ).messageId
            }
            return conversationId to messageId
        }

        fun activeMembers(conversationId: String): Int =
            GroupMemberService(db, GroupLimits(50, 10)).activeMembers(conversationId).size
    }

    // ---------------- 便捷请求 ----------------

    private suspend fun HttpClient.postJson(
        path: String,
        token: String,
        body: String,
        base: String = "/api/app/v1",
        idempotencyKey: String = "gov-${System.nanoTime()}",
        version: String? = "v1",
    ): HttpResponse = post("$base$path") {
        header(HttpHeaders.Authorization, token)
        version?.let { header("X-Openchat-Api-Version", it) }
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.deleteWith(
        path: String,
        token: String,
        body: String? = null,
        base: String = "/api/app/v1",
        idempotencyKey: String = "gov-${System.nanoTime()}",
    ): HttpResponse = delete("$base$path") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        if (body != null) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
    }

    private suspend fun HttpClient.getWith(
        path: String,
        token: String,
        base: String = "/api/app/v1",
    ): HttpResponse = get("$base$path") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
    }

    private suspend fun HttpClient.adminPost(
        path: String,
        token: String?,
        body: String,
        idempotencyKey: String = "admin-${System.nanoTime()}",
        version: String? = "v1",
        requestId: String? = null,
    ): HttpResponse = post("/api/admin/v1$path") {
        token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        version?.let { header("X-Openchat-Api-Version", it) }
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        requestId?.let { header("X-Openchat-Request-Id", it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.adminGet(path: String, token: String?): HttpResponse =
        get("/api/admin/v1$path") {
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            header("X-Openchat-Api-Version", "v1")
        }

    private suspend fun HttpClient.adminDelete(
        path: String,
        token: String?,
        body: String,
        idempotencyKey: String = "admin-${System.nanoTime()}",
    ): HttpResponse = delete("/api/admin/v1$path") {
        token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun field(body: String, name: String): String? =
        dataOf(body)[name]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.content

    private fun reportBody(type: String, resourceId: String, conversationId: String? = null): String =
        if (conversationId == null) {
            """{"resource_type":"$type","resource_id":"$resourceId","reason_code":"harassment"}"""
        } else {
            """{"resource_type":"$type","resource_id":"$resourceId","reason_code":"harassment",""" +
                """"conversation_id":"$conversationId"}"""
        }

    private fun countRows(db: SqliteDatabase, table: String): Int =
        db.connection.prepareStatement("SELECT COUNT(*) FROM $table").use { statement ->
            statement.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }

    private fun countRowsWhere(db: SqliteDatabase, sql: String, vararg params: String): Int =
        db.connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }

    private suspend fun HttpClient.adminLogin(): String {
        val response = adminPost(
            "/sessions",
            token = null,
            body = """{"username":"$adminUsername","password":"$adminPassword"}""",
        )
        response.status shouldBe HttpStatusCode.OK
        return field(response.bodyAsText(), "admin_token")!!
    }

    // ---------------- AC-37：四种主体组合双向适用 ----------------

    @Test
    fun `report and block apply to all four subject combinations in both directions`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            // 四种组合 × 两个方向：真人↔真人 / 真人↔AI / AI↔真人 / AI↔AI
            val pairs = listOf(
                Triple("真人→真人", stack.tokenA, stack.humanB),
                Triple("真人→真人（反向）", stack.tokenB, stack.humanA),
                Triple("真人→AI", stack.tokenA, stack.aiC),
                Triple("AI→真人", stack.tokenC, stack.humanA),
                Triple("AI→AI", stack.tokenC, stack.aiD),
                Triple("AI→AI（反向）", stack.tokenD, stack.aiC),
            )
            // 令牌 → 调用者账号（屏蔽事件只发给发起者本人，需按账号断言）
            val actorOf = mapOf(
                stack.tokenA to stack.humanA,
                stack.tokenB to stack.humanB,
                stack.tokenC to stack.aiC,
                stack.tokenD to stack.aiD,
            )
            for ((label, token, target) in pairs) {
                val report = client.postJson("/reports", token, reportBody("account", target))
                report.status shouldBe HttpStatusCode.OK
                field(report.bodyAsText(), "resource_id") shouldBe target
                field(report.bodyAsText(), "report_status") shouldBe "open"

                val block = client.postJson(
                    "/interactions/blocks",
                    token,
                    """{"account_id":"$target"}""",
                )
                block.status shouldBe HttpStatusCode.OK
                dataOf(block.bodyAsText())["blocked"]!!.jsonPrimitive.content shouldBe "true"
                // 屏蔽不通知被屏蔽方（FR-GOV-004 / D-A-188）：被屏蔽方零事件；
                // 发起者本人恰一行「该目标」的 relation.blocked，其余一律无
                val actor = actorOf.getValue(token)
                // 同一账号在后续轮次可能成为别轮的目标，故按「本轮发起者 → 本轮目标」定向断言
                countRows(
                    stack.db,
                    "event WHERE event_type = 'relation.blocked'" +
                        " AND recipient_account_id = '$target' AND actor_account_id = '$actor'",
                ) shouldBe 0
                countRows(
                    stack.db,
                    "event WHERE event_type = 'relation.blocked'" +
                        " AND recipient_account_id = '$actor' AND resource_id = '$target'",
                ) shouldBe 1
                countRows(stack.db, "event WHERE event_type <> 'relation.blocked'") shouldBe 0
                // 解除屏蔽幂等
                val unblock = client.deleteWith("/interactions/blocks/$target", token)
                unblock.status shouldBe HttpStatusCode.OK
                dataOf(unblock.bodyAsText())["blocked"]!!.jsonPrimitive.content shouldBe "false"
                println("组合 $label 举报 + 屏蔽 + 解除全通过")
            }

            // 举报全量落库：6 条，零自动处置（FR-GOV-002）
            countRows(stack.db, "report") shouldBe 6
            countRows(stack.db, "moderation_action") shouldBe 0

            // 屏蔽双向阻断真实生效：先建好会话（屏蔽前可发送），甲屏蔽乙后两方向一律被拒
            val conversationId = stack.sendDirect(stack.humanB, stack.humanA, "屏蔽前可发送")
            client.postJson("/interactions/blocks", stack.tokenA, """{"account_id":"${stack.humanB}"}""")
                .status shouldBe HttpStatusCode.OK
            val blockedFromA = runCatching { stack.sendInConversation(conversationId, stack.humanA, "甲→乙") }
            blockedFromA.isFailure shouldBe true
            blockedFromA.exceptionOrNull()!!.message!!.contains("屏蔽") shouldBe true
            val blockedFromB = runCatching { stack.sendInConversation(conversationId, stack.humanB, "乙→甲") }
            blockedFromB.isFailure shouldBe true
            blockedFromB.exceptionOrNull()!!.message!!.contains("屏蔽") shouldBe true

            // 我屏蔽的账号列表只返回本人视角
            val list = client.getWith("/interactions/blocks", stack.tokenA)
            list.status shouldBe HttpStatusCode.OK
            Json.parseToJsonElement(list.bodyAsText()).jsonObject["data"]!!.jsonObject["items"]!!
                .jsonArray.size shouldBe 1
        }
    }

    // ---------------- 群内互动同样可举报（DoD） ----------------

    @Test
    fun `group message is reportable and non member cannot report it`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val (conversationId, messageId) = stack.groupWithMessage(
                creator = stack.humanA,
                members = listOf(stack.humanB),
                sender = stack.humanB,
                text = "群内待举报消息",
            )
            // 群成员甲举报群消息：与一对一同表同口径（resource_type=message + conversation_id）
            val report = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("message", messageId, conversationId),
            )
            report.status shouldBe HttpStatusCode.OK
            field(report.bodyAsText(), "resource_type") shouldBe "message"
            countRows(stack.db, "report") shouldBe 1

            // 非成员丙：与不存在同形 OCH-3001（不暴露消息存在性，SEC-009）
            val outsider = client.postJson(
                "/reports",
                stack.tokenC,
                reportBody("message", messageId, conversationId),
            )
            outsider.status shouldBe HttpStatusCode.Forbidden
            errorCode(outsider.bodyAsText()) shouldBe "OCH-3001"
            countRows(stack.db, "report") shouldBe 1

            // 重复提交幂等：同一举报人同一资源返回首次结果，不产生第二行（AC-11）
            val again = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("message", messageId, conversationId),
            )
            again.status shouldBe HttpStatusCode.OK
            field(again.bodyAsText(), "report_id") shouldBe field(report.bodyAsText(), "report_id")
            countRows(stack.db, "report") shouldBe 1

            // 举报自己 / 不可访问资源 / 未登记查询参数
            val self = client.postJson("/reports", stack.tokenA, reportBody("account", stack.humanA))
            self.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(self.bodyAsText()) shouldBe "OCH-1007"
            val missing = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("message", "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000", conversationId),
            )
            missing.status shouldBe HttpStatusCode.Forbidden
            errorCode(missing.bodyAsText()) shouldBe "OCH-3001"
            val badQuery = client.getWith("/reports?unknown=1", stack.tokenA)
            badQuery.status shouldBe HttpStatusCode.BadRequest
            errorCode(badQuery.bodyAsText()) shouldBe "OCH-1005"
        }
    }

    // ---------------- 处置不冒充账号（DoD） ----------------

    @Test
    fun `moderation resolution never impersonates the reported account`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val momentId = stack.publishMoment(stack.humanB, "乙的动态正文")
            val messagesBefore = countRows(stack.db, "message")
            val momentsBefore = countRows(stack.db, "moment")
            val authorBefore = stack.db.connection.prepareStatement(
                "SELECT author_account_id, content, status FROM moment WHERE moment_id = ?",
            ).use { statement ->
                statement.setString(1, momentId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    Triple(rs.getString(1), rs.getString(2), rs.getString(3))
                }
            }

            val report = client.postJson("/reports", stack.tokenA, reportBody("moment", momentId))
            report.status shouldBe HttpStatusCode.OK
            val reportId = field(report.bodyAsText(), "report_id")!!

            val adminToken = client.adminLogin()

            // 管理员队列可见该举报
            val queue = client.adminGet("/moderation/reports?status=open", adminToken)
            queue.status shouldBe HttpStatusCode.OK
            Json.parseToJsonElement(queue.bodyAsText()).jsonObject["data"]!!.jsonObject["items"]!!
                .jsonArray.size shouldBe 1

            // 处置：warn 只追加处置流水，不动业务行
            val resolved = client.adminPost(
                "/moderation/reports/$reportId/resolution",
                adminToken,
                """{"decision":"resolved","action":"warn","reason":"违规成立，予以警告"}""",
            )
            resolved.status shouldBe HttpStatusCode.OK
            field(resolved.bodyAsText(), "action") shouldBe "warn"
            field(resolved.bodyAsText(), "target_account_id") shouldBe stack.humanB
            field(resolved.bodyAsText(), "report_id") shouldBe reportId

            // 处置不冒充：消息 / 动态行数不变，作者归属与正文逐字节不变
            countRows(stack.db, "message") shouldBe messagesBefore
            countRows(stack.db, "moment") shouldBe momentsBefore
            val authorAfter = stack.db.connection.prepareStatement(
                "SELECT author_account_id, content, status FROM moment WHERE moment_id = ?",
            ).use { statement ->
                statement.setString(1, momentId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    Triple(rs.getString(1), rs.getString(2), rs.getString(3))
                }
            }
            authorAfter shouldBe authorBefore

            // 处置流水只追加；acted_by 是管理员而不是被处置账号
            countRows(stack.db, "moderation_action") shouldBe 1
            val actedBy = stack.db.connection.prepareStatement(
                "SELECT acted_by, source FROM moderation_action WHERE report_id = ?",
            ).use { statement ->
                statement.setString(1, reportId)
                statement.executeQuery().use { rs -> rs.next(); rs.getString(1) to rs.getString(2) }
            }
            actedBy.first shouldBe stack.adminAccount
            actedBy.second shouldBe "admin"

            // 同一举报重复处置 OCH-4002（状态机单向前进）
            val duplicate = client.adminPost(
                "/moderation/reports/$reportId/resolution",
                adminToken,
                """{"decision":"dismissed","reason":"重复处置"}""",
            )
            duplicate.status shouldBe HttpStatusCode.Conflict
            errorCode(duplicate.bodyAsText()) shouldBe "OCH-4002"

            // dismissed 不得携带 action（字段范围 OCH-1007）
            val other = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("account", stack.aiD),
            )
            val otherId = field(other.bodyAsText(), "report_id")!!
            val badDecision = client.adminPost(
                "/moderation/reports/$otherId/resolution",
                adminToken,
                """{"decision":"dismissed","action":"warn","reason":"非法组合"}""",
            )
            badDecision.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(badDecision.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------------- remove_content 对消息：撤回标记，不覆盖原记录（D-A-226） ----------------

    /**
     * D-A-226 回归：`remove_content` 处置消息类举报必须**成功**且落地为 `message_recall` 标记。
     *
     * 修复前 `ModerationService` 写 `UPDATE message SET status='recalled'`，与 M020 / M026 的
     * `CHECK (status IN ('sent'))` 冲突 → 整个处置事务回滚、举报永远停在 open。
     * 判据（只加不减）：处置 200；消息行 status / content / row_version 逐字节不变（处置不冒充、
     * 不覆盖原记录）；`message_recall` 恰好一行且 recalled_by=原发送者、source=admin；
     * 读者视角 status=recalled / content=已撤回；重复处置仍 OCH-4002。
     */
    @Test
    fun `remove_content on a reported message writes a recall marker without touching the row`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val conversation = openchat.core.conversation.ConversationService(stack.db)
                .ensureDirect(stack.humanB, stack.humanA)
            val messageId = stack.sendInConversation(conversation.conversationId, stack.humanB, "待处置正文")
            val before = stack.db.connection.prepareStatement(
                "SELECT sender_account_id, content, status, row_version FROM message WHERE message_id = ?",
            ).use { statement ->
                statement.setString(1, messageId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4))
                }
            }

            val report = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("message", messageId, conversation.conversationId),
            )
            report.status shouldBe HttpStatusCode.OK
            val reportId = field(report.bodyAsText(), "report_id")!!

            val adminToken = client.adminLogin()
            val resolved = client.adminPost(
                "/moderation/reports/$reportId/resolution",
                adminToken,
                """{"decision":"resolved","action":"remove_content","reason":"内容违规，移除"}""",
            )
            resolved.status shouldBe HttpStatusCode.OK
            field(resolved.bodyAsText(), "action") shouldBe "remove_content"
            field(resolved.bodyAsText(), "target_account_id") shouldBe stack.humanB

            // 处置不冒充 / 不覆盖原记录：消息行逐字节不变
            val after = stack.db.connection.prepareStatement(
                "SELECT sender_account_id, content, status, row_version FROM message WHERE message_id = ?",
            ).use { statement ->
                statement.setString(1, messageId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4))
                }
            }
            after shouldBe before
            after[2] shouldBe "sent"

            // 撤回标记恰好一行：recalled_by=原发送者（处置不冒充），source=admin，带管理员凭证标识
            countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM message_recall WHERE message_id = ?",
                messageId,
            ) shouldBe 1
            val recall = stack.db.connection.prepareStatement(
                "SELECT recalled_by, source, credential_id FROM message_recall WHERE message_id = ?",
            ).use { statement ->
                statement.setString(1, messageId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    Triple(rs.getString(1), rs.getString(2), rs.getString(3))
                }
            }
            recall.first shouldBe stack.humanB
            recall.second shouldBe "admin"
            recall.third.shouldNotBeNull()

            // 读者视角合成：双方都看到 recalled + 占位文案（原文不再下发）。
            // 本栈只挂治理路由（消息读面本体在 T-P2 覆盖），故直接走领域读能力断言 recalled 标记；
            // 对外的 status=recalled / content=「已撤回」由 AppRoutes 的 MessageView 视图层合成。
            val readerView = MessageService(stack.db)
                .history(conversation.conversationId, stack.humanA, null, 10)
                .single()
            readerView.recalled shouldBe true
            readerView.message.content shouldBe "待处置正文" // 原记录不被覆盖（原文只在读取时合成）
            readerView.message.status shouldBe "sent"
            val senderView = MessageService(stack.db)
                .history(conversation.conversationId, stack.humanB, null, 10)
                .single()
            senderView.recalled shouldBe true
            senderView.message.status shouldBe "sent"

            // 重复处置：状态机单向前进，仍 OCH-4002（不出现二次标记）
            val duplicate = client.adminPost(
                "/moderation/reports/$reportId/resolution",
                adminToken,
                """{"decision":"resolved","action":"remove_content","reason":"重复处置"}""",
            )
            duplicate.status shouldBe HttpStatusCode.Conflict
            errorCode(duplicate.bodyAsText()) shouldBe "OCH-4002"
            countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM message_recall WHERE message_id = ?",
                messageId,
            ) shouldBe 1
        }
    }

    // ---------------- 封禁即时生效 + 管理面隔离 ----------------

    @Test
    fun `ban revokes every credential immediately and admin surface is isolated`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val adminToken = client.adminLogin()

            // 管理面隔离：账号凭证在 /api/admin/v1 一律 401（H08）
            val sessionOnAdmin = client.adminGet("/moderation/reports", stack.tokenA)
            sessionOnAdmin.status shouldBe HttpStatusCode.Unauthorized
            errorCode(sessionOnAdmin.bodyAsText()) shouldBe "OCH-2001"
            val agentOnAdmin = client.adminGet("/moderation/reports", stack.agentTokenC)
            agentOnAdmin.status shouldBe HttpStatusCode.Unauthorized
            // 管理员令牌在 app 面无效（互不越界）
            val adminOnApp = client.getWith("/reports", adminToken)
            adminOnApp.status shouldBe HttpStatusCode.Unauthorized
            errorCode(adminOnApp.bodyAsText()) shouldBe "OCH-2001"
            // 管理面版本门：缺头 OCH-4003
            val noVersion = client.adminPost(
                "/sessions",
                token = null,
                body = """{"username":"$adminUsername","password":"$adminPassword"}""",
                version = null,
            )
            noVersion.status shouldBe HttpStatusCode.Conflict
            errorCode(noVersion.bodyAsText()) shouldBe "OCH-4003"
            // 账号名不等于登记值同形 401（不区分账号名错 / 口令错）
            val wrongName = client.adminPost(
                "/sessions",
                token = null,
                body = """{"username":"someone-else","password":"$adminPassword"}""",
            )
            wrongName.status shouldBe HttpStatusCode.Unauthorized
            errorCode(wrongName.bodyAsText()) shouldBe "OCH-2001"

            // 封禁：须先有 resolved + action=ban 的举报依据
            // 前置：被举报账号登记一条活跃推送令牌（D-A-208：封禁必须一并撤销通知通道）
            stack.db.transaction { connection ->
                PushTokenService(stack.db).registerInWrite(
                    connection = connection,
                    accountId = stack.humanB,
                    token = "tk-banned-device",
                    platform = "android",
                    provider = "fcm",
                    deviceId = "device-b",
                    source = Source.APP,
                    credentialId = null,
                )
            }
            val report = client.postJson("/reports", stack.tokenA, reportBody("account", stack.humanB))
            val reportId = field(report.bodyAsText(), "report_id")!!
            val resolved = client.adminPost(
                "/moderation/reports/$reportId/resolution",
                adminToken,
                """{"decision":"resolved","action":"ban","reason":"严重违规"}""",
            )
            resolved.status shouldBe HttpStatusCode.OK
            val ban = client.adminPost(
                "/moderation/accounts/${stack.humanB}/ban",
                adminToken,
                """{"report_id":"$reportId","reason":"严重违规，永久封禁"}""",
            )
            ban.status shouldBe HttpStatusCode.OK
            dataOf(ban.bodyAsText())["banned"]!!.jsonPrimitive.content shouldBe "true"

            // 即时生效：Agent 凭证下一笔写 OCH-2003（已吊销），设备会话同样失效
            val agentAfterBan = client.getWith("/reports", stack.agentTokenB, base = "/api/agent/v1")
            agentAfterBan.status shouldBe HttpStatusCode.Unauthorized
            errorCode(agentAfterBan.bodyAsText()) shouldBe "OCH-2003"
            val sessionAfterBan = client.getWith("/reports", stack.tokenB)
            sessionAfterBan.status shouldBe HttpStatusCode.Unauthorized
            errorCode(sessionAfterBan.bodyAsText()) shouldBe "OCH-2003"

            // 推送令牌同口径即时失效（D-A-208）：活跃 0 行、行保留可追溯（撤销不删除）
            countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM push_token WHERE account_id = ? AND revoked_at IS NULL",
                stack.humanB,
            ) shouldBe 0
            countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM push_token WHERE account_id = ?",
                stack.humanB,
            ) shouldBe 1

            // 其他账号不受影响（封禁是账号级而非全局）
            client.getWith("/reports", stack.tokenA).status shouldBe HttpStatusCode.OK

            // 封禁不删除任何业务数据：资料 / 关系 / 消息行仍在
            countRows(stack.db, "account") shouldBe 5
            countRows(stack.db, "relation") shouldBe 3

            // 解封：封禁行置 lifted_at，行不删除；已吊销凭证不自动恢复（安全保守口径）
            val unban = client.adminDelete(
                "/moderation/accounts/${stack.humanB}/ban",
                adminToken,
                """{"reason":"申诉通过"}""",
            )
            unban.status shouldBe HttpStatusCode.OK
            dataOf(unban.bodyAsText())["banned"]!!.jsonPrimitive.content shouldBe "false"
            field(unban.bodyAsText(), "lifted_at")!!.isNotBlank() shouldBe true
            countRows(stack.db, "governance_account_ban") shouldBe 1
            // 未封禁再解封 OCH-4002
            val again = client.adminDelete(
                "/moderation/accounts/${stack.humanB}/ban",
                adminToken,
                """{"reason":"重复解封"}""",
            )
            again.status shouldBe HttpStatusCode.Conflict
            errorCode(again.bodyAsText()) shouldBe "OCH-4002"

            // 管理面写操作留 api_request 审计（source=admin，审计不缺席）
            val adminAudit = stack.db.connection.prepareStatement(
                "SELECT COUNT(*) FROM api_request WHERE source = 'admin'",
            ).use { statement -> statement.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
            (adminAudit >= 3) shouldBe true
        }
    }

    // ---------------- CT-21 双面对等 + 撤回语义 ----------------

    @Test
    fun `report and block are identical on both surfaces and withdrawal keeps the row`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // CT-21：同一请求打两面，状态码与 data 结构一致（认证主体不同而已）
            val appSide = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("account", stack.humanB),
                idempotencyKey = "parity-1",
            )
            appSide.status shouldBe HttpStatusCode.OK
            val agentSide = client.postJson(
                "/reports",
                stack.agentTokenC,
                reportBody("account", stack.humanB),
                base = "/api/agent/v1",
                idempotencyKey = "parity-2",
            )
            agentSide.status shouldBe HttpStatusCode.OK
            dataOf(appSide.bodyAsText()).keys shouldBe dataOf(agentSide.bodyAsText()).keys

            // 屏蔽双面对等
            val appBlock = client.postJson("/interactions/blocks", stack.tokenA, """{"account_id":"${stack.humanB}"}""")
            val agentBlock = client.postJson(
                "/interactions/blocks",
                stack.agentTokenC,
                """{"account_id":"${stack.humanB}"}""",
                base = "/api/agent/v1",
            )
            appBlock.status shouldBe HttpStatusCode.OK
            agentBlock.status shouldBe HttpStatusCode.OK
            dataOf(appBlock.bodyAsText()).keys shouldBe dataOf(agentBlock.bodyAsText()).keys

            // 撤回举报：行保留并置 withdrawn（不物理删除）
            val reportId = field(appSide.bodyAsText(), "report_id")!!
            val withdrawn = client.deleteWith("/reports/$reportId", stack.tokenA)
            withdrawn.status shouldBe HttpStatusCode.OK
            field(withdrawn.bodyAsText(), "report_status") shouldBe "withdrawn"
            countRows(stack.db, "report") shouldBe 2
            // 非本人撤回同形 OCH-3001
            val others = client.deleteWith("/reports/$reportId", stack.tokenB)
            others.status shouldBe HttpStatusCode.Forbidden
            errorCode(others.bodyAsText()) shouldBe "OCH-3001"
            // 已撤回后由管理面处置 → OCH-4002
            val adminToken = client.adminLogin()
            val adminResolve = client.adminPost(
                "/moderation/reports/$reportId/resolution",
                adminToken,
                """{"decision":"resolved","action":"warn","reason":"已撤回不可处置"}""",
            )
            adminResolve.status shouldBe HttpStatusCode.Conflict
            errorCode(adminResolve.bodyAsText()) shouldBe "OCH-4002"
        }
    }

    // ---------------- KI-015 / D-A-211：撤回后可再次举报（部分唯一索引） ----------------

    /**
     * 撤回是举报人自己撤销，不构成对再次举报的裁决（D-A-211）。
     *
     * M030 的全量唯一索引 + `existing()` 不过滤 status 曾使「撤回后再次举报」被**静默吞掉**：
     * 第二次提交返回的是那条 withdrawn 行的回执（created=false），举报队列不会出现新行，
     * 也没有任何错误提示。M036 改为部分唯一（`WHERE status <> 'withdrawn'`）后修复。
     *
     * 四段判据：
     * ① 撤回后再次提交产生**新** report_id 且状态 open；
     * ② 撤回行仍在（总数 3 行，历史可回溯，不物理删除）；
     * ③ open 状态重复提交仍幂等返回原行（不新增行）；
     * ④ resolved（管理员已裁决）的举报重复提交**仍返回原行且不新增**——判据收窄不放宽，
     *    管理员裁决不可由举报人重复提交绕过。
     */
    @Test
    fun `withdrawn report can be filed again while resolved still blocks duplicates`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // ① 首次提交
            val first = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("account", stack.humanB),
                idempotencyKey = "ki015-first",
            )
            first.status shouldBe HttpStatusCode.OK
            val firstId = field(first.bodyAsText(), "report_id")!!
            countRows(stack.db, "report") shouldBe 1

            // ② open 状态重复提交 → 幂等返回原行，不新增
            val dup = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("account", stack.humanB),
                idempotencyKey = "ki015-dup",
            )
            dup.status shouldBe HttpStatusCode.OK
            field(dup.bodyAsText(), "report_id") shouldBe firstId
            countRows(stack.db, "report") shouldBe 1

            // ③ 撤回（open → withdrawn，行保留）
            val withdrawn = client.deleteWith("/reports/$firstId", stack.tokenA)
            withdrawn.status shouldBe HttpStatusCode.OK
            field(withdrawn.bodyAsText(), "report_status") shouldBe "withdrawn"

            // ④ 撤回后再次举报 → 新行、新 ID、状态 open（D-A-211 的核心判据）
            val second = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("account", stack.humanB),
                idempotencyKey = "ki015-second",
            )
            second.status shouldBe HttpStatusCode.OK
            val secondId = field(second.bodyAsText(), "report_id")!!
            (secondId != firstId) shouldBe true
            field(second.bodyAsText(), "report_status") shouldBe "open"
            countRows(stack.db, "report") shouldBe 2
            // 撤回行仍在（可回溯，不物理删除）
            countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM report WHERE report_id = ? AND status = 'withdrawn'",
                firstId,
            ) shouldBe 1

            // ⑤ 管理员处置（resolved）后，同一举报人重复提交仍被阻止——判据收窄不放宽
            val adminToken = client.adminLogin()
            val resolve = client.adminPost(
                "/moderation/reports/$secondId/resolution",
                adminToken,
                """{"decision":"resolved","action":"warn","reason":"KI-015 处置后不可绕过"}""",
            )
            resolve.status shouldBe HttpStatusCode.OK
            val blocked = client.postJson(
                "/reports",
                stack.tokenA,
                reportBody("account", stack.humanB),
                idempotencyKey = "ki015-resolved-block",
            )
            blocked.status shouldBe HttpStatusCode.OK
            field(blocked.bodyAsText(), "report_id") shouldBe secondId
            field(blocked.bodyAsText(), "report_status") shouldBe "resolved"
            countRows(stack.db, "report") shouldBe 2
        }
    }

    // ---------------- D-A-441：失败审计写冲突不得覆盖原错误码 ----------------

    @Test
    fun `reused request id on failed admin login keeps original OCH code and one audit row`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val requestId = openchat.persistence.UuidV7.generate()
            val body = """{"username":"$adminUsername","password":"wrong-password"}"""

            val first = client.adminPost("/sessions", token = null, body = body, requestId = requestId)
            errorCode(first.bodyAsText()) shouldBe "OCH-2001"

            // 同一 request_id 重试：审计 INSERT 主键冲突不得顶替原认证错误码（D-A-441）
            val second = client.adminPost("/sessions", token = null, body = body, requestId = requestId)
            errorCode(second.bodyAsText()) shouldBe "OCH-2001"

            countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM api_request WHERE request_id = ?",
                requestId,
            ) shouldBe 1
        }
    }

    // ---------------- D-A-447：成功审计写冲突不得覆盖成功响应 ----------------

    @Test
    fun `reused request id on successful admin login still returns token and one audit row`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val requestId = openchat.persistence.UuidV7.generate()
            val body = """{"username":"$adminUsername","password":"$adminPassword"}"""

            val first = client.adminPost("/sessions", token = null, body = body, requestId = requestId)
            first.status shouldBe HttpStatusCode.OK
            field(first.bodyAsText(), "admin_token")?.isNotBlank() shouldBe true

            // 同一 request_id 二次成功登录：审计主键冲突不得顶替成功响应、不得丢失令牌（D-A-447）
            val second = client.adminPost("/sessions", token = null, body = body, requestId = requestId)
            second.status shouldBe HttpStatusCode.OK
            field(second.bodyAsText(), "admin_token")?.isNotBlank() shouldBe true

            countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM api_request WHERE request_id = ?",
                requestId,
            ) shouldBe 1
        }
    }
}
