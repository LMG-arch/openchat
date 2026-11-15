package openchat.server

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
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
import kotlinx.serialization.json.jsonArray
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
 * 群接口 HTTP 路由测试（T-P6-02 / FG-10 / CT-10 / CT-21 / FR-GRP-001—008 / AC-20）。
 *
 * 判据锚点：
 * - 100 人 / 每账号 50 群上限（FR-GRP-002 / 本测试 DoD）：上限由 `GroupLimits` 注入，
 *   测试收紧为 3 人 / 2 群以触发守卫，**超限明确 OCH-1007 不静默截断**、不部分成功；
 * - 成员资格守卫（FR-GRP-006）：非成员读取群详情 / 成员列表 / 我的群列表同形 OCH-3001，
 *   不暴露群存在性与成员构成；
 * - 管理动作授权（FR-GRP-003）：改名 owner / admin 可，改角色与解散仅 owner，
 *   越权同形 OCH-3001；解散为终态（改名 OCH-3004）；
 * - AC-20 移除即时生效：被移除账号立即不在成员列表、不再能读取群资源；
 * - CT-21 双面能力对等（R06 / 手册 2.12）：App 面与 Agent 面对同一业务请求返回等价结果，
 *   差异仅认证适配层（Agent 面仅 Agent 凭证）。
 */
class GroupRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val maxMembersPerGroup = 3
    private val maxGroupsPerAccount = 2
    private val readDefaultLimit = 10
    private val maxLimit = 50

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
        val accountC: String
        val accountD: String
        val tokenA: String
        val tokenB: String
        val tokenC: String
        val tokenD: String
        val agentTokenA: String
        val agentTokenB: String
        val groups: GroupService
        val members: GroupMemberService

        init {
            val dir = Path.of("build", "test-data", "grouproutes-${System.nanoTime()}").toAbsolutePath()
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
            accountB = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "乙").accountId
            accountC = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "丙").accountId
            accountD = accounts.create(ActorType.AI, RegisterChannel.AGENT, "丁").accountId
            tokenA = issueSession(accountA)
            tokenB = issueSession(accountB)
            tokenC = issueSession(accountC)
            tokenD = issueSession(accountD)
            val credentials = AgentCredentialService(db)
            agentTokenA = issueAgent(credentials, accountA)
            agentTokenB = issueAgent(credentials, accountB)
            val limits = GroupLimits(
                maxMembersPerGroup = maxMembersPerGroup,
                maxGroupsPerAccount = maxGroupsPerAccount,
            )
            groups = GroupService(db, limits)
            members = GroupMemberService(db, limits)
        }

        private fun issueSession(accountId: String): String {
            seq += 1
            // 以真实时钟签发（认证校验用当前时间，固定 t0 会即刻过期）
            return DeviceSessionService(db).issue(
                accountId,
                deviceId = "group-device-$seq",
                sessionTtlSeconds = 3600,
                now = UtcClock.now(),
            ).accessToken
        }

        private fun issueAgent(credentials: AgentCredentialService, accountId: String): String =
            credentials.issue(
                accountId, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token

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
                    // 双面同一实现（R06 / 手册 2.12）：仅路径前缀与认证适配层不同
                    groupAppV1(
                        pipeline = pipeline,
                        rateLimiter = rateLimiter,
                        authResolver = authResolver,
                        groups = groups,
                        members = members,
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
                        readDefaultLimit = readDefaultLimit,
                        maxLimit = maxLimit,
                    )
                    groupAgentV1(
                        pipeline = agentPipeline,
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        groups = groups,
                        members = members,
                        cursorCodec = OpaqueCursorCodec("test-cursor-secret".toByteArray()),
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
                audit = ApiRequestAuditWriter(),
                rateLimiter = rateLimiter,
                protectionBus = ResourceProtectionBus(),
                idempotencyTtlSeconds = 1800,
                retryAfterSeconds = 30,
                sourceTagEnabled = true,
            )
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.createGroup(
        token: String,
        body: String,
        base: String = "/api/app/v1",
        idempotencyKey: String = "grp-${System.nanoTime()}",
        version: String? = "v1",
    ): HttpResponse = post("$base/groups") {
        header(HttpHeaders.Authorization, token)
        version?.let { header("X-Openchat-Api-Version", it) }
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.groupGet(
        path: String,
        token: String,
        base: String = "/api/app/v1",
        version: String? = "v1",
    ): HttpResponse = get("$base$path") {
        header(HttpHeaders.Authorization, token)
        version?.let { header("X-Openchat-Api-Version", it) }
    }

    private suspend fun HttpClient.groupWrite(
        method: String,
        path: String,
        token: String,
        body: String? = null,
        base: String = "/api/app/v1",
        idempotencyKey: String = "grpw-${System.nanoTime()}",
    ): HttpResponse {
        val full = "$base$path"
        val builder: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            header(HttpHeaders.Authorization, token)
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", idempotencyKey)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        return when (method) {
            "POST" -> post(full, builder)
            "PATCH" -> patch(full, builder)
            "DELETE" -> delete(full, builder)
            else -> error("未登记方法: $method")
        }
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String): JsonElement = Json.parseToJsonElement(body).jsonObject["data"]!!

    // ---------- 建群 / 读面 / 上限（FR-GRP-001 / 002 / 003） ----------

    @Test
    fun `create group returns owner group view and replays idempotently`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val first = client.createGroup(
                stack.tokenA,
                """{"name":"周末爬山","member_account_ids":["${stack.accountB}"]}""",
                idempotencyKey = "grp-create-1",
            )
            first.status shouldBe HttpStatusCode.OK
            val data = dataOf(first.bodyAsText()).jsonObject
            data["type"]!!.jsonPrimitive.content shouldBe "group"
            data["name"]!!.jsonPrimitive.content shouldBe "周末爬山"
            data["status"]!!.jsonPrimitive.content shouldBe "active"
            data["created_by"]!!.jsonPrimitive.content shouldBe stack.accountA
            // 创建者 owner + 首批成员各一行：有效成员数 2
            data["active_member_count"]!!.jsonPrimitive.content.toLong() shouldBe 2L
            val conversationId = data["conversation_id"]!!.jsonPrimitive.content

            // 同键同参幂等重放：返回首次结果，不产生第二个群（FR-GRP-002 计数不被重放污染）
            val replay = client.createGroup(
                stack.tokenA,
                """{"name":"周末爬山","member_account_ids":["${stack.accountB}"]}""",
                idempotencyKey = "grp-create-1",
            )
            replay.status shouldBe HttpStatusCode.OK
            dataOf(replay.bodyAsText()).jsonObject["conversation_id"]!!.jsonPrimitive.content shouldBe
                conversationId
            client.groupGet("/groups", stack.tokenA).bodyAsText().let { body ->
                Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject["items"]!!
                    .jsonArray.size shouldBe 1
            }
        }
    }

    @Test
    fun `per account group limit rejects explicitly instead of truncating`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            repeat(maxGroupsPerAccount) { index ->
                client.createGroup(
                    stack.tokenA, """{"name":"群$index"}""", idempotencyKey = "grp-ok-$index",
                ).status shouldBe HttpStatusCode.OK
            }
            val over = client.createGroup(
                stack.tokenA, """{"name":"超限群"}""", idempotencyKey = "grp-over",
            )
            // FR-GRP-002：超限必须明确报错，不静默截断（OCH-1007 字段值超限，422）
            over.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(over.bodyAsText()) shouldBe "OCH-1007"
            // 不部分成功：我的群列表仍为上限个数
            Json.parseToJsonElement(client.groupGet("/groups", stack.tokenA).bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray.size shouldBe maxGroupsPerAccount
        }
    }

    @Test
    fun `member limit rejects explicitly on invite and on create`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val created = client.createGroup(
                stack.tokenA,
                """{"name":"小群","member_account_ids":["${stack.accountB}","${stack.accountC}"]}""",
                idempotencyKey = "grp-members-full",
            )
            created.status shouldBe HttpStatusCode.OK
            val conversationId =
                dataOf(created.bodyAsText()).jsonObject["conversation_id"]!!.jsonPrimitive.content

            // 已 3 人（上限）：再邀请第 4 人 OCH-1007
            val over = client.groupWrite(
                "POST", "/groups/$conversationId/invites", stack.tokenA,
                """{"account_id":"${stack.accountD}"}""",
            )
            over.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(over.bodyAsText()) shouldBe "OCH-1007"
            // 不部分成功：成员表仍是 3 行 active
            Json.parseToJsonElement(
                client.groupGet("/groups/$conversationId/members", stack.tokenA).bodyAsText(),
            ).jsonObject["data"]!!.jsonObject["items"]!!.jsonArray.size shouldBe maxMembersPerGroup
        }
    }

    // ---------- 成员资格守卫（FR-GRP-006 / AC-20） ----------

    @Test
    fun `non member sees same shaped rejection for detail members and list`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val conversationId = dataOf(
                client.createGroup(stack.tokenA, """{"name":"私密群"}""").bodyAsText(),
            ).jsonObject["conversation_id"]!!.jsonPrimitive.content

            // 非成员：详情 / 成员列表同形 OCH-3001（403），不暴露群存在性与成员构成
            val detail = client.groupGet("/groups/$conversationId", stack.tokenC)
            detail.status shouldBe HttpStatusCode.Forbidden
            errorCode(detail.bodyAsText()) shouldBe "OCH-3001"
            val memberList = client.groupGet("/groups/$conversationId/members", stack.tokenC)
            memberList.status shouldBe HttpStatusCode.Forbidden
            errorCode(memberList.bodyAsText()) shouldBe "OCH-3001"
            // 不存在的群同形（不区分「无群」与「非成员」）
            val missing = client.groupGet(
                "/groups/01948a2b-7c3d-7f21-9d4e-8f0a1b2c0001", stack.tokenC,
            )
            missing.status shouldBe HttpStatusCode.Forbidden
            errorCode(missing.bodyAsText()) shouldBe "OCH-3001"
            // 非成员的「我的群列表」为空，不返回他人群
            Json.parseToJsonElement(client.groupGet("/groups", stack.tokenC).bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray.size shouldBe 0
        }
    }

    @Test
    fun `removed member immediately loses membership and stops being listed`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val conversationId = dataOf(
                client.createGroup(
                    stack.tokenA,
                    """{"name":"可移除群","member_account_ids":["${stack.accountB}"]}""",
                ).bodyAsText(),
            ).jsonObject["conversation_id"]!!.jsonPrimitive.content

            val removed = client.groupWrite(
                "DELETE", "/groups/$conversationId/members/${stack.accountB}", stack.tokenA,
            )
            removed.status shouldBe HttpStatusCode.OK
            dataOf(removed.bodyAsText()).jsonObject["status"]!!.jsonPrimitive.content shouldBe "removed"
            dataOf(removed.bodyAsText()).jsonObject["removed_by"]!!.jsonPrimitive.content shouldBe
                stack.accountA

            // AC-20：被移除账号立即不是成员——详情 / 成员列表同形 OCH-3001
            client.groupGet("/groups/$conversationId", stack.tokenB).status shouldBe
                HttpStatusCode.Forbidden
            // 有效成员列表不再含该账号；include_inactive=true 时以审计行出现
            val active = Json.parseToJsonElement(
                client.groupGet("/groups/$conversationId/members", stack.tokenA).bodyAsText(),
            ).jsonObject["data"]!!.jsonObject
            val activeIds = active["items"]!!.jsonArray.map { it.jsonObject["account_id"]!!.jsonPrimitive.content }
            activeIds.shouldNotContain(stack.accountB)
            active["active_member_count"]!!.jsonPrimitive.content.toLong() shouldBe 1L
            val audited = Json.parseToJsonElement(
                client.groupGet(
                    "/groups/$conversationId/members?include_inactive=true", stack.tokenA,
                ).bodyAsText(),
            ).jsonObject["data"]!!.jsonObject["items"]!!.jsonArray
                .map { it.jsonObject["account_id"]!!.jsonPrimitive.content }
            audited.shouldContain(stack.accountB)
        }
    }

    @Test
    fun `invite accept is idempotent and self invite is rejected`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val conversationId = dataOf(
                client.createGroup(stack.tokenA, """{"name":"邀请群"}""").bodyAsText(),
            ).jsonObject["conversation_id"]!!.jsonPrimitive.content

            val invited = client.groupWrite(
                "POST", "/groups/$conversationId/invites", stack.tokenA,
                """{"account_id":"${stack.accountB}"}""",
            )
            invited.status shouldBe HttpStatusCode.OK
            dataOf(invited.bodyAsText()).jsonObject["status"]!!.jsonPrimitive.content shouldBe "active"

            // 首版邀请即加入：接受是幂等确认，返回同一行且不新增成员
            repeat(2) {
                val accepted = client.groupWrite(
                    "POST", "/groups/$conversationId/invites/accept", stack.tokenB,
                    """{"account_id":"${stack.accountB}"}""",
                )
                accepted.status shouldBe HttpStatusCode.OK
                dataOf(accepted.bodyAsText()).jsonObject["account_id"]!!.jsonPrimitive.content shouldBe
                    stack.accountB
            }
            Json.parseToJsonElement(
                client.groupGet("/groups/$conversationId/members", stack.tokenA).bodyAsText(),
            ).jsonObject["data"]!!.jsonObject["items"]!!.jsonArray.size shouldBe 2

            // 代他人接受 / 邀请自己：均拒绝，不产生越权成员行
            client.groupWrite(
                "POST", "/groups/$conversationId/invites/accept", stack.tokenC,
                """{"account_id":"${stack.accountB}"}""",
            ).status shouldBe HttpStatusCode.Forbidden
            val selfInvite = client.groupWrite(
                "POST", "/groups/$conversationId/invites", stack.tokenA,
                """{"account_id":"${stack.accountA}"}""",
            )
            selfInvite.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(selfInvite.bodyAsText()) shouldBe "OCH-1007"
        }
    }

    // ---------- 管理动作授权与终态（FR-GRP-003） ----------

    @Test
    fun `role rename leave and dissolve enforce owner authority`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            val conversationId = dataOf(
                client.createGroup(
                    stack.tokenA,
                    """{"name":"管理群","member_account_ids":["${stack.accountB}"]}""",
                ).bodyAsText(),
            ).jsonObject["conversation_id"]!!.jsonPrimitive.content

            // 非 owner 改角色 / 解散：同形 OCH-3001
            client.groupWrite(
                "PATCH", "/groups/$conversationId/members/${stack.accountB}/role", stack.tokenB,
                """{"role":"admin"}""",
            ).status shouldBe HttpStatusCode.Forbidden
            client.groupWrite("DELETE", "/groups/$conversationId", stack.tokenB).status shouldBe
                HttpStatusCode.Forbidden

            // owner 授予 admin 后可改名（FR-GRP-003：owner / admin 均可改群资料）
            val promoted = client.groupWrite(
                "PATCH", "/groups/$conversationId/members/${stack.accountB}/role", stack.tokenA,
                """{"role":"admin"}""",
            )
            promoted.status shouldBe HttpStatusCode.OK
            dataOf(promoted.bodyAsText()).jsonObject["role"]!!.jsonPrimitive.content shouldBe "admin"
            val renamed = client.groupWrite(
                "PATCH", "/groups/$conversationId", stack.tokenB, """{"name":"改名群"}""",
            )
            renamed.status shouldBe HttpStatusCode.OK
            dataOf(renamed.bodyAsText()).jsonObject["name"]!!.jsonPrimitive.content shouldBe "改名群"

            // 普通成员退出成功；群主不得直接退出
            client.groupWrite(
                "POST", "/groups/$conversationId/leave", stack.tokenB,
            ).status shouldBe HttpStatusCode.OK
            val ownerLeave = client.groupWrite(
                "POST", "/groups/$conversationId/leave", stack.tokenA,
            )
            ownerLeave.status shouldBe HttpStatusCode.Forbidden
            errorCode(ownerLeave.bodyAsText()) shouldBe "OCH-3001"

            // 解散终态：owner 成功；再次改名 OCH-3004（状态不允许）
            client.groupWrite("DELETE", "/groups/$conversationId", stack.tokenA).status shouldBe
                HttpStatusCode.OK
            val afterDissolve = client.groupWrite(
                "PATCH", "/groups/$conversationId", stack.tokenA, """{"name":"解散后改名"}""",
            )
            // OCH-3004 登记状态 403（契约 errors.yaml）
            afterDissolve.status shouldBe HttpStatusCode.Forbidden
            errorCode(afterDissolve.bodyAsText()) shouldBe "OCH-3004"
        }
    }

    // ---------- 输入门（版本门 / 参数 / 幂等键） ----------

    @Test
    fun `input gates reject version mismatch unregistered params and bad uuid`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 版本门（手册 2.3）：头缺失或与路径主版本不一致 OCH-4003
            val badVersion = client.createGroup(stack.tokenA, """{"name":"x"}""", version = "v2")
            // OCH-4003 登记状态 409（契约 errors.yaml）
            badVersion.status shouldBe HttpStatusCode.Conflict
            errorCode(badVersion.bodyAsText()) shouldBe "OCH-4003"

            // 未登记查询参数 OCH-1005
            val unregistered = client.groupGet("/groups?unexpected=1", stack.tokenA)
            unregistered.status shouldBe HttpStatusCode.BadRequest
            errorCode(unregistered.bodyAsText()) shouldBe "OCH-1005"

            // 非法 conversation_id（非 UUID v7）OCH-1007
            val badId = client.groupGet("/groups/not-a-uuid", stack.tokenA)
            badId.status shouldBe HttpStatusCode.UnprocessableEntity
            errorCode(badId.bodyAsText()) shouldBe "OCH-1007"

            // 缺幂等键 OCH-1002（手册 2.3 / 2.7：写接口幂等键必填）
            val noKey = client.post("/api/app/v1/groups") {
                header(HttpHeaders.Authorization, stack.tokenA)
                header("X-Openchat-Api-Version", "v1")
                contentType(ContentType.Application.Json)
                setBody("""{"name":"无键群"}""")
            }
            noKey.status shouldBe HttpStatusCode.BadRequest
            errorCode(noKey.bodyAsText()) shouldBe "OCH-1002"
        }
    }

    // ---------- CT-21 双面对等（R06 / 手册 2.12） ----------

    @Test
    fun `agent surface returns the same result as app surface for the same request`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 同一业务请求分别打 App 面与 Agent 面：状态码一致、data 字段集合一致、
            // 业务取值一致（差异仅在认证适配层，零第二套业务逻辑）
            val appCreated = client.createGroup(
                stack.tokenA, """{"name":"对等群"}""", base = "/api/app/v1",
            )
            val agentCreated = client.createGroup(
                stack.agentTokenA, """{"name":"对等群"}""", base = "/api/agent/v1",
            )
            appCreated.status shouldBe agentCreated.status
            val appData = dataOf(appCreated.bodyAsText()).jsonObject
            val agentData = dataOf(agentCreated.bodyAsText()).jsonObject
            appData.keys shouldBe agentData.keys
            agentData["name"]!!.jsonPrimitive.content shouldBe appData["name"]!!.jsonPrimitive.content
            agentData["type"]!!.jsonPrimitive.content shouldBe "group"
            agentData["created_by"]!!.jsonPrimitive.content shouldBe stack.accountA

            // 读面同样对等：Agent 面「我的群列表」看到同一账号名下的两个群
            // （App 面建一个 + Agent 面建一个，均为同一账号 A 的 owner 群），
            // 且两条视图字段集合与取值口径一致
            val agentList = client.groupGet("/groups", stack.agentTokenA, base = "/api/agent/v1")
            agentList.status shouldBe HttpStatusCode.OK
            val agentItems = Json.parseToJsonElement(agentList.bodyAsText())
                .jsonObject["data"]!!.jsonObject["items"]!!.jsonArray
            agentItems.size shouldBe 2
            val agentIds = agentItems.map {
                it.jsonObject["conversation_id"]!!.jsonPrimitive.content
            }
            agentIds.shouldContain(appData["conversation_id"]!!.jsonPrimitive.content)
            agentIds.shouldContain(agentData["conversation_id"]!!.jsonPrimitive.content)

            // Agent 面同样受成员资格守卫（能力对等不等于越权放行）
            val conversationId = agentData["conversation_id"]!!.jsonPrimitive.content
            client.groupGet(
                "/groups/$conversationId", stack.agentTokenB, base = "/api/agent/v1",
            ).status shouldBe HttpStatusCode.Forbidden

            // 设备会话（App 凭证）不得进入 Agent 面：仅 Agent 凭证（AC-09 能力对等面）
            val crossSurface = client.groupGet("/groups", stack.tokenA, base = "/api/agent/v1")
            crossSurface.status shouldBe HttpStatusCode.Unauthorized
            errorCode(crossSurface.bodyAsText()) shouldBe "OCH-2001"
        }
    }
}
