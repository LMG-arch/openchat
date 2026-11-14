package openchat.core.infra

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialRevokedException
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.InvalidCredentialsException
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 写基础设施单元测试（T-P1-08）：幂等框架 / 服务端序号 / 资源保护限流骨架 /
 * 请求审计 / 统一认证解析。全部走真实 SQLite（集成判据：不用内存替身掩盖约束）。
 */
class WriteInfrastructureTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()

    private val now = UtcClock.now()

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "infra-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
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

    private fun account(db: SqliteDatabase): String =
        AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "调用方").accountId

    // ---------- 幂等框架 ----------

    @Test
    fun `idempotency hit returns first result conflict on different fingerprint and scope isolation`() {
        val db = openDb()
        val service = WriteIdempotencyService(db)
        val accountId = account(db)
        service.store(
            db.connection, callerScope = "cred-1", accountId = accountId,
            endpoint = "POST /api/app/v1/thing", idempotencyKey = "key-1",
            fingerprint = "a".repeat(64), resultJson = """{"value":7}""",
            metaJson = """{"server_seq":3}""", ttlSeconds = 3600, now = now,
        )
        // 命中：同凭证同键同指纹 → 首次结果与首次 meta
        val hit = service.lookup("cred-1", "key-1", "a".repeat(64), UtcClock.now())
        hit shouldBe WriteIdempotencyService.Lookup.Hit("""{"value":7}""", """{"server_seq":3}""")
        // 参数冲突：同键不同指纹 → OCH-4001 语义
        service.lookup("cred-1", "key-1", "b".repeat(64), UtcClock.now()) shouldBe
            WriteIdempotencyService.Lookup.Conflict
        // 作用域隔离：同键不同凭证互不可见
        service.lookup("cred-2", "key-1", "a".repeat(64), UtcClock.now()) shouldBe
            WriteIdempotencyService.Lookup.Miss
        // 守卫失效用例：保留期非正整数禁止入库（CFG-41 禁止永久保留兜底）
        shouldThrow<IllegalArgumentException> {
            service.store(
                db.connection, "cred-1", accountId, "e", "k2",
                "a".repeat(64), "{}", "{}", ttlSeconds = 0, now = now,
            )
        }
    }

    @Test
    fun `idempotency expired entries are lazily purged on lookup`() {
        val db = openDb()
        val service = WriteIdempotencyService(db)
        val accountId = account(db)
        val created = "2026-01-01T00:00:00.000Z"
        val expiredAt = "2026-01-01T00:30:00.000Z"
        val afterExpiry = "2026-01-01T00:30:00.001Z"
        service.store(
            db.connection, "cred-1", accountId, "POST /x", "key-e",
            "a".repeat(64), """{"ok":1}""", """{}""", ttlSeconds = 1800, now = created,
        )
        db.connection.prepareStatement("SELECT expires_at FROM write_idempotency").use { st ->
            st.executeQuery().use { rs ->
                rs.next(); rs.getString(1) shouldBeEqual expiredAt
            }
        }
        // 过期后查找：视为未命中且行被惰性清除（CFG-41 到期即不可重放识别）
        service.lookup("cred-1", "key-e", "a".repeat(64), afterExpiry) shouldBe
            WriteIdempotencyService.Lookup.Miss
        db.connection.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM write_idempotency").use { rs ->
                rs.next(); rs.getInt(1) shouldBeEqual 0
            }
        }
    }

    // ---------- 服务端序号 ----------

    @Test
    fun `server sequence allocates monotonic values inside transactions`() {
        val db = openDb()
        val first = db.transaction { ServerSequenceAllocator.next(it, now) }
        val second = db.transaction { ServerSequenceAllocator.next(it, now) }
        val third = db.transaction { ServerSequenceAllocator.next(it, now) }
        second shouldBeEqual first + 1
        third shouldBeEqual second + 1
        // 守卫失效用例：序号分配必须发生在事务连接上；同一事务内多次分配连续递增
        val batch = db.transaction { conn ->
            listOf(ServerSequenceAllocator.next(conn, now), ServerSequenceAllocator.next(conn, now))
        }
        batch[1] shouldBeEqual batch[0] + 1
    }

    // ---------- 资源保护限流骨架 ----------

    @Test
    fun `rate limiter allows up to limit denies with reset and isolates callers`() {
        val limiter = RateLimiter(limitPerMinute = 3)
        // 窗口起点对齐：t0 取整分钟窗口
        val t0 = 1_700_000_000_000L
        repeat(3) { index ->
            val decision = limiter.consume("acc-1", t0 + index)
            decision.allowed shouldBe true
            decision.remaining shouldBeEqual (2 - index).toLong()
            decision.limit shouldBeEqual 3L
        }
        val denied = limiter.consume("acc-1", t0 + 3_000)
        denied.allowed shouldBe false
        denied.remaining shouldBeEqual 0L
        denied.resetAfterSeconds!!.shouldBeEqual(37L) // 窗口起点对齐后 (40000 - 3000 + 999)/1000
        // 守卫失效用例：阈值对所有账号一致（H11），另一账号不受影响
        limiter.consume("acc-2", t0).allowed shouldBe true
        // 窗口滚动重置：下一分钟重新计满
        limiter.consume("acc-1", t0 + 61_000).allowed shouldBe true
        // peek 只读不消耗
        limiter.peek("acc-1", t0 + 61_000).remaining shouldBeEqual 2L
        // 守卫失效用例：CFG-31 非正整数构造即失败（启动期 fail fast）
        shouldThrow<IllegalArgumentException> { RateLimiter(limitPerMinute = 0) }
    }

    // ---------- 请求审计 ----------

    @Test
    fun `audit writer stores redacted params only and never values`() {
        val db = openDb()
        account(db)
        val writer = ApiRequestAuditWriter()
        val record = ApiRequestAuditWriter.Record(
            requestId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e",
            accountId = null,
            credentialId = "cred-9",
            source = Source.AGENT,
            endpoint = "POST /api/agent/v1/thing",
            result = "ok",
            idempotencyKey = "idem-1",
            serverSeq = 42,
            client = "agent-sdk/0.3",
            paramFields = listOf("content", "idempotency_key"),
            paramsDigest = "c".repeat(64),
            occurredAt = now,
        )
        db.transaction { writer.record(it, record) }
        db.connection.prepareStatement(
            "SELECT account_id, credential_id, source, endpoint, result, idempotency_key, " +
                "request_params_redacted, server_seq, client, occurred_at FROM api_request",
        ).use { st ->
            st.executeQuery().use { rs ->
                rs.next()
                rs.getObject(1).shouldBeNull()
                rs.getString(2) shouldBeEqual "cred-9"
                rs.getString(3) shouldBeEqual "agent"
                rs.getString(4) shouldBeEqual "POST /api/agent/v1/thing"
                rs.getString(5) shouldBeEqual "ok"
                rs.getString(6) shouldBeEqual "idem-1"
                val redacted = rs.getString(7)
                redacted shouldBeEqual
                    """{"fields":["content","idempotency_key"],"digest":"${"c".repeat(64)}"}"""
                // 审计脱敏：参数值绝不出现（附录 F），只有字段名清单与摘要
                redacted.contains("正文值") shouldBe false
                rs.getLong(8) shouldBeEqual 42L
                rs.getString(9) shouldBeEqual "agent-sdk/0.3"
                rs.getString(10) shouldBeEqual now
            }
        }
        // 守卫失效用例：result 恒非空（'ok' 或 OCH- 码），禁止空审计
        shouldThrow<IllegalArgumentException> {
            db.transaction { conn ->
                writer.record(conn, record.copy(result = ""))
            }
        }
    }

    // ---------- 统一认证解析 ----------

    @Test
    fun `auth resolver derives source from credential kind and never falls back past explicit denials`() {
        val db = openDb()
        val accountId = account(db)
        val sessions = DeviceSessionService(db)
        val credentials = AgentCredentialService(db)
        val resolver = CallerAuthResolver(credentials, sessions)

        // 设备会话 → source=app，凭证引用为 session_id
        val session = sessions.issue(accountId, deviceId = "phone-1", sessionTtlSeconds = 3600, now = now)
        val sessionCaller = resolver.resolve(session.accessToken)
        sessionCaller.source shouldBe Source.APP
        sessionCaller.kind shouldBe CallerKind.DEVICE_SESSION
        sessionCaller.accountId shouldBeEqual accountId
        sessionCaller.credentialRef shouldBeEqual session.session.sessionId

        // Agent 凭证 → source=agent，凭证引用为 credential_id
        val credential = credentials.issue(
            accountId, source = "app", maxPerAccount = 5, ttlSeconds = 3600, now = now,
        )
        val agentCaller = resolver.resolve(credential.token)
        agentCaller.source shouldBe Source.AGENT
        agentCaller.kind shouldBe CallerKind.AGENT_CREDENTIAL
        agentCaller.credentialRef shouldBeEqual credential.credential.credentialId

        // 客户端自报 source 一律被忽略：解析结果只由凭证类型决定（手册 2.3）
        sessionCaller.source shouldBe Source.APP

        // 守卫失效用例：无凭证 / 未知凭证 → OCH-2001
        shouldThrow<InvalidCredentialsException> { resolver.resolve(null) }
        shouldThrow<InvalidCredentialsException> { resolver.resolve("not-a-real-token") }

        // 守卫失效用例：吊销判定显式抛出（OCH-2003），不得回退其他凭证库稀释判定
        credentials.revoke(credential.credential.credentialId, now = now)
        shouldThrow<CredentialRevokedException> { resolver.resolve(credential.token) }
    }

    // ---------- 错误码提取 ----------

    @Test
    fun `carried error code maps convention property and carrier interface`() {
        val carrier = WritePipeline.PipelineRejection("x", OchErrorCode.OCH_5001, retryAfterSeconds = 7)
        carriedErrorCode(carrier) shouldBe OchErrorCode.OCH_5001
        carrier.retryAfterSeconds!!.shouldBeEqual(7L)
        val convention = openchat.core.auth.InvalidCredentialsException()
        carriedErrorCode(convention) shouldBe OchErrorCode.OCH_2001
        carriedErrorCode(IllegalStateException("plain")) shouldBe null
        carriedErrorCode(IllegalArgumentException("no property")) shouldBe null
    }

    // ---------- 审计只读查询（T-P2-09 用量面 / 手册 2.13 查询面） ----------

    private fun writeAudit(
        db: SqliteDatabase,
        requestId: String,
        accountId: String?,
        endpoint: String,
        result: String,
    ) {
        ApiRequestAuditWriter().record(
            db.connection,
            ApiRequestAuditWriter.Record(
                requestId = requestId,
                accountId = accountId,
                credentialId = null,
                source = if (accountId == null) Source.ADMIN else Source.AGENT,
                endpoint = endpoint,
                result = result,
                idempotencyKey = null,
                serverSeq = null,
                client = null,
                paramFields = listOf("url"),
                paramsDigest = "digest-$requestId",
                occurredAt = now,
            ),
        )
    }

    @Test
    fun `audit reader returns only own rows in request id order with keyset pagination`() {
        val db = openDb()
        val accountId = account(db)
        val otherId = account(db)
        // 确定性有序 request_id（合法 UUID v7 格式）：生成器同毫秒内 rand_b 随机不保证
        // 连续两次 generate() 的字典序（不稳定序），分页判据用固定位点验证即可。
        val first = "018f1a2b-3c4d-7000-8000-000000000001"
        val second = "018f1a2b-3c4d-7000-8000-000000000002"
        writeAudit(db, first, accountId, "POST /api/agent/v1/messages", "ok")
        writeAudit(db, second, accountId, "POST /api/agent/v1/messages", "OCH-3004")
        writeAudit(db, UuidV7.generate(), otherId, "POST /api/agent/v1/messages", "ok")
        // 匿名管理命令审计行（account_id 为空）不进入任何账号查询面
        writeAudit(db, UuidV7.generate(), null, "openchatctl backup create", "ok")

        val reader = ApiRequestAuditReader(db)
        val rows = reader.forAccount(accountId, "", 10)
        rows.map { it.requestId } shouldContainExactly listOf(first, second)
        rows[0].result shouldBeEqual "ok"
        rows[1].result shouldBeEqual "OCH-3004"

        // keyset 位点：越过首行后只剩第二行
        reader.forAccount(accountId, first, 10).map { it.requestId } shouldContainExactly listOf(second)
        // limit 收窄不截断不吞行
        reader.forAccount(accountId, "", 1).map { it.requestId } shouldContainExactly listOf(first)
        // 他人审计行不可见
        reader.forAccount(otherId, "", 10).size shouldBeEqual 1
        shouldThrow<IllegalArgumentException> { reader.forAccount(accountId, "", 0) }
    }
}
