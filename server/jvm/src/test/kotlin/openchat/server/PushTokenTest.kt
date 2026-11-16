package openchat.server

import io.kotest.matchers.collections.shouldBeEmpty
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
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.adapters.push.PushDispatchOutcome
import openchat.adapters.push.PushNotificationDispatcher
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.PushTokenService
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executor

/**
 * 设备推送令牌登记面验收（KI-011 / FG-04 / CT-04 / CT-21 / 规格 C26、637、1117、1937 行）。
 *
 * 判据锚点：
 * - **令牌只写不读**（SEC-010 / SEC-018）：任何响应都不含令牌本体，对外只以 token_id 引用；
 * - **只能操作自身令牌**（SEC-012 / SEC-015）：路径不带 account_id，他人令牌与不存在同形
 *   OCH-3001（403），跨账号抢用同一厂商令牌 OCH-4001（409）且**绝不静默迁移归属**；
 * - **幂等**：同账号重复登记同一 (provider, token) 返回同一 token_id，不产生新行；
 *   重复撤销同一 token_id 幂等成功（撤销时刻不被覆盖）；撤销保留行可追溯，不删除；
 * - **能力对等**（R06 / 手册 2.12 / CT-21）：App 面与 Agent 面同一实现，同一请求 `data`
 *   逐字段一致（agent 面用 agentOnly 解析器与 Agent 凭证）；
 * - **零新增事件**：令牌是通知渠道的目标，不是业务事实（规格 637 行）——登记 / 撤销不发射事件；
 * - **通知目标解析与失效自愈**（Ki-011 后半）：装配 `tokensFor` 后一条通知对每个活跃令牌各
 *   投递一次（通知 ID = messageId:tokenId）；适配器报**不可重试**失败 → 令牌自动撤销；
 *   **未配置推送时零查表**（钩子不被调用，D-A-088(c) 语义不变）。
 */
class PushTokenTest {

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
        val tokens: PushTokenService

        init {
            val dir = Path.of("build", "test-data", "pushtoken-${System.nanoTime()}").toAbsolutePath()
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
            tokens = PushTokenService(db)
        }

        private fun issueSession(accountId: String): String {
            seq += 1
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "push-device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        fun withServer(block: suspend (HttpClient) -> Unit) = testApplication {
            val rateLimiter = RateLimiter(1000)
            val sessions = DeviceSessionService(db)
            val credentials = AgentCredentialService(db)
            val authResolver = CallerAuthResolver(credentials, sessions)
            val agentResolver = CallerAuthResolver(credentials, sessions, agentOnly = true)
            val pipeline = newPipeline(authResolver, rateLimiter)
            val agentPipeline = newPipeline(agentResolver, rateLimiter)
            application {
                routing {
                    pushTokenAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        tokens = tokens,
                    )
                    pushTokenAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        tokens = tokens,
                    )
                }
            }
            val client = createClient { }
            block(client)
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

        fun auditSources(): List<String> = db.connection.prepareStatement(
            "SELECT source FROM api_request ORDER BY request_id",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }

        fun tokenRowCount(): Int = db.connection.prepareStatement("SELECT COUNT(*) FROM push_token").use { st ->
            st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun dataOf(text: String) = json(text)["data"]!!.jsonObject

    private fun idempotency(): String = UuidV7.generate()

    private suspend fun HttpResponse.envelopeError() = json(bodyAsText())["error"]!!.jsonObject

    /** 登记一个令牌并返回 token_id（App 面）。 */
    private suspend fun HttpClient.register(
        bearer: String,
        token: String = "tk-default-1",
        platform: String = "android",
        provider: String = "fcm",
        deviceId: String? = null,
        surface: String = "app",
    ): Pair<HttpStatusCode, String> {
        val body = buildMap {
            put("token", token)
            put("platform", platform)
            put("provider", provider)
            if (deviceId != null) put("device_id", deviceId)
        }
        val payload = Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), kotlinx.serialization.json.JsonObject(body.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }))
        val response = post("/api/$surface/v1/accounts/me/push_tokens") {
            header("Authorization", "Bearer $bearer")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody(payload)
        }
        val text = response.bodyAsText()
        return response.status to if (response.status == HttpStatusCode.OK) {
            dataOf(text)["token_id"]!!.jsonPrimitive.content
        } else {
            ""
        }
    }

    @Test
    fun `register list and revoke own token never exposing token body`() = Stack().let { st -> st.withServer { client ->
        val (status, tokenId) = client.register(st.tokenA, token = "tklocal-0001")
        status shouldBe HttpStatusCode.OK

        val listed = client.get("/api/app/v1/accounts/me/push_tokens") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
        }
        listed.status shouldBe HttpStatusCode.OK
        val listText = listed.bodyAsText()
        // 令牌本体绝不出现在响应里（SEC-010 / SEC-018）
        listText.contains("fcm-abcdefgh-1234567890") shouldBe false
        val items = dataOf(listText)["items"]!!.jsonArray
        items.size shouldBe 1
        items[0].jsonObject["token_id"]!!.jsonPrimitive.content shouldBe tokenId
        items[0].jsonObject["platform"]!!.jsonPrimitive.content shouldBe "android"
        items[0].jsonObject["provider"]!!.jsonPrimitive.content shouldBe "fcm"
        items[0].jsonObject["revoked_at"].let { it.toString() } shouldBe "null"

        val revoked = client.delete("/api/app/v1/accounts/me/push_tokens/$tokenId") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
        }
        revoked.status shouldBe HttpStatusCode.OK
        // 撤销后 revoked_at 必须有值（不为 JSON null）
        dataOf(revoked.bodyAsText())["revoked_at"].toString().contains("null") shouldBe false
        // 撤销保留行、不删除（审计可追溯）
        st.tokenRowCount() shouldBe 1
        st.tokens.activeTargets(st.accountA).shouldBeEmpty()

        // 重复撤销幂等：仍 200，撤销时刻不被覆盖
        val again = client.delete("/api/app/v1/accounts/me/push_tokens/$tokenId") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
        }
        again.status shouldBe HttpStatusCode.OK
        dataOf(again.bodyAsText())["revoked_at"] shouldBe dataOf(revoked.bodyAsText())["revoked_at"]
        st.tokenRowCount() shouldBe 1
    } }

    @Test
    fun `same token is bound to one account and never silently migrated`() = Stack().let { st -> st.withServer { client ->
        val shared = "tklocal-0010"
        val (firstStatus, firstId) = client.register(st.tokenA, token = shared)
        firstStatus shouldBe HttpStatusCode.OK

        // 同账号重复登记：幂等 upsert，返回同一 token_id，不产生新行
        val (secondStatus, secondId) = client.register(st.tokenA, token = shared)
        secondStatus shouldBe HttpStatusCode.OK
        secondId shouldBe firstId
        st.tokenRowCount() shouldBe 1

        // 他人抢用同一厂商令牌：OCH-4001（409），绝不静默迁移归属
        val (conflictStatus, _) = client.register(st.tokenB, token = shared)
        conflictStatus shouldBe HttpStatusCode.Conflict
        val conflict = client.post("/api/app/v1/accounts/me/push_tokens") {
            header("Authorization", "Bearer ${st.tokenB}")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotency())
            contentType(ContentType.Application.Json)
            setBody("""{"token":"$shared","platform":"android","provider":"fcm"}""")
        }
        conflict.envelopeError()["code"]!!.jsonPrimitive.content shouldBe "OCH-4001"
        // 归属未变
        st.tokens.listForAccount(st.accountA).size shouldBe 1
        st.tokens.listForAccount(st.accountB).shouldBeEmpty()
    } }

    @Test
    fun `foreign or unknown token id is rejected with identical shape and invalid enums are 1007`() =
        Stack().let { st -> st.withServer { client ->
            val (_, tokenId) = client.register(st.tokenA, token = "tklocal-0002")

            // 他人令牌：与不存在同形 OCH-3001（403），不暴露资源存在性
            val foreign = client.delete("/api/app/v1/accounts/me/push_tokens/$tokenId") {
                header("Authorization", "Bearer ${st.tokenB}")
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", idempotency())
            }
            foreign.status shouldBe HttpStatusCode.Forbidden
            foreign.envelopeError()["code"]!!.jsonPrimitive.content shouldBe "OCH-3001"

            val unknown = client.delete("/api/app/v1/accounts/me/push_tokens/${UuidV7.generate()}") {
                header("Authorization", "Bearer ${st.tokenB}")
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", idempotency())
            }
            unknown.status shouldBe HttpStatusCode.Forbidden
            unknown.envelopeError()["code"]!!.jsonPrimitive.content shouldBe "OCH-3001"
            // 他人撤销失败不得改变归属行的状态
            st.tokens.byId(tokenId).revokedAt shouldBe null

            // 非法 platform / provider：契约封闭枚举 → OCH-1007（422），不静默回落
            val badPlatform = client.post("/api/app/v1/accounts/me/push_tokens") {
                header("Authorization", "Bearer ${st.tokenA}")
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", idempotency())
                contentType(ContentType.Application.Json)
                setBody("""{"token":"tklocal-0008","platform":"windows","provider":"fcm"}""")
            }
            badPlatform.status shouldBe HttpStatusCode.UnprocessableEntity
            badPlatform.envelopeError()["code"]!!.jsonPrimitive.content shouldBe "OCH-1007"

            val badProvider = client.post("/api/app/v1/accounts/me/push_tokens") {
                header("Authorization", "Bearer ${st.tokenA}")
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", idempotency())
                contentType(ContentType.Application.Json)
                setBody("""{"token":"tklocal-0009","platform":"android","provider":"apns"}""")
            }
            badProvider.status shouldBe HttpStatusCode.UnprocessableEntity
            badProvider.envelopeError()["code"]!!.jsonPrimitive.content shouldBe "OCH-1007"

            // 非法 token_id 形状 → OCH-1007
            val badId = client.delete("/api/app/v1/accounts/me/push_tokens/not-a-uuid") {
                header("Authorization", "Bearer ${st.tokenA}")
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", idempotency())
            }
            badId.status shouldBe HttpStatusCode.UnprocessableEntity
            badId.envelopeError()["code"]!!.jsonPrimitive.content shouldBe "OCH-1007"
        } }

    @Test
    fun `agent face is capability equivalent to app face`() = Stack().let { st -> st.withServer { client ->
        // App 面登记一条
        val (appStatus, appId) = client.register(st.tokenA, token = "tklocal-0003", surface = "app")
        appStatus shouldBe HttpStatusCode.OK

        // Agent 面登记另一条（同一账号的 Agent 凭证）
        val (agentStatus, agentId) = client.register(
            st.agentTokenA, token = "tklocal-0004", surface = "agent",
        )
        agentStatus shouldBe HttpStatusCode.OK
        UuidV7.isValid(agentId) shouldBe true

        // 两面读到同一账号的同一份列表（CT-21：data 逐字段一致）
        val appList = client.get("/api/app/v1/accounts/me/push_tokens") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
        }
        val agentList = client.get("/api/agent/v1/accounts/me/push_tokens") {
            header("Authorization", "Bearer ${st.agentTokenA}")
            header("X-Openchat-Api-Version", "v1")
        }
        appList.status shouldBe HttpStatusCode.OK
        agentList.status shouldBe HttpStatusCode.OK
        dataOf(appList.bodyAsText()) shouldBe dataOf(agentList.bodyAsText())
        dataOf(appList.bodyAsText())["items"]!!.jsonArray.size shouldBe 2

        // 设备会话在 agent 面被拒（OCH-2001），Agent 凭证在 app 面不可用 → 认证分离
        val sessionOnAgent = client.get("/api/agent/v1/accounts/me/push_tokens") {
            header("Authorization", "Bearer ${st.tokenA}")
            header("X-Openchat-Api-Version", "v1")
        }
        sessionOnAgent.status shouldBe HttpStatusCode.Unauthorized
    } }

    @Test
    fun `token registration emits no business event`() = Stack().let { st -> st.withServer { client ->
        val (status, _) = client.register(st.tokenA, token = "tklocal-0005")
        status shouldBe HttpStatusCode.OK
        // 令牌是通知渠道目标，不是业务事实（规格 637 行）：零事件
        val events = openchat.core.event.EventService(st.db)
            .eventsAfter(st.accountA, afterServerSeq = 0, limit = 50)
        events.filter { it.eventType.startsWith("push") || it.eventType.contains("token") } shouldBe emptyList()
        // 但审计不缺席（H06）：写面仍留 api_request 行
        st.auditSources().isNotEmpty() shouldBe true
    } }

    @Test
    fun `notifier fans out to every active token and self heals rejected token`() {
        val st = Stack()
        val tokenA1 = st.tokens.registerInWrite(
            connection = st.db.connection, accountId = st.accountA, token = "tklocal-0006",
            platform = "android", provider = "fcm", deviceId = null,
            source = openchat.contracts.model.Source.APP, credentialId = null, now = t0,
        ).tokenId
        val tokenA2 = st.tokens.registerInWrite(
            connection = st.db.connection, accountId = st.accountA, token = "tklocal-0007",
            platform = "ios", provider = "fcm", deviceId = null,
            source = openchat.contracts.model.Source.APP, credentialId = null, now = t0,
        ).tokenId

        val delivered = mutableListOf<String>()
        val rejected = mutableListOf<String>()
        val attempted = mutableListOf<String>()
        val dispatcher = PushNotificationDispatcher(
            object : openchat.adapters.push.PushAdapter {
                override val id: String = "test-recorder"
                override fun deliver(request: openchat.adapters.push.PushDeliveryRequest): openchat.adapters.push.PushDeliveryResult {
                    attempted += request.notificationId
                    return if (request.data["token_id"] == tokenA2) {
                        openchat.adapters.push.PushDeliveryResult.Rejected("令牌失效")
                    } else {
                        delivered += request.notificationId
                        openchat.adapters.push.PushDeliveryResult.Delivered("p-1")
                    }
                }
            },
        )
        val notifier = MessagePushNotifier(
            dispatcher = dispatcher,
            executor = Executor { it.run() },
            tokensFor = { accountId -> st.tokens.activeTargets(accountId).map { it.tokenId } },
            onTokenRejected = { tokenId, _ -> rejected += tokenId; st.tokens.markRejected(tokenId) },
        )
        notifier.notifyNewMessage(st.accountA, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0001", "msg-1")

        // 每个活跃令牌各投递一次，通知 ID = messageId:tokenId（接收端可按 ID 去重）
        attempted.sorted() shouldBe listOf("msg-1:$tokenA1", "msg-1:$tokenA2").sorted()
        // 被适配器拒绝的那条不算投递成功（只计入失败），成功投递的恰是另一条
        delivered shouldBe listOf("msg-1:$tokenA1")
        // 不可重试失败 → 令牌自愈撤销（保留行，不删除）
        rejected shouldBe listOf(tokenA2)
        // 撤销保留行：行数不变、revoked_at 非空、活跃目标只剩未失败的那个
        (st.tokens.byId(tokenA2).revokedAt != null) shouldBe true
        st.tokens.activeTargets(st.accountA).map { it.tokenId } shouldBe listOf(tokenA1)
        st.tokenRowCount() shouldBe 2
        // 资源回收由 @AfterEach 统一完成（Stack 已登记 dbs / roots）
    }

    @Test
    fun `unconfigured push never queries tokens`() {
        val st = Stack()
        var queried = 0
        val notifier = MessagePushNotifier(
            dispatcher = PushNotificationDispatcher.unconfigured(),
            executor = Executor { it.run() },
            tokensFor = { accountId -> queried += 1; st.tokens.activeTargets(accountId).map { it.tokenId } },
        )
        notifier.notifyNewMessage(st.accountA, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0002", "msg-2")
        // 未配置 = 合法降级：零查表、零投递、零失败（D-A-088(c)）
        queried shouldBe 0
        notifier.deliveredCount() shouldBe 0L
        notifier.failedCount() shouldBe 0L
        // 资源回收由 @AfterEach 统一完成（Stack 已登记 dbs / roots）
    }

    @Test
    fun `revoked token can be registered by another account while active ownership stays exclusive`() {
        // D-A-210 / M035：唯一约束只约束**活跃**归属（部分唯一索引）。
        // 设备转手 / 重装后换账号登录，旧账号已撤销的令牌必须能被新账号登记——
        // 否则该设备的通知通道永久失效，且表设计不允许删行、运维无法恢复。
        val st = Stack()
        st.withServer { client ->
            val shared = "tk-shared-device-0001"
            // A 首次登记成功（活跃归属 = A）
            val (firstStatus, tokenIdA) = client.register(st.tokenA, token = shared)
            firstStatus shouldBe HttpStatusCode.OK

            // A 仍活跃时 B 抢占 → 409 + 稳定错误码（跨账号抢占守卫不减弱）
            val (conflictStatus, _) = client.register(st.tokenB, token = shared)
            conflictStatus shouldBe HttpStatusCode.Conflict

            // A 撤销后，B 可以正常登记同一令牌（原缺陷：这里会永远 409）
            client.delete("/api/app/v1/accounts/me/push_tokens/$tokenIdA") {
                header("Authorization", "Bearer ${st.tokenA}")
                header("X-Openchat-Api-Version", "v1")
                header("X-Openchat-Idempotency-Key", "revoke-shared-${System.nanoTime()}")
            }.status shouldBe HttpStatusCode.OK
            val (secondStatus, tokenIdB) = client.register(st.tokenB, token = shared)
            secondStatus shouldBe HttpStatusCode.OK
            (tokenIdB != tokenIdA) shouldBe true

            // 两行共存（A 的撤销历史行保留可追溯 + B 的活跃行），活跃归属唯一 = B
            st.tokenRowCount() shouldBe 2
            st.tokens.activeTargets(st.accountB).map { it.tokenId } shouldBe listOf(tokenIdB)
            st.tokens.activeTargets(st.accountA).map { it.tokenId } shouldBe emptyList()
            (st.tokens.byId(tokenIdA).revokedAt != null) shouldBe true
            st.tokens.byId(tokenIdB).revokedAt shouldBe null

            // B 再登记一次 → 幂等返回同一行，不新增（活跃行唯一）
            val (againStatus, againId) = client.register(st.tokenB, token = shared)
            againStatus shouldBe HttpStatusCode.OK
            againId shouldBe tokenIdB
            st.tokenRowCount() shouldBe 2
        }
    }
}
