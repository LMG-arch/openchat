package openchat.core.infra

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialDeactivatedException
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.WritePipeline.Outcome
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * 并发写入与双控制来源测试（T-P2-04 / H06 / 规格 13.8 / 20.3）。
 *
 * 判据锚点：
 * - H06 / 20.3：真人 App / Web 与 Agent 可同时控制同一账号；每次写操作记录 source 与
 *   凭证 ID；冲突以服务端序号为准——并发写按序号依次生效，后写入覆盖展示状态，
 *   但每条请求都保留自己的审计行；
 * - 13.8：两条写请求并发时按服务端序号依次生效；真人一键停用凭证后，Agent 的并发
 *   请求必须被拒绝，真人会话不受影响；
 * - FR-MSG-005 / 006：重复请求（并发同幂等键）返回同一首次结果，不产生第二条写入；
 * - 全部走真实 SQLite 与标准写管线：并发请求在 [SqliteDatabase.writeLock] 临界区内
 *   排队，序号在各自事务内由 [ServerSequenceAllocator] 分配，无缺口、无重复。
 */
class WriteConcurrencyDualControlTest {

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
        val dir = Path.of("build", "test-data", "concurrency-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
    }

    private fun pipeline(db: SqliteDatabase): WritePipeline = WritePipeline(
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

    private fun account(db: SqliteDatabase): String =
        AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "并发调用方").accountId

    private fun request(token: String, idempotencyKey: String, paramsSeed: String = "presence=online") =
        WritePipeline.WriteRequest(
            pathVersion = "v1",
            headerVersion = "v1",
            requestId = null,
            endpoint = "POST /api/app/v1/presence",
            authorization = token,
            idempotencyKey = idempotencyKey,
            client = "concurrency-test/1.0",
            paramFields = listOf("presence"),
            paramsDigestSeed = paramsSeed,
        )

    /**
     * 领域调用：把调用者自己的 account_presence 置为 online 并写入 source 与凭证 ID
     * （展示状态后写覆盖；与 WritePipelineTest 同口径，账号创建自带 offline 行）。
     */
    private fun presenceWrite(tx: WritePipeline.WriteTxContext): JsonObject {
        tx.connection.prepareStatement(
            "UPDATE account_presence SET presence_state = 'online', source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, tx.caller.source.wire())
            statement.setString(2, tx.caller.credentialRef)
            statement.setString(3, tx.now)
            statement.setString(4, tx.caller.accountId)
            statement.executeUpdate()
        }
        return buildJsonObject { put("presence", "online") }
    }

    private fun presenceRow(db: SqliteDatabase, accountId: String): Triple<String, String, String> =
        db.connection.prepareStatement(
            "SELECT presence_state, source, credential_id FROM account_presence WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                rs.next()
                Triple(rs.getString(1), rs.getString(2), rs.getString(3))
            }
        }

    private data class AuditRow(
        val requestId: String,
        val source: String,
        val credentialId: String,
        val result: String,
        val serverSeq: Long?,
        val idempotencyKey: String?,
    )

    private fun auditRows(db: SqliteDatabase, endpoint: String): List<AuditRow> =
        db.connection.prepareStatement(
            "SELECT request_id, source, credential_id, result, server_seq, idempotency_key FROM api_request " +
                "WHERE endpoint = ? ORDER BY occurred_at",
        ).use { statement ->
            statement.setString(1, endpoint)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<AuditRow>()
                while (rs.next()) {
                    out.add(
                        AuditRow(
                            requestId = rs.getString(1),
                            source = rs.getString(2),
                            credentialId = rs.getString(3),
                            result = rs.getString(4),
                            serverSeq = rs.getObject(5)?.let { rs.getLong(5) },
                            idempotencyKey = rs.getString(6),
                        ),
                    )
                }
                out
            }
        }

    private fun currentServerSeq(db: SqliteDatabase): Long =
        db.connection.createStatement().use { st ->
            st.executeQuery("SELECT current_value FROM server_sequence WHERE seq_name = 'global'").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    /** 并发提交 [tasks]，等待全部完成（真实多线程并发到达管线）。 */
    private fun <T> runConcurrently(tasks: List<Callable<T>>): List<T> {
        val executor: ExecutorService = Executors.newFixedThreadPool(tasks.size)
        try {
            val start = CountDownLatch(1)
            val futures = tasks.map { task ->
                executor.submit(Callable<T> {
                    start.await()
                    task.call()
                })
            }
            start.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    // ---- H06 / 13.8：并发写按服务端序号依次生效，每条请求保留自己的审计行 ----

    @Test
    fun `concurrent writes apply in server sequence order and every attempt keeps its audit row`() {
        val db = openDb()
        val tokens = (1..6).map { index ->
            val accountId = account(db)
            val session = DeviceSessionService(db).issue(
                accountId, deviceId = "phone-$index", sessionTtlSeconds = 3600, now = now,
            )
            session.accessToken
        }

        val outcomes = runConcurrently(
            tokens.mapIndexed { index, token ->
                Callable { pipeline(db).execute(request(token, "conc-key-$index"), JsonObject.serializer()) { presenceWrite(it) } }
            },
        )

        // 全部成功且各自拿到不同的全局序号（并发不丢写、不碰撞）
        val executedOutcomes = outcomes.map { it.shouldBeInstanceOf<Outcome.Executed<JsonObject>>() }
        val seqs = executedOutcomes.map { it.serverSeq }
        seqs.size shouldBe 6
        seqs.toSet().size shouldBe 6
        // 序号无缺口：本测试只有这 6 次写消费全局序号
        currentServerSeq(db) shouldBe seqs.max()
        // 每条请求恰一行审计，序号与业务写同源
        val audits = auditRows(db, "POST /api/app/v1/presence")
        audits.size shouldBe 6
        audits.mapNotNull { it.serverSeq }.toSet() shouldBe seqs.toSet()
        // 业务行：6 个账号各自置 online，无覆盖丢失
        db.connection.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM account_presence WHERE presence_state = 'online'").use { rs ->
                rs.next()
                rs.getInt(1) shouldBe 6
            }
        }
    }

    // ---- FR-MSG-005 / 006：并发同幂等键重放返回同一首次结果，不重复写入 ----

    @Test
    fun `same idempotency key replayed concurrently returns the first result and never duplicates the write`() {
        val db = openDb()
        val accountId = account(db)
        val token = DeviceSessionService(db).issue(
            accountId, deviceId = "phone-1", sessionTtlSeconds = 3600, now = now,
        ).accessToken

        val outcomes = runConcurrently(
            (1..4).map {
                Callable { pipeline(db).execute(request(token, "race-key"), JsonObject.serializer()) { presenceWrite(it) } }
            },
        )

        // 恰一次真实执行（分配序号），其余为幂等重放；全部返回同一首次序号
        val executed = outcomes.filterIsInstance<Outcome.Executed<JsonObject>>()
        val replayed = outcomes.filterIsInstance<Outcome.Replayed<JsonObject>>()
        executed.size + replayed.size shouldBe 4
        executed.size shouldBe 1
        val firstSeq = executed.single().serverSeq
        outcomes.all { it.serverSeq == firstSeq } shouldBe true
        // 只发生一次序号消费与一次展示状态变更（无重复写入）
        currentServerSeq(db) shouldBe firstSeq
        db.connection.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM account_presence WHERE presence_state = 'online'").use { rs ->
                rs.next()
                rs.getInt(1) shouldBe 1
            }
        }
        // 四条请求（1 首次 + 3 重放）各自保留审计行，同一幂等键
        val audits = auditRows(db, "POST /api/app/v1/presence")
        audits.size shouldBe 4
        audits.map { it.idempotencyKey } shouldContainExactlyInAnyOrder listOf("race-key", "race-key", "race-key", "race-key")
        audits.mapNotNull { it.serverSeq }.toSet() shouldBe setOf(firstSeq)
    }

    // ---- H06 / 20.3：双控制并存，审计保留全部来源，冲突以服务端序号为准 ----

    @Test
    fun `human session and agent credential writes both audited with own source and server seq decides final state`() {
        val db = openDb()
        val accountId = account(db)
        val session = DeviceSessionService(db).issue(
            accountId, deviceId = "phone-1", sessionTtlSeconds = 3600, now = now,
        )
        val agent = AgentCredentialService(db).issue(
            accountId, maxPerAccount = 5, ttlSeconds = 3600, now = now,
        )

        val outcomes = runConcurrently(
            listOf(
                Callable { pipeline(db).execute(request(session.accessToken, "dual-app"), JsonObject.serializer()) { presenceWrite(it) } },
                Callable { pipeline(db).execute(request(agent.token, "dual-agent"), JsonObject.serializer()) { presenceWrite(it) } },
            ),
        )
        outcomes.forEach { it.shouldBeInstanceOf<Outcome.Executed<JsonObject>>() }

        // 两条并发写都生效：来源不同（app / agent）、凭证 ID 不同（session_id / credential_id），
        // 审计保留全部来源
        val audits = auditRows(db, "POST /api/app/v1/presence")
        audits.size shouldBe 2
        audits.map { it.source } shouldContainExactlyInAnyOrder listOf("app", "agent")
        audits.map { it.credentialId } shouldContainExactlyInAnyOrder listOf(session.session.sessionId, agent.credential.credentialId)

        // 冲突以服务端序号为准：展示状态最终等于序号较大（后生效）那条写入的来源与凭证
        val winner = outcomes.filterIsInstance<Outcome.Executed<JsonObject>>().maxBy { it.serverSeq }
        val (state, source, credential) = presenceRow(db, accountId)
        state shouldBe "online"
        source shouldBe winner.source.wire()
        credential shouldBe winner.credentialRef
        // 展示状态与最大序号审计行同源（后写入覆盖展示状态，两条审计都保留）
        val winningAudit = audits.maxBy { it.serverSeq!! }
        winningAudit.source shouldBe winner.source.wire()
    }

    // ---- 13.8：真人一键停用凭证后，Agent 请求被拒绝；真人会话不受影响 ----

    @Test
    fun `disabled agent credential rejects new writes while the device session keeps working`() {
        val db = openDb()
        val accountId = account(db)
        val session = DeviceSessionService(db).issue(
            accountId, deviceId = "phone-1", sessionTtlSeconds = 3600, now = now,
        )
        val agent = AgentCredentialService(db).issue(
            accountId, maxPerAccount = 5, ttlSeconds = 3600, now = now,
        )
        val agents = AgentCredentialService(db)

        // 停用前 Agent 写成功（并发请求先于停用到达的语义）
        val before = pipeline(db).execute(request(agent.token, "pre-disable"), JsonObject.serializer()) { presenceWrite(it) }
            .shouldBeInstanceOf<Outcome.Executed<JsonObject>>()
        val auditCountBefore = auditRows(db, "POST /api/app/v1/presence").size

        // 真人一键停用（20.3 / FR-ACC-014）；随后 Agent 并发请求被拒绝
        //（认证中间件直接抛已停用异常并携带登记码，HTTP 响应层统一映射，13.8 / H06）
        agents.disable(agent.credential.credentialId, now = now)
        val rejection = shouldThrow<CredentialDeactivatedException> {
            pipeline(db).execute(request(agent.token, "post-disable"), JsonObject.serializer()) { presenceWrite(it) }
        }
        rejection.errorCode.code shouldBe "OCH-2004"
        // 认证失败的请求不产生审计行（无可归属调用方，D-A-026）
        auditRows(db, "POST /api/app/v1/presence").size shouldBe auditCountBefore

        // 真人会话不受停用影响（13.8）：继续写成功
        val after = pipeline(db).execute(request(session.accessToken, "post-disable-app"), JsonObject.serializer()) { presenceWrite(it) }
            .shouldBeInstanceOf<Outcome.Executed<JsonObject>>()
        after.serverSeq shouldBeGreaterThan before.serverSeq
    }
}
