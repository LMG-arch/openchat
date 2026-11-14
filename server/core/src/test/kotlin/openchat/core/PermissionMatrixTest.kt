package openchat.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.core.account.AccountProfileService
import openchat.core.account.AccountService
import openchat.core.account.AccountPresenceService
import openchat.core.account.ActorType
import openchat.core.account.PresenceState
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredential
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialScopeException
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.IssuedAgentCredential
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

/**
 * 权限矩阵自动化断言测试集（T-P1-11 / 规格第 8 节权限矩阵 / 计划书 7.2 判据：
 * 越权、伪造作者、凭证越权全部被拒并留痕）。
 *
 * 矩阵口径：真人 App 与 Agent 在同一账号上能力相同，差异只在「凭证来源」与 source 标注，
 * 不在主体类型；权限判断只看凭证绑定账号与权限集合（H02 / 10.12），永不读 actor_type。
 * P1 已实现面（注册 / 资料 / 在线状态 / 关系申请 / 凭证管理 / 管理员专属行 / 标准写管线）
 * 逐行断言；消息、动态、群、举报、注销、备份等行随对应 T 任务登记接口后在本测试集追加
 * （白名单硬门禁：未登记的接口不提前实现，也不提前伪造断言）。
 */
class PermissionMatrixTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val now = UtcClock.now()
    private val ttl = 86_400L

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

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "matrix-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
        // 关系申请域依赖本实例稳定服务器 ID（M001 单行）：测试夹具显式播种（同 RelationDomainServiceTest 口径）
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fingerprint', " +
                "'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, "0194abcd-1f2e-7abc-89ab-cdef01234567") // 合法 UUID v7（满足 M001 GLOB）
            statement.setString(2, now)
            statement.setString(3, now)
            statement.executeUpdate()
        }
        return db
    }

    private fun newAccount(db: SqliteDatabase, displayName: String, actorType: ActorType = ActorType.HUMAN): String =
        AccountService(db).create(actorType, RegisterChannel.HUMAN, displayName).accountId

    private fun agentCredential(db: SqliteDatabase, accountId: String, permissions: List<String> = AgentCredentialService.DEFAULT_PERMISSION_SET): IssuedAgentCredential =
        AgentCredentialService(db).issue(
            accountId,
            permissionSet = permissions,
            maxPerAccount = 3,
            ttlSeconds = ttl,
            now = now,
        )

    private fun profiles(db: SqliteDatabase) = AccountProfileService(db)
    private fun presence(db: SqliteDatabase) = AccountPresenceService(db)

    // ---------- 整表核对：能力名与规格第 8 节矩阵不漂移 ----------

    @Test
    fun `权限能力名与规格第8节矩阵整表对齐`() {
        val map = AgentCredentialService.PERMISSION_MATRIX_MAP
        // 矩阵 14 行 = 12 个凭证能力行 + 注册账号行（不经凭证） + 管理员专属行（永不授予）
        map.size shouldBeEqual 12
        AgentCredentialService.DEFAULT_PERMISSION_SET shouldContainExactlyInAnyOrder map.keys.toList()
        AgentCredentialService.ADMIN_ONLY_MATRIX_ROW shouldBeEqual "封禁账号 / 处置举报 / 备份恢复"
        AgentCredentialService.PRE_CREDENTIAL_MATRIX_ROW shouldBeEqual "注册账号"
        12 + 1 + 1 shouldBeEqual AgentCredentialService.PERMISSION_MATRIX_ROW_COUNT
        // 管理员专属动作不得以任何能力名混入凭证集合（H08 白名单硬门禁）
        map.keys.none { AgentCredentialService.isAdminCapability(it) } shouldBe true
    }

    // ---------- 矩阵第 1 行：注册账号 ----------

    @Test
    fun `注册账号双通道等价且不带管理员权限`() {
        openDb().use { db ->
            // 两条注册通道走同一创建路径（H04）：产物结构完全一致（资料行 + 在线状态行 + active）
            val human = newAccount(db, "真人注册", ActorType.HUMAN)
            val agentSelfRegistered = AccountService(db)
                .create(ActorType.AI, RegisterChannel.AGENT, "Agent自助注册")
            agentSelfRegistered.status shouldBe human.let { AccountService(db).byId(it).status }

            // 账号类型不影响权限集合（H02 / 10.12）：human 与 ai 账号可签发同等能力凭证
            val humanCred = agentCredential(db, human)
            val aiCred = agentCredential(db, agentSelfRegistered.accountId)
            humanCred.credential.permissionSet shouldBeEqual aiCred.credential.permissionSet

            // AC-30 语义：注册不产生管理员权限——任何账号凭证请求管理员能力直接拒绝（H08 / OCH-3005）
            shouldThrow<CredentialScopeException> {
                AgentCredentialService(db).issue(
                    human,
                    permissionSet = listOf("admin.ban"),
                    maxPerAccount = 3,
                    ttlSeconds = ttl,
                )
            }
        }
    }

    // ---------- 矩阵第 2 行：修改本账号资料（真人 / Agent 能力相同，仅 source 与凭证列不同） ----------

    @Test
    fun `修改资料两入口字段语义一致且记录真实调用者`() {
        openDb().use { db ->
            val accountId = newAccount(db, "甲")
            val session = DeviceSessionService(db).issue(accountId, deviceId = "phone-1", sessionTtlSeconds = 3600, now = now)
            val issued = agentCredential(db, accountId)
            val resolver = CallerAuthResolver(AgentCredentialService(db), DeviceSessionService(db))

            // 真人入口（设备会话）：resolver 推导 source=app，credentialRef=会话 ID
            val appCaller = resolver.resolve(session.accessToken)
            appCaller.source shouldBe Source.APP
            profiles(db).update(
                accountId, displayName = "甲-设备会话", source = appCaller.source.name.lowercase(),
                credentialId = appCaller.credentialRef,
            )

            // Agent 入口（凭证）：同一字段更新，字段语义一致；resolver 推导 source=agent
            val agentCaller = resolver.resolve(issued.token)
            agentCaller.source shouldBe Source.AGENT
            profiles(db).update(
                accountId, displayName = "甲-凭证入口", bio = "同字段语义", source = agentCaller.source.name.lowercase(),
                credentialId = agentCaller.credentialRef,
            )

            val profile = profiles(db).byId(accountId)
            profile.displayName shouldBeEqual "甲-凭证入口"
            profile.bio shouldBe "同字段语义"
            // 伪造作者守卫：写行的凭证列是解析出的真实调用者凭证 ID，不是调用方可控的任意值
            profile.source shouldBeEqual "agent"
            profile.credentialId shouldBe issued.credential.credentialId
        }
    }

    // ---------- 水平越权（H05）：他人凭证操作他人账号全部被拒 ----------

    @Test
    fun `其他账号凭证修改资料与在线状态被拒`() {
        openDb().use { db ->
            val owner = newAccount(db, "被越权者")
            val attacker = newAccount(db, "越权者")
            val attackerCred = agentCredential(db, attacker)
            val svc = AgentCredentialService(db)

            // 矩阵第 2 行「其他账号禁止冒用」：B 的凭证访问 A 的资料写能力（H05）
            shouldThrow<CredentialScopeException> {
                svc.requirePermission(attackerCred.credential, owner, "account.profile.write")
            }.message.shouldNotBeNull().shouldContain(owner)

            // 矩阵第 12 行「管理员不改变账号在线状态」+ 任何其他账号同样不可改
            shouldThrow<CredentialScopeException> {
                svc.requirePermission(attackerCred.credential, owner, "presence.write")
            }
            // 越权被拒后账号数据不变（被拒请求不产生业务效果）
            presence(db).byId(owner).presenceState.wire shouldBeEqual "offline"
        }
    }

    // ---------- 凭证越权：权限集合不足 ----------

    @Test
    fun `权限集合不含所需权限被拒`() {
        openDb().use { db ->
            val accountId = newAccount(db, "受限账号")
            val restricted = agentCredential(db, accountId, permissions = listOf("presence.write"))
            shouldThrow<CredentialScopeException> {
                AgentCredentialService(db).requirePermission(restricted.credential, accountId, "account.profile.write")
            }.message.shouldNotBeNull().shouldContain("account.profile.write")
            // 有权限的能力在本账号上放行
            AgentCredentialService(db).requirePermission(restricted.credential, accountId, "presence.write")
        }
    }

    // ---------- 矩阵第 5 行：发起 / 处理好友申请 ----------

    @Test
    fun `好友申请仅接收方本人或其Agent可接受`() {
        openDb().use { db ->
            val alice = newAccount(db, "甲")
            val bob = newAccount(db, "乙")
            val carol = newAccount(db, "丙")
            val svc = AgentCredentialService(db)

            val request = openchat.core.relation.RelationRequestService(db)
                .send(alice, bob, idempotencyKey = "matrix-req-1", message = null, now = now)

            // 丙（非接收方）的凭证以乙的名义接受 → H05 拒绝
            val carolCred = agentCredential(db, carol)
            shouldThrow<CredentialScopeException> {
                svc.requirePermission(carolCred.credential, bob, "relation.request")
            }
            // 域层第二道：accept 只认接收方本人
            shouldThrow<Exception> {
                openchat.core.relation.RelationRequestService(db).accept(request.requestId, carol, now = now)
            }

            // 接收方乙的 Agent 凭证（绑定乙）通过权限校验后可代乙接受（矩阵第 5 行：接收方本人或其 Agent）
            val bobCred = agentCredential(db, bob)
            svc.requirePermission(bobCred.credential, bob, "relation.request")
            openchat.core.relation.RelationRequestService(db).accept(request.requestId, bob, now = now)
                .status.wire shouldBeEqual "accepted"
        }
    }

    // ---------- 矩阵第 11 行：签发 / 轮换 / 停用本账号 Agent 凭证 ----------

    @Test
    fun `凭证管理仅绑定账号可操作`() {
        openDb().use { db ->
            val owner = newAccount(db, "凭证主人")
            val other = newAccount(db, "无关账号")
            val ownerCred = agentCredential(db, owner)
            val otherCred = agentCredential(db, other)
            val svc = AgentCredentialService(db)

            // 本账号凭证（含 credential.manage 权限）可管理本账号凭证
            svc.requirePermission(ownerCred.credential, owner, "credential.manage")
            // 他人凭证管理本账号凭证 → H05 拒绝
            shouldThrow<CredentialScopeException> {
                svc.requirePermission(otherCred.credential, owner, "credential.manage")
            }
        }
    }

    // ---------- 矩阵第 14 行：封禁账号 / 处置举报 / 备份恢复 仅管理员 ----------

    @Test
    fun `管理员专属动作任何账号凭证不可达`() {
        openDb().use { db ->
            val accountId = newAccount(db, "普通账号")
            // 签发侧：请求含任何管理员前缀能力的权限集合直接拒绝（OCH-3005）
            for (adminPermission in listOf("admin.ban", "server.config", "backup.restore", "relay.manage")) {
                shouldThrow<CredentialScopeException> {
                    AgentCredentialService(db).issue(
                        accountId,
                        permissionSet = listOf(adminPermission),
                        maxPerAccount = 3,
                        ttlSeconds = ttl,
                    )
                }
            }
            // 校验侧：即使伪造出携带管理员能力的凭证对象（绕过签发），权限校验仍然拒绝
            val forged = AgentCredential(
                credentialId = UuidV7.generate(),
                accountId = accountId,
                permissionSet = listOf("admin.ban"),
                source = "agent",
                expiresAt = null,
                revokedAt = null,
                disabledAt = null,
                lastUsedAt = null,
                createdAt = now,
                updatedAt = now,
                rowVersion = 1,
            )
            shouldThrow<CredentialScopeException> {
                AgentCredentialService(db).requirePermission(forged, accountId, "admin.ban")
            }.message.shouldNotBeNull().shouldContain("H08")
        }
    }

    // ---------- 判据「越权被拒并留痕」：水平越权写经标准管线被拒且审计留痕 ----------

    @Test
    fun `水平越权写经标准管线被拒且留审计痕`() {
        openDb().use { db ->
            val owner = newAccount(db, "资料主人")
            val attacker = newAccount(db, "越权调用者")
            val attackerCred = agentCredential(db, attacker)
            val pipeline = WritePipeline(
                db = db,
                authResolver = CallerAuthResolver(AgentCredentialService(db), DeviceSessionService(db)),
                idempotency = WriteIdempotencyService(db),
                audit = ApiRequestAuditWriter(),
                rateLimiter = RateLimiter(100),
                protectionBus = ResourceProtectionBus(),
                idempotencyTtlSeconds = 1800,
                retryAfterSeconds = 30,
                sourceTagEnabled = true,
            )
            val requestId = UuidV7.generate()

            // 越权者的 Agent 凭证对他人账号发起资料写：领域调用内权限校验拒绝（H05），
            // 管线第 8 步把携带已登记错误码的领域异常收敛为 PipelineRejection（OCH-3005）并留审计
            val profileService = profiles(db)
            val failure = shouldThrow<WritePipeline.PipelineRejection> {
                pipeline.execute(
                    WritePipeline.WriteRequest(
                        pathVersion = "v1",
                        headerVersion = "v1",
                        requestId = requestId,
                        endpoint = "POST /api/app/v1/profile",
                        authorization = attackerCred.token,
                        idempotencyKey = "escalation-1",
                        client = "matrix-suite/1.0",
                        paramFields = listOf("display_name"),
                        paramsDigestSeed = "display_name=冒充",
                    ),
                    JsonObject.serializer(),
                ) { tx ->
                    // 模拟资料写路由：以解析出的调用者身份调用权限校验（目标账号 ≠ 凭证绑定账号）
                    AgentCredentialService(db).requirePermission(
                        AgentCredentialService(db).verify(attackerCred.token, tx.now),
                        owner,
                        "account.profile.write",
                    )
                    profileService.update(
                        owner, displayName = "冒充名", source = tx.caller.source.name.lowercase(),
                        credentialId = tx.caller.credentialRef,
                    )
                    buildJsonObject { put("display_name", "冒充名") }
                }
            }

            // 留痕一：越权拒绝有已登记错误码（OCH-3005 凭证越权）
            failure.errorCode shouldBe OchErrorCode.OCH_3005
            // 留痕二：审计行存在，记 OCH- 码，幂等键与调用方身份可追溯
            val audit = db.connection.prepareStatement(
                "SELECT result, idempotency_key, credential_id, account_id, endpoint FROM api_request WHERE request_id = ?",
            ).use { statement ->
                statement.setString(1, requestId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5))
                }
            }
            audit[0] shouldBe OchErrorCode.OCH_3005.code
            audit[1] shouldBeEqual "escalation-1"
            audit[3] shouldBe attacker // 审计记的是真实调用者，不是被冒充的目标账号
            // 留痕三：被拒请求无业务效果——目标资料未被改写
            profileService.byId(owner).displayName shouldBeEqual "资料主人"
        }
    }
}
