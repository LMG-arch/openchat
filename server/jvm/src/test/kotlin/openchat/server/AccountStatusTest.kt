package openchat.server

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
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
import openchat.adapters.push.PushAdapter
import openchat.adapters.push.PushDeliveryRequest
import openchat.adapters.push.PushDeliveryResult
import openchat.adapters.push.PushNotificationDispatcher
import openchat.core.account.AccountPresenceService
import openchat.core.account.AccountService
import openchat.core.account.ActorType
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
import openchat.core.message.MessageService
import openchat.core.relation.RelationService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 账号在线 / 离线 / 隐身状态与状态事件验收（T-P6-06 / FG-05 / CT-05 / CT-21 /
 * FR-STS-001 / FR-STS-002 / AC-35 / D-A-110 / D-A-111）。
 *
 * 判据锚点：
 * - **FR-STS-001「状态变更必须生成事件并记录来源」**：每次 PATCH 在标准写管线的事务内
 *   发射 `account.status_changed`（既有登记类型，零新增），接收面 = 账号自身，
 *   载荷含 status / visible / source / changed_at；审计行记录真实 source 与凭证 ID；
 * - **FR-STS-002「离线 / 隐身只改变在线可见性与推送行为」**：切换前后对业务表逐表
 *   点行数 + 全字段快照比对，除 `account_presence` 的状态相关列外**逐字节零变化**
 *   （D-A-111 的证明口径）；离线后仍可读历史、仍可作为发送方与接收方参与消息；
 * - **可见性派生**：`visible` 只有 online 为 true；`offline` 与 `invisible` 对外同形
 *   （同为不可见，不暴露「隐身中」）；
 * - **推送派生**：离线 / 隐身账号不产生系统通知（[MessagePushNotifier] 的 pushable 钩子），
 *   但消息与事件仍照常投递——通知渠道与投递授权两条面正交（D-A-110(c)）；
 * - **只能读写自身状态**：路径不带 account_id，无任何他人状态入口（SEC-012）；
 * - **能力对等**（R06 / 手册 2.12 / CT-21）：App 面与 Agent 面同一实现，返回逐字段一致。
 */
class AccountStatusTest {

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

    private inner class Stack {
        val db: SqliteDatabase
        val accountA: String
        val accountB: String
        val tokenA: String
        val tokenB: String
        val agentTokenA: String
        val presence: AccountPresenceService

        init {
            val dir = Path.of("build", "test-data", "accountstatus-${System.nanoTime()}").toAbsolutePath()
            Files.createDirectories(dir)
            roots.add(dir)
            db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
            db.connection.prepareStatement(
                "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                    "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
                    "'active', ?, ?)",
            ).use { statement ->
                statement.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c8888")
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
            presence = AccountPresenceService(db)
        }

        private fun issueSession(accountId: String): String {
            seq += 1
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "status-device-$seq",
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
            val pipeline = newPipeline(authResolver, rateLimiter)
            val agentPipeline = newPipeline(agentResolver, rateLimiter)
            test.application {
                routing {
                    accountStatusAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        presence = presence,
                    )
                    accountStatusAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        presence = presence,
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

        /** 直接以标准写管线形态执行一次消息写（不走 HTTP，避免与状态路由耦合）。 */
        fun sendDirect(senderAccountId: String, recipientAccountId: String, text: String): String {
            RelationService(db).establish(senderAccountId, recipientAccountId)
            val conversation = ConversationService(db)
                .ensureDirect(senderAccountId, recipientAccountId)
            return db.transaction { connection ->
                val serverSeq = ServerSequenceAllocator.next(connection, UtcClock.now())
                MessageService(db).sendText(
                    connection = connection,
                    conversationId = conversation.conversationId,
                    senderAccountId = senderAccountId,
                    content = text,
                    serverSeq = serverSeq,
                    source = openchat.contracts.model.Source.APP,
                    credentialId = null,
                ).messageId
            }
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.readStatus(
        token: String,
        base: String = "/api/app/v1",
        version: String? = "v1",
    ): HttpResponse = get("$base/accounts/status") {
        header(HttpHeaders.Authorization, token)
        version?.let { header("X-Openchat-Api-Version", it) }
    }

    private suspend fun HttpClient.writeStatus(
        token: String,
        body: String,
        base: String = "/api/app/v1",
        idempotencyKey: String = "status-${System.nanoTime()}",
    ): HttpResponse = patch("$base/accounts/status") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun field(body: String, name: String) = dataOf(body)[name]!!.jsonPrimitive.content

    // ---------- FR-STS-001：状态与事件 ----------

    @Test
    fun `status change emits account status changed event with source and visibility`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 初始 offline（账号创建即 offline，T-P1-01 口径）——读面可见
            val initial = client.readStatus(stack.tokenA)
            initial.status shouldBe HttpStatusCode.OK
            field(initial.bodyAsText(), "status") shouldBe "offline"
            dataOf(initial.bodyAsText())["visible"]!!.jsonPrimitive.content shouldBe "false"

            // 切 online：事件与业务写同事务（FR-STS-001）
            val online = client.writeStatus(stack.tokenA, """{"status":"online"}""", idempotencyKey = "st-on")
            online.status shouldBe HttpStatusCode.OK
            field(online.bodyAsText(), "status") shouldBe "online"
            dataOf(online.bodyAsText())["visible"]!!.jsonPrimitive.content shouldBe "true"
            field(online.bodyAsText(), "account_id") shouldBe stack.accountA
            field(online.bodyAsText(), "source") shouldBe "app"

            // 事件：接收面 = 账号自身，载荷含 status / visible / source / changed_at
            val events = EventService(stack.db).eventsAfter(stack.accountA, 0, 100)
                .filter { it.eventType == "account.status_changed" }
            events.size shouldBe 1
            events.single().recipientAccountId shouldBe stack.accountA
            events.single().actorAccountId shouldBe stack.accountA
            events.single().source.wire() shouldBe "app"
            events.single().resourceType shouldBe "account"
            val payload = Json.parseToJsonElement(events.single().payload!!).jsonObject
            payload["status"]!!.jsonPrimitive.content shouldBe "online"
            payload["visible"]!!.jsonPrimitive.content shouldBe "true"
            payload["source"]!!.jsonPrimitive.content shouldBe "app"
            payload["changed_at"]!!.jsonPrimitive.content shouldBe field(online.bodyAsText(), "changed_at")

            // 审计行记录真实来源与凭证（FR-STS-001「记录来源」；CFG-34 关闭也不减）
            stack.db.connection.prepareStatement(
                "SELECT source FROM api_request WHERE endpoint = 'PATCH /api/app/v1/accounts/status'",
            ).use { statement ->
                statement.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    rs.getString("source") shouldBe "app"
                }
            }

            // 再切 invisible：第二次事件，状态与可见性同步（offline 与 invisible 对外同形）
            val invisible = client.writeStatus(
                stack.tokenA, """{"status":"invisible"}""", idempotencyKey = "st-inv",
            )
            invisible.status shouldBe HttpStatusCode.OK
            field(invisible.bodyAsText(), "status") shouldBe "invisible"
            dataOf(invisible.bodyAsText())["visible"]!!.jsonPrimitive.content shouldBe "false"
            EventService(stack.db).eventsAfter(stack.accountA, 0, 100)
                .count { it.eventType == "account.status_changed" } shouldBe 2
        }
    }

    @Test
    fun `offline and invisible delete no business data and keep messaging working`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 业务数据前置：资料（建号即有）+ 关系 + 会话 + 消息 + 群成员行
            val messageId = stack.sendDirect(stack.accountB, stack.accountA, "离线前的消息")
            val tables = listOf(
                "account_profile", "relation", "conversation", "message",
                "group_member", "moment", "moment_media", "media_asset", "account",
            )
            val before = tables.associateWith { countAndSnapshot(stack.db, it) }

            listOf("online", "offline", "invisible").forEachIndexed { index, state ->
                val response = client.writeStatus(
                    stack.tokenA, """{"status":"$state"}""", idempotencyKey = "no-delete-$index",
                )
                response.status shouldBe HttpStatusCode.OK
            }

            // FR-STS-002 / D-A-111：逐表行数与全字段快照除 account_presence 外零变化
            tables.forEach { table ->
                countAndSnapshot(stack.db, table) shouldBe before[table]
            }

            // account_presence 只允许状态相关列变化
            val presence = stack.presence.byId(stack.accountA)
            presence.presenceState.wire shouldBe "invisible"
            presence.source shouldBe "app"

            // 离线 / 隐身账号仍可读历史、仍可收发消息（投递与授权不受在线状态影响）
            val history = stack.db.connection.prepareStatement(
                "SELECT COUNT(*) FROM message WHERE message_id = ?",
            ).use { statement ->
                statement.setString(1, messageId)
                statement.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
            history shouldBe 1L
            val afterOffline = stack.sendDirect(stack.accountA, stack.accountB, "隐身中仍可发送")
            afterOffline.isNotBlank() shouldBe true
            // 接收面事件仍投递给隐身的账号 B（不因在线状态被过滤）
            EventService(stack.db).eventsAfter(stack.accountB, 0, 200)
                .any { it.eventType == "message.created" && it.resourceId == afterOffline } shouldBe true
        }
    }

    @Test
    fun `push notification is suppressed for offline and invisible accounts only`() {
        val stack = Stack()
        val sent = mutableListOf<PushDeliveryRequest>()
        val adapter = object : PushAdapter {
            override val id: String get() = "simulated"
            override fun deliver(request: PushDeliveryRequest): PushDeliveryResult {
                sent.add(request)
                return PushDeliveryResult.Delivered()
            }
        }
        val notifier = MessagePushNotifier(
            dispatcher = PushNotificationDispatcher(adapter),
            executor = { it.run() },
            pushable = stack.presence::isPushable,
        )
        testApplication {
            stack.install(this)

            // B 初始 offline：A 发消息 → 通知被抑制（FR-STS-002 推送行为）
            val first = stack.sendDirect(stack.accountA, stack.accountB, "离线时")
            notifier.notifyNewMessage(stack.accountB, "conv-1", first)
            sent.shouldBeEmpty()
            notifier.suppressedCount() shouldBe 1L

            // B 切 online：同一动作照常投递
            stack.db.transaction {
                stack.presence.setPresence(
                    stack.accountB,
                    openchat.core.account.PresenceState.ONLINE,
                    "app",
                    null,
                    UtcClock.now(),
                )
            }
            val second = stack.sendDirect(stack.accountA, stack.accountB, "在线时")
            notifier.notifyNewMessage(stack.accountB, "conv-1", second)
            sent.size shouldBe 1
            // 载荷不含正文（SEC-010 同口径），只带取数线索
            sent.single().data.values.none { it.contains("在线时") } shouldBe true
            notifier.deliveredCount() shouldBe 1L

            // 切 invisible：再次抑制（离线与隐身同形）
            stack.db.transaction {
                stack.presence.setPresence(
                    stack.accountB,
                    openchat.core.account.PresenceState.INVISIBLE,
                    "app",
                    null,
                    UtcClock.now(),
                )
            }
            val third = stack.sendDirect(stack.accountA, stack.accountB, "隐身时")
            notifier.notifyNewMessage(stack.accountB, "conv-1", third)
            sent.size shouldBe 1
            notifier.suppressedCount() shouldBe 2L
        }
    }

    @Test
    fun `both faces return identical status and only caller state is addressable`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            client.writeStatus(stack.tokenA, """{"status":"online"}""", idempotencyKey = "parity-app")
                .status shouldBe HttpStatusCode.OK

            val appRead = client.readStatus(stack.tokenA)
            val agentRead = client.readStatus(stack.agentTokenA, base = "/api/agent/v1")
            appRead.status shouldBe HttpStatusCode.OK
            agentRead.status shouldBe HttpStatusCode.OK
            // CT-21 差分：两面 data 逐字段一致（R06 / 手册 2.12）
            dataOf(appRead.bodyAsText()) shouldBe dataOf(agentRead.bodyAsText())

            // Agent 面写同一状态同样 success 且状态生效（账号类型不改变能力 SEC-023）
            client.writeStatus(
                stack.agentTokenA, """{"status":"invisible"}""",
                base = "/api/agent/v1", idempotencyKey = "parity-agent",
            ).status shouldBe HttpStatusCode.OK
            field(client.readStatus(stack.tokenA).bodyAsText(), "status") shouldBe "invisible"
            field(client.readStatus(stack.tokenA).bodyAsText(), "source") shouldBe "agent"

            // 状态是账号级事实：A 的写入不改变 B 的状态
            // 账号级事实：A 的写入不改变 B 的状态（B 读自身状态走 App 面）
            field(client.readStatus(stack.tokenB).bodyAsText(), "status") shouldBe "offline"

            // 未登记取值 OCH-1007 明确拒绝，不静默回落（deactivating 由注销状态机驱动）
            val bad = client.writeStatus(
                stack.tokenA, """{"status":"deactivating"}""", idempotencyKey = "parity-bad",
            )
            // 契约字典登记的映射：OCH-1007 → 422（字段取值 / 类型不符）
            bad.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(bad.bodyAsText()) shouldBe "OCH-1007"

            // 未登记查询参数 OCH-1005（读面白名单为空）
            val badQuery = client.get("/api/app/v1/accounts/status?account_id=${stack.accountB}") {
                header(HttpHeaders.Authorization, stack.tokenA)
                header("X-Openchat-Api-Version", "v1")
            }
            badQuery.status shouldBe HttpStatusCode.BadRequest
            errorCode(badQuery.bodyAsText()) shouldBe "OCH-1005"

            // 版本门 OCH-4003（契约字典映射 409）
            client.readStatus(stack.tokenA, version = "v9").status shouldBe HttpStatusCode.Conflict
            errorCode(client.readStatus(stack.tokenA, version = "v9").bodyAsText()) shouldBe "OCH-4003"

            // 无凭证拒绝；写缺幂等键 OCH-1002
            client.get("/api/app/v1/accounts/status") {
                header("X-Openchat-Api-Version", "v1")
            }.status shouldBe HttpStatusCode.Unauthorized
            val noKey = client.patch("/api/app/v1/accounts/status") {
                header(HttpHeaders.Authorization, stack.tokenA)
                header("X-Openchat-Api-Version", "v1")
                contentType(ContentType.Application.Json)
                setBody("""{"status":"online"}""")
            }
            errorCode(noKey.bodyAsText()) shouldBe "OCH-1002"
        }
    }

    // ---------- 快照辅助 ----------

    /** 表的行数 + 全字段快照（逐行逐列，用于 FR-STS-002「零删除」的机器化证明）。 */
    private fun countAndSnapshot(db: SqliteDatabase, table: String): String =
        db.connection.createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM $table").use { rs ->
                val meta = rs.metaData
                val columns = (1..meta.columnCount).map { meta.getColumnName(it) }
                val rows = mutableListOf<String>()
                while (rs.next()) {
                    rows.add(columns.joinToString("|") { rs.getString(it) ?: "<null>" })
                }
                "${rows.size}:${rows.sorted().joinToString("\n")}"
            }
        }
}
