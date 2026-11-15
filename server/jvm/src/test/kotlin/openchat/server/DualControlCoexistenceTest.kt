package openchat.server

import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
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
import openchat.core.conversation.ConversationListReadModel
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 真人与 Agent 并存控制验收（T-P6-08 / H06 / AC-33 / 规格 4.1 C53 / 13.8 / 20.3 / 10.16.6）。
 *
 * 判据锚点（计划书 7.5 第 389 行 DoD「并发写入按序号生效；停用立即生效」）：
 * - **并存控制**（C53 / 13.8）：同一账号可被真人设备会话与多份 Agent 凭证同时驱动；每次写
 *   都记录真实 `source`（app / agent）与凭证 ID，两条来源的写各自留一行审计；
 * - **冲突以服务端序号为准**（20.3 / 10.16.6）：并发写同一账号的展示状态时，最终生效值恒为
 *   **服务端序号最大**的那次写的值——与请求发起先后、客户端自述时间无关；序号全局单调、
 *   无重复无缺口；每条请求都保留自己的审计行（后写覆盖展示状态不抹掉前一条审计）；
 * - **CFG-34 两态**（10.16.6 重评判据）：受门控的出参（消息视图的 `source` / `credential_id`）
 *   开启时回显、关闭时为空，**但审计行照写、`source` 与 `credential_id` 列有值**，幂等命中的
 *   首次结果与服务端序号判定完全不变——两态下错误码与字段语义零漂移（状态视图的 `source`
 *   是契约必填项，两态均如实下发，判据落在审计与序号而不在字段消失）；
 * - **一键停用立即生效**（H07 / SEC-019）：`disableAllForAccount` 之后，同一账号 Agent 凭证的
 *   下一笔写立即 OCH-2004；此前已提交的写**不回滚**（审计行与业务行都在）；真人设备会话的
 *   写不受影响（作用域隔离，T-P2-04 先例）。
 *
 * 全部经**真实 HTTP 路由**与真实标准写管线（真实 SQLite / 真实认证解析），不复用领域单点调用
 * ——T-P2-04 已在领域层覆盖同一判据，本任务补的是「路由 + 认证 + 来源标注 + 停用」整链路面。
 */
class DualControlCoexistenceTest {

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

    /** 测试环境：甲（真人账号，持设备会话 + 两份 Agent 凭证）与乙（真人账号，设备会话）。 */
    private inner class Stack(val sourceTagEnabled: Boolean = true) {
        val db: SqliteDatabase
        val accountA: String
        val accountB: String
        val deviceTokenA: String
        val deviceTokenB: String
        val agentTokenA1: String
        val agentTokenA2: String
        val credentialIdA1: String
        val conversationId: String
        val credentials: AgentCredentialService

        init {
            val dir = Path.of("build", "test-data", "dualcontrol-${System.nanoTime()}").toAbsolutePath()
            Files.createDirectories(dir)
            roots.add(dir)
            db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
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
            accountA = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            accountB = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "乙").accountId
            val requests = RelationRequestService(db)
            val request = requests.send(accountA, accountB, idempotencyKey = "rel-key", now = t0)
            requests.accept(request.requestId, accountB, now = t0)
            conversationId = ConversationService(db).ensureDirect(accountA, accountB, now = t0).conversationId
            deviceTokenA = issueSession(accountA)
            deviceTokenB = issueSession(accountB)
            credentials = AgentCredentialService(db)
            // 以真实时钟签发（认证校验用当前时间，固定 t0 会即刻过期）
            val issued1 = credentials.issue(accountA, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now())
            credentialIdA1 = issued1.credential.credentialId
            agentTokenA1 = issued1.token
            agentTokenA2 = credentials.issue(accountA, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now()).token
        }

        private fun issueSession(accountId: String): String {
            seq += 1
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "dual-device-$seq",
                sessionTtlSeconds = 3_600,
                now = UtcClock.now(),
            ).accessToken
        }

        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val fullResolver = CallerAuthResolver(credentials, DeviceSessionService(db))
            val agentResolver = CallerAuthResolver(credentials, DeviceSessionService(db), agentOnly = true)
            val fullPipeline = pipeline(fullResolver, rateLimiter)
            val agentPipeline = pipeline(agentResolver, rateLimiter)
            test.application {
                routing {
                    accountStatusAppV1(
                        pipeline = fullPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = fullResolver,
                        presence = openchat.core.account.AccountPresenceService(db),
                    )
                    accountStatusAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        presence = openchat.core.account.AccountPresenceService(db),
                    )
                    appV1(
                        pipeline = fullPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = fullResolver,
                        conversations = ConversationService(db),
                        messages = MessageService(db),
                        readPositions = ReadPositionService(db),
                        conversationList = ConversationListReadModel(db),
                        syncService = ConversationSyncService(db),
                        lifecycle = MessageLifecycleService(db),
                        cursorCodec = OpaqueCursorCodec("dual-control-cursor".toByteArray()),
                        sessionDefaultLimit = 30,
                        searchDefaultLimit = 30,
                        maxLimit = 50,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = sourceTagEnabled,
                    )
                    agentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        conversations = ConversationService(db),
                        messages = MessageService(db),
                        readPositions = ReadPositionService(db),
                        conversationList = ConversationListReadModel(db),
                        syncService = ConversationSyncService(db),
                        lifecycle = MessageLifecycleService(db),
                        cursorCodec = OpaqueCursorCodec("dual-control-cursor".toByteArray()),
                        sessionDefaultLimit = 30,
                        searchDefaultLimit = 30,
                        maxLimit = 50,
                        recallWindowSeconds = 120,
                        sourceTagEnabled = sourceTagEnabled,
                    )
                }
            }
            return test.createClient { }
        }

        private fun pipeline(authResolver: CallerAuthResolver, rateLimiter: RateLimiter) = WritePipeline(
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

        /** 审计行视图（按 occurred_at、request_id 排序；只读）。 */
        fun auditRows(): List<AuditRow> {
            val out = mutableListOf<AuditRow>()
            db.connection.prepareStatement(
                "SELECT request_id, account_id, credential_id, source, endpoint, result, server_seq, " +
                    "idempotency_key FROM api_request ORDER BY occurred_at, request_id",
            ).use { statement ->
                statement.executeQuery().use { rs ->
                    while (rs.next()) {
                        out.add(
                            AuditRow(
                                requestId = rs.getString("request_id"),
                                accountId = rs.getString("account_id"),
                                credentialId = rs.getString("credential_id"),
                                source = rs.getString("source"),
                                endpoint = rs.getString("endpoint"),
                                result = rs.getString("result"),
                                serverSeq = rs.getObject("server_seq")?.let { (it as Number).toLong() },
                                idempotencyKey = rs.getString("idempotency_key"),
                            ),
                        )
                    }
                }
            }
            return out
        }
    }

    data class AuditRow(
        val requestId: String,
        val accountId: String?,
        val credentialId: String?,
        val source: String,
        val endpoint: String,
        val result: String,
        val serverSeq: Long?,
        val idempotencyKey: String?,
    )

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.patchStatus(
        token: String,
        status: String,
        base: String = "/api/app/v1",
        idempotencyKey: String = "status-${System.nanoTime()}",
    ): HttpResponse = patch("$base/accounts/status") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"status":"$status"}""")
    }

    private suspend fun HttpClient.readStatus(token: String, base: String = "/api/app/v1"): HttpResponse =
        get("$base/accounts/status") {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
        }

    private suspend fun HttpClient.send(
        token: String,
        to: String,
        content: String,
        base: String = "/api/app/v1",
        idempotencyKey: String = "msg-${System.nanoTime()}",
    ): HttpResponse = post("$base/messages") {
        header(HttpHeaders.Authorization, token)
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"to_account_id":"$to","content":"$content"}""")
    }

    private fun dataOf(body: String): JsonObject =
        Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun metaOf(body: String): JsonObject =
        Json.parseToJsonElement(body).jsonObject["meta"]!!.jsonObject

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    // ---------- ① 并存控制：两条来源各带自己的 source 与凭证 ID ----------

    @Test
    fun `human session and agent credentials drive the same account with their own source and audit`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 真人设备会话写状态 → source=app（AccountStatusView 无 credential_id 字段，
            // 凭证绑定关系由审计行断言，见下）
            val byHuman = client.patchStatus(stack.deviceTokenA, "online", idempotencyKey = "human-online")
            byHuman.status shouldBe HttpStatusCode.OK
            val humanData = dataOf(byHuman.bodyAsText())
            humanData["source"]!!.jsonPrimitive.content shouldBe "app"
            humanData["account_id"]!!.jsonPrimitive.content shouldBe stack.accountA

            // Agent 凭证写同一账号状态 → source=agent
            val byAgent = client.patchStatus(
                stack.agentTokenA1, "invisible", base = "/api/agent/v1", idempotencyKey = "agent-invisible",
            )
            byAgent.status shouldBe HttpStatusCode.OK
            val agentData = dataOf(byAgent.bodyAsText())
            agentData["source"]!!.jsonPrimitive.content shouldBe "agent"
            agentData["account_id"]!!.jsonPrimitive.content shouldBe stack.accountA

            // 同一账号的最终状态以后写入者为准（序号更大），且读面两面对等
            val read = client.readStatus(stack.deviceTokenA)
            dataOf(read.bodyAsText())["status"]!!.jsonPrimitive.content shouldBe "invisible"
            dataOf(client.readStatus(stack.agentTokenA1, base = "/api/agent/v1").bodyAsText()) shouldBe dataOf(
                read.bodyAsText(),
            )

            // 消息面同样：两条来源各带自己的 source / credential_id
            val appMessage = dataOf(
                client.send(stack.deviceTokenA, stack.accountB, "真人发的").bodyAsText(),
            )
            appMessage["source"]!!.jsonPrimitive.content shouldBe "app"
            val agentMessage = dataOf(
                client.send(
                    stack.agentTokenA2, stack.accountB, "Agent 发的",
                    base = "/api/agent/v1", idempotencyKey = "agent-msg",
                ).bodyAsText(),
            )
            agentMessage["source"]!!.jsonPrimitive.content shouldBe "agent"

            // 审计行逐条各自带真实来源与凭证 ID（H06：每次写都留痕）
            val rows = stack.auditRows()
            val humanRows = rows.filter { it.endpoint == "PATCH /api/app/v1/accounts/status" }
            val agentRows = rows.filter { it.endpoint == "PATCH /api/agent/v1/accounts/status" }
            humanRows.size shouldBe 1
            agentRows.size shouldBe 1
            humanRows.single().source shouldBe "app"
            humanRows.single().accountId shouldBe stack.accountA
            humanRows.single().credentialId shouldNotBe null
            humanRows.single().credentialId shouldNotBe stack.credentialIdA1
            agentRows.single().source shouldBe "agent"
            agentRows.single().accountId shouldBe stack.accountA
            agentRows.single().credentialId shouldBe stack.credentialIdA1
            rows.count { it.endpoint.endsWith("/messages") } shouldBe 2
        }
    }

    // ---------- ② 冲突序号：并发写按服务端序号生效 ----------

    @Test
    fun `concurrent writes resolve by server sequence and every attempt keeps its audit row`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val threads = 6
            val pool = Executors.newFixedThreadPool(threads)
            val start = CountDownLatch(1)
            try {
                // 三真人面 + 三 Agent 面并发写同一账号状态，同一目标值以收敛最终状态
                val inputs = (1..threads).map { index ->
                    val agent = index % 2 == 0
                    val status = if (agent) "online" else "offline"
                    Triple(index, agent, status)
                }
                val futures = inputs.map { (index, agent, status) ->
                    pool.submit(
                        Callable {
                            start.await()
                            runBlockingCall {
                                client.patchStatus(
                                    if (agent) stack.agentTokenA1 else stack.deviceTokenA,
                                    status,
                                    base = if (agent) "/api/agent/v1" else "/api/app/v1",
                                    idempotencyKey = "concurrent-$index",
                                )
                            }
                        },
                    )
                }
                start.countDown()
                val responses = futures.map { it.get(60, TimeUnit.SECONDS) }
                responses.forEach { it.status shouldBe HttpStatusCode.OK }

                // 每条请求都保留自己的审计行（后写覆盖展示状态，但不抹掉前一条审计）
                val statusRows = stack.auditRows().filter { it.endpoint.endsWith("/accounts/status") }
                statusRows.size shouldBe threads
                statusRows.forEach {
                    it.result shouldBe "ok"
                    it.serverSeq shouldNotBe null
                    it.accountId shouldBe stack.accountA
                }
                // 服务端序号无重复（并发下由写临界区保证每次写恰分配一个新序号）；
                // 审计行查询序按 (occurred_at, request_id) 与写入序无关，故这里只断言唯一性，
                // 单调性由「最终状态 = 最大序号那次写的目标值」间接判定
                val seqs = statusRows.map { it.serverSeq!! }
                seqs.distinct().size shouldBe seqs.size
                seqs.size shouldBe threads

                // 最终展示状态 = 服务端序号最大的那次写的目标值（20.3：冲突以服务端序号为准）
                val maxSeqRow = statusRows.maxByOrNull { it.serverSeq!! }!!
                val winnerIsAgent = maxSeqRow.source == "agent"
                val finalStatus = dataOf(client.readStatus(stack.deviceTokenA).bodyAsText())["status"]!!
                    .jsonPrimitive.content
                finalStatus shouldBe if (winnerIsAgent) "online" else "offline"

                // 同一幂等键并发重放：只执行一次领域写，返回同一首次结果，但每次请求各留一行审计
                val replayKey = "replay-same-key"
                val beforeReplay = stack.auditRows().size
                val replays = (1..3).map {
                    pool.submit(
                        Callable {
                            start.await()
                            runBlockingCall {
                                client.patchStatus(stack.deviceTokenA, "invisible", idempotencyKey = replayKey)
                            }
                        },
                    )
                }
                // 第二轮直接执行（latch 已放行，新线程仍会立刻通过 await）
                val replayResponses = replays.map { it.get(60, TimeUnit.SECONDS) }
                replayResponses.forEach { it.status shouldBe HttpStatusCode.OK }
                replayResponses.map { dataOf(it.bodyAsText())["changed_at"]!!.jsonPrimitive.content }
                    .distinct().size shouldBe 1
                val replayRows = stack.auditRows().drop(beforeReplay)
                replayRows.size shouldBe 3 // 三次请求各一行审计
                replayRows.all { it.idempotencyKey == replayKey } shouldBe true
                replayRows.all { it.result == "ok" } shouldBe true
                // 只执行一次领域写：三次重放的服务端序号逐一致（命中首次结果，不分配新序号）
                replayRows.map { it.serverSeq }.distinct().size shouldBe 1
            } finally {
                pool.shutdownNow()
            }
        }
    }

    // ---------- ③ CFG-34 两态：关闭时响应无 source，但审计照写、序号与幂等判定不变 ----------

    /**
     * CFG-34 两态（10.16.6 重评判据）。来源标注的门控面是**受 CFG-34 约束的出参**
     * （消息视图的 `source` / `credential_id`，契约里二者本就可空）；`AccountStatusView.source`
     * 在契约中为必填枚举（FR-STS-001「状态变更必须记录来源」），因此状态面的两态判据落在
     * 「审计行照写 + 业务事实与序号不变」，而不是「字段是否消失」——不改契约、不放宽判据。
     */
    @Test
    fun `CFG-34 off hides source in responses while audit idempotency and sequence stay unchanged`() {
        var offKeys: Set<String> = emptySet()
        var offData: JsonObject = JsonObject(emptyMap())
        val off = Stack(sourceTagEnabled = false)
        testApplication {
            val client = off.install(this)

            // 关闭态消息出参：source / credential_id 不回显（契约允许为空）
            val sent = client.send(off.deviceTokenA, off.accountB, "关闭态消息", idempotencyKey = "cfg34-off")
            sent.status shouldBe HttpStatusCode.OK
            offData = dataOf(sent.bodyAsText())
            offKeys = offData.keys
            offData["source"] shouldBe null
            offData["credential_id"] shouldBe null
            // 业务事实与服务端序号一字不少（10.16.6：序号冲突判定仍必须通过）
            offData["message_id"]!!.jsonPrimitive.content.isNotBlank() shouldBe true
            offData["server_seq"]!!.jsonPrimitive.content.toLong() shouldBeGreaterThan 0L
            metaOf(sent.bodyAsText())["server_seq"]!!.jsonPrimitive.content.toLong() shouldBeGreaterThan 0L

            // 审计行本身仍必须写入，且 source / credential_id 列有值（10.16.6 明确要求）
            val rows = off.auditRows().filter { it.endpoint == "POST /api/app/v1/messages" }
            rows.size shouldBe 1
            rows.single().source shouldBe "app"
            rows.single().credentialId shouldNotBe null
            rows.single().result shouldBe "ok"
            rows.single().serverSeq shouldNotBe null

            // 幂等判定不变：同键同参重放返回同一首次结果（仍无 source 字段，语义零漂移）
            val replay = client.send(off.deviceTokenA, off.accountB, "关闭态消息", idempotencyKey = "cfg34-off")
            replay.status shouldBe HttpStatusCode.OK
            dataOf(replay.bodyAsText())["message_id"]!!.jsonPrimitive.content shouldBe
                offData["message_id"]!!.jsonPrimitive.content
            dataOf(replay.bodyAsText())["source"] shouldBe null

            // 序号冲突判定不变：同键不同参仍 OCH-4001（两态错误码语义不得漂移）
            val conflict = client.send(off.deviceTokenA, off.accountB, "换了内容", idempotencyKey = "cfg34-off")
            conflict.status shouldBe HttpStatusCode.Conflict
            errorCode(conflict.bodyAsText()) shouldBe "OCH-4001"

            // 状态面：契约要求 source 必填（FR-STS-001），关闭态仍如实下发来源，
            // 但审计行与序号判定同样不因开关而变——两态的唯一差别在受门控的出参字段
            val status = client.patchStatus(off.deviceTokenA, "online", idempotencyKey = "cfg34-status")
            status.status shouldBe HttpStatusCode.OK
            dataOf(status.bodyAsText())["source"]!!.jsonPrimitive.content shouldBe "app"
            off.auditRows().count { it.endpoint == "PATCH /api/app/v1/accounts/status" } shouldBe 1
        }

        // 开启态：同一请求只多出 source / credential_id 两个字段，其余逐字段语义一致
        val on = Stack(sourceTagEnabled = true)
        testApplication {
            val client = on.install(this)
            val sent = client.send(on.deviceTokenA, on.accountB, "开启态消息", idempotencyKey = "cfg34-on")
            sent.status shouldBe HttpStatusCode.OK
            val onData = dataOf(sent.bodyAsText())
            onData["source"]!!.jsonPrimitive.content shouldBe "app"
            onData["credential_id"] shouldNotBe null
            onData.keys - setOf("source", "credential_id") shouldBe offKeys
            // 关闭态不是「换掉了字段」也不是「清空了业务字段」，唯独少了受门控的两个
            offData.keys shouldBe onData.keys - setOf("source", "credential_id")
        }
    }

    // ---------- ④ 一键停用立即生效 ----------

    @Test
    fun `one click disable takes effect immediately without rollback and leaves the device session working`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 停用前：Agent 凭证可写，真人会话可写
            val beforeAgent = client.send(
                stack.agentTokenA1, stack.accountB, "停用前",
                base = "/api/agent/v1", idempotencyKey = "before-agent",
            )
            beforeAgent.status shouldBe HttpStatusCode.OK
            val agentSeqBefore = metaOf(beforeAgent.bodyAsText())["server_seq"]!!.jsonPrimitive.content.toLong()

            // 一键停用该账号全部 Agent 凭证
            stack.credentials.disableAllForAccount(stack.accountA, now = UtcClock.now()) shouldBe 2

            // 立即生效：两份 Agent 凭证的下一笔写都被 OCH-2004 拒绝（不是 401，也不落到领域层）
            listOf(stack.agentTokenA1, stack.agentTokenA2).forEachIndexed { index, token ->
                val rejected = client.patchStatus(
                    token, "online", base = "/api/agent/v1", idempotencyKey = "after-disable-$index",
                )
                rejected.status shouldBe HttpStatusCode.Unauthorized
                errorCode(rejected.bodyAsText()) shouldBe "OCH-2004"
            }

            // 已完成结果不回滚：停用前的业务行与审计行都在，序号不变
            val messageRow = stack.db.connection.prepareStatement(
                "SELECT server_seq FROM message WHERE sender_account_id = ? ORDER BY server_seq DESC LIMIT 1",
            ).use { statement ->
                statement.setString(1, stack.accountA)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getLong("server_seq") else 0L }
            }
            messageRow shouldBe agentSeqBefore
            val auditBefore = stack.auditRows().filter { it.endpoint == "POST /api/agent/v1/messages" }
            auditBefore.size shouldBe 1
            auditBefore.single().result shouldBe "ok"
            auditBefore.single().source shouldBe "agent"

            // 真人设备会话不受影响（作用域隔离：一键停用只作用于 Agent 凭证）
            val humanAfter = client.send(
                stack.deviceTokenA, stack.accountB, "停用后真人仍可写", idempotencyKey = "after-human",
            )
            humanAfter.status shouldBe HttpStatusCode.OK
            dataOf(humanAfter.bodyAsText())["source"]!!.jsonPrimitive.content shouldBe "app"
            // 停用的 Agent 凭证也不产生审计行（无已认证身份，D-A-026）
            stack.auditRows().none { it.result == "OCH-2004" } shouldBe true
        }
    }

    // ---------- 辅助 ----------

    /** 在阻塞线程里跑挂起请求（Ktor 客户端 API 是 suspend 的）。 */
    private fun <T> runBlockingCall(block: suspend () -> T): T =
        kotlinx.coroutines.runBlocking { block() }
}
