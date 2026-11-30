package openchat.core.infra

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.InvalidCredentialsException
import openchat.core.infra.WritePipeline.Outcome
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * 标准写操作 8 步序列集成测试（计划书 4.2 / T-P1-08 DoD：8 步可被集成测试逐项断言）。
 * 全部走真实 SQLite：业务表（account_presence）、幂等表、序号表与审计表同一事务判定。
 */
class WritePipelineTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val now = UtcClock.now()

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
        val dir = Path.of("build", "test-data", "pipeline-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
    }

    /** 测试用领域异常：按工程约定携带 errorCode 属性（carriedErrorCode 反射提取）。 */
    private class TestDomainException :
        RuntimeException("领域校验拒绝（测试夹具：断言管线透传已登记错误码）") {
        val errorCode: OchErrorCode = OchErrorCode.OCH_4001
    }

    private fun pipeline(
        db: SqliteDatabase,
        rateLimitPerMinute: Int = 100,
        sourceTagEnabled: Boolean = true,
        protectionBus: ResourceProtectionBus = ResourceProtectionBus(),
    ): WritePipeline = WritePipeline(
        db = db,
        authResolver = CallerAuthResolver(AgentCredentialService(db), DeviceSessionService(db)),
        idempotency = WriteIdempotencyService(db),
        audit = ApiRequestAuditWriter(),
        rateLimiter = RateLimiter(rateLimitPerMinute),
        protectionBus = protectionBus,
        idempotencyTtlSeconds = 1800,
        retryAfterSeconds = 30,
        sourceTagEnabled = sourceTagEnabled,
    )

    /** 建账号并签发设备会话，返回 bearer 令牌与账号 ID（credentialRef = session_id）。 */
    private fun issueSession(db: SqliteDatabase): Pair<String, String> {
        val accountId = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "调用方").accountId
        val session = DeviceSessionService(db).issue(accountId, deviceId = "phone-1", sessionTtlSeconds = 3600, now = now)
        return session.accessToken to accountId
    }

    private fun request(
        token: String?,
        idempotencyKey: String?,
        headerVersion: String? = "v1",
        paramsSeed: String = "presence=online",
        requestId: String = UuidV7.generate(),
    ) = WritePipeline.WriteRequest(
        pathVersion = "v1",
        headerVersion = headerVersion,
        requestId = requestId,
        endpoint = "POST /api/app/v1/presence",
        authorization = token,
        idempotencyKey = idempotencyKey,
        client = "test-suite/1.0",
        paramFields = listOf("presence"),
        paramsDigestSeed = paramsSeed,
    )

    /**
     * 领域调用（第 5—6 步）：在管线事务连接内把 account_presence 置为 online，
     * 同时写入 source 与凭证 ID——业务表、source、凭证 ID、序号与审计同事务生效。
     * 账号创建时已有 presence 行（offline），因此用 UPDATE 而不是 INSERT，与领域服务同口径。
     */
    private fun presenceWrite(tx: WritePipeline.WriteTxContext, state: String = "online"): JsonObject {
        tx.connection.prepareStatement(
            "UPDATE account_presence SET presence_state = ?, source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, state)
            statement.setString(2, tx.caller.source.wire())
            statement.setString(3, tx.caller.credentialRef)
            statement.setString(4, tx.now)
            statement.setString(5, tx.caller.accountId)
            statement.executeUpdate()
        }
        return buildJsonObject { put("presence", state) }
    }

    /** 账号在线行计数（业务写入是否真的生效的判据；账号创建自带一行 offline）。 */
    private fun onlineRows(db: SqliteDatabase): Int =
        count(db, "SELECT COUNT(*) FROM account_presence WHERE presence_state = 'online'")

    /** 审计行快照（脱敏列原文参与断言：只允许字段名清单 + 摘要）。 */
    private data class AuditRow(
        val result: String,
        val idempotencyKey: String?,
        val serverSeq: Long?,
        val redacted: String,
        val client: String?,
        val endpoint: String,
    )

    private fun auditRowOf(db: SqliteDatabase, requestId: String): AuditRow? =
        db.connection.prepareStatement(
            "SELECT result, idempotency_key, server_seq, request_params_redacted, client, endpoint " +
                "FROM api_request WHERE request_id = ?",
        ).use { statement ->
            statement.setString(1, requestId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                AuditRow(
                    result = rs.getString(1),
                    idempotencyKey = rs.getString(2),
                    serverSeq = rs.getObject(3)?.let { rs.getLong(3) },
                    redacted = rs.getString(4),
                    client = rs.getString(5),
                    endpoint = rs.getString(6),
                )
            }
        }

    private fun auditRow(db: SqliteDatabase, requestId: String): AuditRow {
        val row = auditRowOf(db, requestId)
        row.shouldNotBeNull()
        return row
    }

    private fun count(db: SqliteDatabase, sql: String): Int =
        db.connection.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) }
        }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // ---- 第 1—2 步：版本门与认证在产生任何可归属审计行之前拒绝 ----

    @Test
    fun `pipeline rejects version mismatch and unauthenticated calls with no attributable audit rows`() {
        val db = openDb()
        val (token, _) = issueSession(db)
        val pl = pipeline(db)

        // 第 1 步：版本头缺失或与路径主版本不一致 → OCH-4003（含缺失，不静默降级）
        val missing = shouldThrow<WritePipeline.PipelineRejection> {
            pl.execute(request(token, "k-1", headerVersion = null), JsonObject.serializer()) { JsonObject(emptyMap()) }
        }
        missing.errorCode shouldBe OchErrorCode.OCH_4003
        val mismatched = shouldThrow<WritePipeline.PipelineRejection> {
            pl.execute(request(token, "k-1", headerVersion = "v2"), JsonObject.serializer()) { JsonObject(emptyMap()) }
        }
        mismatched.errorCode shouldBe OchErrorCode.OCH_4003
        // 服务端解析的 request_id 随拒绝返回（响应 meta 与追踪同源）
        mismatched.requestId.shouldNotBeNull()

        // 第 2 步：无凭证 / 未知凭证 → OCH-2001；判定发生在认证前，无已归属调用方，不产生审计行（D-A-026）
        val unauthenticated = shouldThrow<InvalidCredentialsException> {
            pl.execute(request(null, "k-1"), JsonObject.serializer()) { JsonObject(emptyMap()) }
        }
        unauthenticated.errorCode shouldBe OchErrorCode.OCH_2001
        shouldThrow<InvalidCredentialsException> {
            pl.execute(request("bogus-token", "k-1"), JsonObject.serializer()) { JsonObject(emptyMap()) }
        }
        count(db, "SELECT COUNT(*) FROM api_request") shouldBe 0
        // 业务表零写入（第 8 步：失败不得产生部分可见状态）
        onlineRows(db) shouldBe 0
    }

    // ---- 第 3 步：幂等（缺失 / 命中重放 / 参数冲突）----

    @Test
    fun `pipeline idempotency missing key audited, replay returns first result, conflict rejects second write`() {
        val db = openDb()
        val (token, accountId) = issueSession(db)
        val pl = pipeline(db)

        // 幂等键缺失 → OCH-1002；认证已过，失败本身留一行审计（result = OCH- 错误码）
        val ridMissing = UuidV7.generate()
        val missing = shouldThrow<WritePipeline.PipelineRejection> {
            pl.execute(request(token, null, requestId = ridMissing), JsonObject.serializer()) { JsonObject(emptyMap()) }
        }
        missing.errorCode shouldBe OchErrorCode.OCH_1002
        missing.requestId shouldBe ridMissing
        auditRow(db, ridMissing).let { row ->
            row.result shouldBe "OCH-1002"
            row.idempotencyKey.shouldBeNull()
        }

        // 首次执行：域调用恰好一次，业务表 + 幂等记录 + 序号 + 审计同事务生效
        val ridFirst = UuidV7.generate()
        var domainCalls = 0
        val first = pl.execute(request(token, "key-a", requestId = ridFirst), JsonObject.serializer()) { tx ->
            domainCalls += 1
            presenceWrite(tx)
        }
        first.shouldBeInstanceOf<Outcome.Executed<JsonObject>>()
        first.replayed shouldBe false
        domainCalls shouldBe 1
        first.sourceTag shouldBe Source.APP
        first.accountId shouldBe accountId
        first.endpoint shouldBe "POST /api/app/v1/presence"
        first.idempotencyKey shouldBe "key-a"
        first.serverSeq.shouldNotBeNull()

        // 重放：同凭证同键同参数 → 返回首次业务结果与首次 server_seq，不再执行领域写入
        val ridReplay = UuidV7.generate()
        val replay = pl.execute(request(token, "key-a", requestId = ridReplay), JsonObject.serializer()) { tx ->
            domainCalls += 1
            presenceWrite(tx)
        }
        domainCalls shouldBe 1 // 第二次域调用未发生
        replay.shouldBeInstanceOf<Outcome.Replayed<JsonObject>>()
        replay.replayed shouldBe true
        replay.result shouldBe first.result
        replay.serverSeq shouldBe first.serverSeq
        replay.requestId shouldBe ridReplay // 重放请求有自己的 request_id

        // 参数冲突：同键不同参数 → OCH-4001，不执行第二次写入
        val ridConflict = UuidV7.generate()
        val conflict = shouldThrow<WritePipeline.PipelineRejection> {
            pl.execute(
                request(token, "key-a", paramsSeed = "presence=offline", requestId = ridConflict),
                JsonObject.serializer(),
            ) { JsonObject(emptyMap()) }
        }
        conflict.errorCode shouldBe OchErrorCode.OCH_4001
        domainCalls shouldBe 1

        // 审计：四次请求恰好四行（OCH-1002 / ok / ok / OCH-4001），逐行按 request_id 对账
        count(db, "SELECT COUNT(*) FROM api_request") shouldBe 4
        auditRow(db, ridFirst).let { row ->
            row.result shouldBe "ok"
            row.serverSeq shouldBe first.serverSeq
            // 审计脱敏：字段名清单 + sha256 摘要，无参数值（附录 F）
            row.redacted shouldBe """{"fields":["presence"],"digest":"${sha256Hex("presence=online")}"}"""
            row.redacted shouldNotContain "online"
            row.client shouldBe "test-suite/1.0"
            row.endpoint shouldBe "POST /api/app/v1/presence"
        }
        auditRow(db, ridReplay).let { row ->
            row.result shouldBe "ok"
            row.serverSeq shouldBe first.serverSeq // 重放行记首次序号
        }
        auditRow(db, ridConflict).let { row ->
            row.result shouldBe "OCH-4001"
            row.serverSeq.shouldBeNull() // 失败行无序号
        }
    }

    // ---- 第 4 步：资源保护限流（CFG-31 / CFG-35 / H11）----

    @Test
    fun `pipeline rate limit returns retryable error with backoff and publishes protection fact`() {
        val db = openDb()
        val (token1, accountId1) = issueSession(db)
        val (token2, _) = issueSession(db)
        val bus = ResourceProtectionBus()
        val facts = mutableListOf<ResourceProtectionBus.ProtectionTriggered>()
        bus.subscribe { facts.add(it) }
        val pl = pipeline(db, rateLimitPerMinute = 1, protectionBus = bus)

        // 第一个请求允许；第二个请求（另一幂等键）超限 → OCH-5001 可重试 + 建议退避（CFG-35）
        val ridAllowed = UuidV7.generate()
        pl.execute(request(token1, "key-1", requestId = ridAllowed), JsonObject.serializer()) { tx -> presenceWrite(tx) }
        val ridDenied = UuidV7.generate()
        val denied = shouldThrow<WritePipeline.PipelineRejection> {
            pl.execute(request(token1, "key-2", requestId = ridDenied), JsonObject.serializer()) { tx -> presenceWrite(tx) }
        }
        denied.errorCode shouldBe OchErrorCode.OCH_5001
        denied.retryAfterSeconds shouldBe 30L

        // 触发不静默丢弃：资源保护事实已发布（error.resource_protection_triggered 信封随 T-P2-05 接线）
        facts.size shouldBe 1
        facts[0].accountId shouldBe accountId1
        facts[0].kind shouldBe "rate_limit"
        facts[0].endpoint shouldBe "POST /api/app/v1/presence"
        facts[0].limit shouldBe 1L
        facts[0].retryAfterSeconds shouldBe 30L

        // H11：阈值对所有账号一致——另一账号不受第一账号窗口影响
        pl.execute(request(token2, "key-1"), JsonObject.serializer()) { tx -> presenceWrite(tx) }

        // 超限拒绝留审计行；失败的第二次写入未落业务表
        auditRow(db, ridDenied).result shouldBe "OCH-5001"
        count(db, "SELECT COUNT(*) FROM api_request") shouldBe 3
        onlineRows(db) shouldBe 2 // 两个账号各一次成功写入；被限流的那次未落业务表
    }

    // ---- 第 5—7 步：事务原子性、source / 凭证 / 序号 / 审计同源、来源标注开关 ----

    @Test
    fun `pipeline writes business row source credential sequence and audit in one transaction`() {
        val db = openDb()
        val (token, accountId) = issueSession(db)
        val pl = pipeline(db)
        val rid = UuidV7.generate()
        val outcome = pl.execute(request(token, "key-1", requestId = rid), JsonObject.serializer()) { tx ->
            tx.caller.source shouldBe Source.APP // 第 5 步：领域调用收到调用方上下文，不读 actor_type
            tx.serverSeq shouldBe 1L // 全局序号从事务内分配
            presenceWrite(tx)
        }
        outcome.shouldBeInstanceOf<Outcome.Executed<JsonObject>>()
        outcome.serverSeq shouldBe 1L
        outcome.sourceTag shouldBe Source.APP // CFG-34 开启：对外暴露来源标注

        // 业务表行带 source 与凭证 ID（计划书 4.2 第 6 步），凭证 ID 与审计行同源（session_id）
        val callerRef = sessionIdForToken(db, token)
        db.connection.prepareStatement(
            "SELECT presence_state, source, credential_id FROM account_presence WHERE account_id = ?",
        ).use { st ->
            st.setString(1, accountId)
            st.executeQuery().use { rs ->
                rs.next()
                rs.getString(1) shouldBe "online"
                rs.getString(2) shouldBe "app"
                rs.getString(3) shouldBe callerRef
            }
        }

        // 序号事实源：server_sequence.current_value 与 outcome.serverSeq 一致（附录 D 序号字段同源）
        count(db, "SELECT current_value FROM server_sequence") shouldBe outcome.serverSeq.toInt()
        // 幂等记录与审计行同事务落库
        count(db, "SELECT COUNT(*) FROM write_idempotency") shouldBe 1
        auditRow(db, rid).let { row ->
            row.result shouldBe "ok"
            row.serverSeq shouldBe outcome.serverSeq
            row.endpoint shouldBe "POST /api/app/v1/presence"
        }
    }

    @Test
    fun `pipeline source tag off hides client-facing source but keeps audit and business source intact`() {
        val db = openDb()
        val (token, _) = issueSession(db)
        // CFG-34 关闭：对外来源标注省略（手册 2.4：缺失省略，不填假值）
        val pl = pipeline(db, sourceTagEnabled = false)
        val outcome = pl.execute(request(token, "key-1"), JsonObject.serializer()) { tx -> presenceWrite(tx) }
        outcome.sourceTag.shouldBeNull()
        // 审计行本身的 source 与凭证 ID 一条不少（规格：审计记录、幂等、凭证绑定、序号均不减少）
        db.connection.prepareStatement("SELECT source FROM api_request").use { st ->
            st.executeQuery().use { rs -> rs.next(); rs.getString(1) shouldBe "app" }
        }
        onlineRows(db) shouldBe 1
        db.connection.prepareStatement(
            "SELECT source, credential_id FROM account_presence WHERE presence_state = 'online'",
        ).use { st ->
            st.executeQuery().use { rs ->
                rs.next()
                rs.getString(1) shouldBe "app"
                rs.getString(2).shouldNotBeNull()
            }
        }
    }

    // ---- 第 8 步：失败回滚不留部分可见状态，失败本身留审计 ----

    @Test
    fun `pipeline failure rolls back business write and sequence then audits carried error code`() {
        val db = openDb()
        val (token, _) = issueSession(db)
        val pl = pipeline(db)

        // 领域异常带已登记错误码：业务写入与序号分配整体回滚，审计留 OCH- 码行
        val ridDomain = UuidV7.generate()
        val rejected = shouldThrow<WritePipeline.PipelineRejection> {
            pl.execute(request(token, "key-f1", requestId = ridDomain), JsonObject.serializer()) { tx ->
                presenceWrite(tx)
                ServerSequenceAllocator.next(tx.connection, tx.now)
                throw TestDomainException()
            }
        }
        rejected.errorCode shouldBe OchErrorCode.OCH_4001
        onlineRows(db) shouldBe 0 // presence 更新随事务回滚（账号自带行仍为 offline）
        count(db, "SELECT COUNT(*) FROM server_sequence") shouldBe 0 // 序号分配随事务回滚
        count(db, "SELECT COUNT(*) FROM write_idempotency") shouldBe 0
        auditRow(db, ridDomain).let { row ->
            row.result shouldBe "OCH-4001"
            row.serverSeq.shouldBeNull()
        }

        // 无错误码的平台异常 → OCH-7002，同样不留部分状态；响应不回显内部异常文本（手册 2.5）
        val ridPlatform = UuidV7.generate()
        val platform = shouldThrow<WritePipeline.PipelineRejection> {
            pl.execute(request(token, "key-f2", requestId = ridPlatform), JsonObject.serializer()) { _ ->
                throw IllegalStateException("内部崩坏（测试夹具）")
            }
        }
        platform.errorCode shouldBe OchErrorCode.OCH_7002
        platform.message.shouldNotBeNull()
        platform.message!! shouldContain "平台内部错误"
        platform.message!! shouldNotContain "内部崩坏"
        auditRow(db, ridPlatform).result shouldBe "OCH-7002"

        // 回滚不留缺口：下一次成功分配从 1 开始（无缺口递增）
        val recovered = pl.execute(request(token, "key-ok"), JsonObject.serializer()) { tx -> presenceWrite(tx) }
        recovered.serverSeq shouldBe 1L
    }

    // ---- D-A-440：调用方复用 X-Openchat-Request-Id（api_request 主键）的一致性 ----

    @Test
    fun `pipeline reused request id keeps stable error and single immutable audit row`() {
        val db = openDb()
        val (token, _) = issueSession(db)
        val pl = pipeline(db)
        val rid = UuidV7.generate()

        // 首次执行成功：业务写与审计行同事务落库
        val first = pl.execute(request(token, "key-a", requestId = rid), JsonObject.serializer()) { tx ->
            presenceWrite(tx)
        }
        first.shouldBeInstanceOf<Outcome.Executed<JsonObject>>()
        val before = auditRow(db, rid)
        before.result shouldBe "ok"
        onlineRows(db) shouldBe 1

        // 同一 request_id 换幂等键再写：事务内审计 UNIQUE 冲突 → 业务整体回滚；
        // 失败路径的审计也无法再写一行，但对外仍是稳定 OCH-7002（不得逃逸原始 SQLException）
        val duplicate = shouldThrow<WritePipeline.PipelineRejection> {
            pl.execute(
                request(token, "key-b", paramsSeed = "presence=away", requestId = rid),
                JsonObject.serializer(),
            ) { tx -> presenceWrite(tx, state = "away") }
        }
        duplicate.errorCode shouldBe OchErrorCode.OCH_7002
        duplicate.message!! shouldContain "平台内部错误"
        duplicate.message!! shouldNotContain "UNIQUE"

        // 业务回滚：presence 仍是首次的 online，第二次的 away 不落盘；幂等记录只有首次一行
        onlineRows(db) shouldBe 1
        count(db, "SELECT COUNT(*) FROM account_presence WHERE presence_state = 'away'") shouldBe 0
        count(db, "SELECT COUNT(*) FROM write_idempotency") shouldBe 1

        // 审计行只追加不修改：仍恰一行，内容与首次逐字段一致
        count(db, "SELECT COUNT(*) FROM api_request") shouldBe 1
        auditRow(db, rid) shouldBe before
    }

    @Test
    fun `pipeline replay with reused request id returns first result without duplicate audit`() {
        val db = openDb()
        val (token, _) = issueSession(db)
        val pl = pipeline(db)
        val rid = UuidV7.generate()
        var domainCalls = 0

        val first = pl.execute(request(token, "key-a", requestId = rid), JsonObject.serializer()) { tx ->
            domainCalls += 1
            presenceWrite(tx)
        }
        val before = auditRow(db, rid)

        // 调用方用同一 X-Openchat-Request-Id 重试（同幂等键同参数）：幂等命中，返回首次结果；
        // 审计行已记录同一逻辑请求，不重复写、不改写（D-A-440）
        val replay = pl.execute(request(token, "key-a", requestId = rid), JsonObject.serializer()) { tx ->
            domainCalls += 1
            presenceWrite(tx)
        }
        domainCalls shouldBe 1
        replay.shouldBeInstanceOf<Outcome.Replayed<JsonObject>>()
        replay.replayed shouldBe true
        replay.result shouldBe first.result
        replay.serverSeq shouldBe first.serverSeq
        count(db, "SELECT COUNT(*) FROM api_request") shouldBe 1
        auditRow(db, rid) shouldBe before
        onlineRows(db) shouldBe 1
    }

    // ---- 辅助 ----

    /** token → session_id（与 CallerAuthResolver 同一查找口径，供同源断言）。 */
    private fun sessionIdForToken(db: SqliteDatabase, token: String): String =
        db.connection.prepareStatement(
            "SELECT session_id FROM device_session WHERE access_token_hash = ?",
        ).use { st ->
            st.setString(1, sha256Hex(token))
            st.executeQuery().use { rs -> rs.next(); rs.getString(1) }
        }
}
