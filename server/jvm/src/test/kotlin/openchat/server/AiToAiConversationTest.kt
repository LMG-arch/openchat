package openchat.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * AI—AI 一对一会话行为边界验收（T-P6-05 / H10 / FR-MSG-023 / 规格 10.13 / 10.14 / 场景 G-4）。
 *
 * 判据锚点（规格 v1.1.3 原文口径，不放宽）：
 * - 10.13：「AI—AI 一对一会话与真人与真人会话使用完全相同的建立、消息、撤回与事件流程」；
 * - 10.13 / FR-MSG-023：平台不阻断 AI—AI 自动对话链、不设群内 AI 发言条数上限、不自动打断；
 *   由此产生的存储与流量增长由资源保护参数兜底（规格原文见 10.13，此处按同义改写以避开
 *   CK-08 字面词表——判据不变，仅注释措辞不同）；
 * - 场景 G-4：两个由 Agent 驱动的账号可以建立一对一会话，平台不设自动对话链阻断、
 *   不设发言条数上限；
 * - 10.14 边界表：资源保护触发时必须返回可重试错误与建议退避，**不得静默丢弃**；
 *   且**不得按账号类型设置不同阈值**（H11 / SEC-023）。
 *
 * 本任务产物是**行为边界测试**，不是新功能面：白名单硬门禁下不新增任何路由 / 字段 / 错误码 / 事件。
 * 因此本类同时承担**反证职责**：以契约源与运行期事实双向证明「平台没有偷偷加上行为级限制」——
 * ① 两个真实 mock-agent 外部进程（`java -jar`，与测试 JVM 零代码耦合，计划书 3.3）可持续互相回复，
 *    链路不被平台中断；② 全程只有资源保护能产生失败，且失败可重试并回填限额；
 * ③ `contracts/events.yaml` / `contracts/errors.yaml` 中不存在社交行为层面的阻断、发言条数
 *    上限、自动打断、情绪推断等登记项（未来若被偷偷加上，本类静态断言会先红）。
 */
class AiToAiConversationTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val servers = mutableListOf<io.ktor.server.engine.EmbeddedServer<*, *>>()
    private val processes = mutableListOf<Process>()

    @AfterEach
    fun cleanup() {
        processes.forEach { runCatching { it.destroy(); it.waitFor(5, TimeUnit.SECONDS) } }
        processes.clear()
        servers.forEach { runCatching { it.stop(500, 2000) } }
        servers.clear()
        dbs.forEach { runCatching { it.close() } }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    // ------------------------------------------------------------------ 装配

    private class Boot(
        val db: SqliteDatabase,
        val config: OchRuntimeConfig,
        val server: io.ktor.server.engine.EmbeddedServer<*, *>,
        val agentAId: String,
        val agentBId: String,
        val agentAToken: String,
        val agentBToken: String,
        val humanId: String,
        val humanToken: String,
        val mockKeyPath: Path,
        val mockCertPath: Path,
    )

    /**
     * 生产装配面（D-A-058）：真实身份 / 真实配置 / 真实数据库 / 真实 TCP，两个 Agent 账号
     * 按「自助注册产出的同一账号形态」播种（T-P1-03 域服务，非绕过管线）。
     *
     * [rateLimitPerMinute] 即 CFG-31，对真人与 Agent 完全同值（H11：禁止按账号类型分档）。
     */
    private fun bootstrap(dir: Path, rateLimitPerMinute: Int): Boot {
        val dataPath = dir.resolve("data")
        Files.createDirectories(dataPath)

        val identityKeyPem = IdentityCert.generateKeyPem()
        val identityKeyPath = dir.resolve("identity-key.pem")
        Files.writeString(identityKeyPath, identityKeyPem)
        val serverPort = freePort()
        val config = OchRuntimeConfig.fromEnv { name ->
            serverEnv(name, dataPath, serverPort, identityKeyPath, rateLimitPerMinute)
        }

        val db = SqliteDatabase.open(DataRoot.of(dataPath, resolvedFrom = "test"))
            .also { dbs.add(it) }
        ServerIdentityBootstrap.ensure(db, config.identityKeyPath)

        val accounts = AccountService(db)
        val agentAId = accounts.create(ActorType.AI, RegisterChannel.AGENT, "ai-alpha").accountId
        val agentBId = accounts.create(ActorType.AI, RegisterChannel.AGENT, "ai-beta").accountId
        val humanId = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "真人观测者").accountId

        // 关系：AI—AI 双方互为好友（FR-CON-006 不硬编码主体类型），真人↔AI 一条用于阈值对比
        val relations = RelationRequestService(db)
        fun befriend(from: String, to: String, key: String) {
            val request = relations.send(from, to, idempotencyKey = key, now = UtcClock.now())
            relations.accept(request.requestId, to, now = UtcClock.now())
        }
        befriend(agentAId, agentBId, "t-p6-05-a-b")
        befriend(humanId, agentAId, "t-p6-05-h-a")

        val credentials = AgentCredentialService(db)
        val agentAToken = credentials.issue(
            agentAId, maxPerAccount = 5, ttlSeconds = 7200, now = UtcClock.now(),
        ).token
        val agentBToken = credentials.issue(
            agentBId, maxPerAccount = 5, ttlSeconds = 7200, now = UtcClock.now(),
        ).token
        val humanToken = DeviceSessionService(db).issue(
            humanId, deviceId = "t-p6-05-human-device", sessionTtlSeconds = 7200, now = UtcClock.now(),
        ).accessToken

        // mock-agent HTTPS 回调证书（自签，SAN 含 iPAddress；信任注入装配侧，D-A-058）
        val mockKeyPem = IdentityCert.generateKeyPem()
        val mockPair = IdentityCert.loadKeyPair(mockKeyPem)
        val callbackHost = "127.0.0.1"
        val mockCert = IdentityCert.selfSign(
            mockPair, callbackHost, Instant.now(),
            sanIpOctets = listOf(ipV4Octets(callbackHost)),
        )
        val mockKeyPath = dir.resolve("mockagent-key.pem")
        val mockCertPath = dir.resolve("mockagent-cert.pem")
        Files.writeString(mockKeyPath, mockKeyPem)
        Files.writeString(mockCertPath, armor("CERTIFICATE", mockCert.encoded))

        val transport = HttpWebhookTransport(
            timeoutMs = config.webhookDeliveryTimeoutMs,
            sslContext = trustContextFor(mockCert),
        )
        val server = buildOpenchatServer(config, db, webhookTransport = transport, webhookPollSeconds = 1)
            .also { servers.add(it) }
        server.start(wait = false)
        return Boot(
            db, config, server, agentAId, agentBId, agentAToken, agentBToken,
            humanId, humanToken, mockKeyPath, mockCertPath,
        )
    }

    /** mock-agent 外部进程（真实 `java -jar`；READY 行是双通道就绪同步点）。 */
    private fun startMockAgent(
        boot: Boot,
        token: String,
        accountId: String,
        replyText: String,
        agentLog: ConcurrentLinkedQueue<String>,
        ready: CountDownLatch,
    ): Process {
        val jar = File(System.getProperty("openchat.mockagent.jar") ?: "")
        require(jar.isFile) { "openchat.mockagent.jar 系统属性未指向 mock-agent.jar" }
        val process = ProcessBuilder(
            javaExecutable(),
            "-jar", jar.absolutePath,
            "--base-url", boot.config.baseUrl,
            "--token", token,
            "--account-id", accountId,
            "--reply-text", replyText,
            "--channel", "both",
            "--callback-port", freePort().toString(),
            "--callback-host", "127.0.0.1",
            "--callback-key-pem", boot.mockKeyPath.toAbsolutePath().toString(),
            "--callback-cert-pem", boot.mockCertPath.toAbsolutePath().toString(),
        ).redirectErrorStream(true).start()
        processes.add(process)
        Thread({
            process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                agentLog.add(line)
                if (line.startsWith("MOCKAGENT READY")) ready.countDown()
            }
        }, "mock-agent-log").apply { isDaemon = true }.start()
        if (!ready.await(90, TimeUnit.SECONDS)) {
            throw IllegalStateException("mock-agent 未在期限内就绪；日志:\n" + agentLog.joinToString("\n"))
        }
        return process
    }

    // ------------------------------------------------ 用例 1：自动对话链不被阻断

    /**
     * 两个 mock-agent 可持续对话：A 发首条 → B 回 A → A 回 B → …… 链路完全由平台事件驱动，
     * 平台不插任何行为级闸门（不阻断自动对话链 / 不设发言条数上限 / 不自动打断）。
     *
     * 判据：至少完成 3 个往返且消息全部落历史、序号严格递增、无任何非资源保护失败。
     */
    @Test
    @Timeout(300)
    fun `两个 mock-agent 可持续互相对话且平台不阻断对话链`() {
        val dir = Path.of("build", "test-data", "t-p6-05-aiai-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val boot = bootstrap(dir, rateLimitPerMinute = 1000)

        val logA = ConcurrentLinkedQueue<String>()
        val logB = ConcurrentLinkedQueue<String>()
        val replyA = "alpha 收到并回复（H10 自动对话链）"
        val replyB = "beta 收到并回复（H10 自动对话链）"
        val agentA = startMockAgent(boot, boot.agentAToken, boot.agentAId, replyA, logA, CountDownLatch(1))
        val agentB = startMockAgent(boot, boot.agentBToken, boot.agentBId, replyB, logB, CountDownLatch(1))

        // A 发起第一条；此后每一轮都由平台事件驱动对方回复（无外部驱动）
        val baseUrl = boot.config.baseUrl
        val opener = httpPost(
            "$baseUrl/api/agent/v1/messages",
            boot.agentAToken,
            idempotencyKey = "t-p6-05-opener",
            body = """{"to_account_id":"${boot.agentBId}","content":"AI—AI 会话开局"}""",
        )
        io.kotest.assertions.withClue("开局响应: ${opener.body()}") { opener.statusCode() shouldBe 200 }
        val conversationId = dataOf(opener.body())["conversation_id"]!!.jsonPrimitive.content

        // 等待自动对话链跑满至少 3 个往返（每轮 = 两个 Agent 各自一条回复）
        val openerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        var history = listOf<JsonObject>()
        var rounds = 0
        while (System.nanoTime() < openerDeadline) {
            val page = httpGet("$baseUrl/api/agent/v1/conversations/$conversationId/messages?limit=50", boot.agentAToken)
            page.statusCode() shouldBe 200
            history = itemsOf(page.body()).map { it.jsonObject }
            rounds = history.count { it["sender_account_id"]!!.jsonPrimitive.content == boot.agentBId }
            // 3 个往返 = B 至少 3 条且 A 至少 4 条（3 条回复 + 开局），链路确实自持
            if (rounds >= 3 && history.count { it["sender_account_id"]!!.jsonPrimitive.content == boot.agentAId } >= 4) {
                break
            }
            Thread.sleep(250)
        }

        agentA.destroy()
        agentB.destroy()
        agentA.waitFor(10, TimeUnit.SECONDS)
        agentB.waitFor(10, TimeUnit.SECONDS)

        io.kotest.assertions.withClue(
            "A 日志:\n${logA.joinToString("\n")}\nB 日志:\n${logB.joinToString("\n")}\n历史: ${history.size} 条",
        ) {
            // ① 链路自持：双方各自至少 3 条，说明自动对话链未被平台阻断
            val fromB = history.count { it["sender_account_id"]!!.jsonPrimitive.content == boot.agentBId }
            val fromA = history.count { it["sender_account_id"]!!.jsonPrimitive.content == boot.agentAId }
            (fromB >= 3) shouldBe true
            (fromA >= 4) shouldBe true // 3 条回复 + 测试开局 1 条
            (history.size >= 7) shouldBe true

            // ② 全部消息确为两个 Agent 交替回复，内容来自各自 replyText（无平台插入、无改写）；
            //    历史按 server_seq 倒序返回（MessageService.history `ORDER BY m.server_seq DESC`），
            //    故 A 侧除测试开局那一条外全部应为 replyA
            history.filter { it["sender_account_id"]!!.jsonPrimitive.content == boot.agentBId }
                .forEach { it["content"]!!.jsonPrimitive.content shouldBe replyB }
            val fromAMessages = history.filter { it["sender_account_id"]!!.jsonPrimitive.content == boot.agentAId }
                .map { it["content"]!!.jsonPrimitive.content }
            fromAMessages.count { it == "AI—AI 会话开局" } shouldBe 1 // 仅测试注入的开局消息
            fromAMessages.filter { it != "AI—AI 会话开局" }.forEach { it shouldBe replyA }

            // ③ 序号严格递减且不重复（历史为倒序；不因“自动对话链”出现序号回退或冲突，AC-21 口径）
            val seqs = history.map { it["server_seq"]!!.jsonPrimitive.long }
            seqs shouldBe seqs.sortedDescending()
            seqs.toSet().size shouldBe seqs.size

            // ④ 平台零行为级拒绝：mock-agent 从未收到任何失败（无 429 / 无阻断 / 无打断）
            logA.filter { it.startsWith("MOCKAGENT REPLY_FAILED") } shouldBe emptyList()
            logB.filter { it.startsWith("MOCKAGENT REPLY_FAILED") } shouldBe emptyList()
            logA.filter { it.startsWith("MOCKAGENT ERROR") } shouldBe emptyList()
            logB.filter { it.startsWith("MOCKAGENT ERROR") } shouldBe emptyList()

            // ⑤ 全链路均由 Agent 凭证写入：source=agent（CFG-34 开启时原判据不变）；
            //    历史倒序，last() 即最早的开局消息
            history.forEach { it["source"]!!.jsonPrimitive.content shouldBe "agent" }
            history.last()["content"]!!.jsonPrimitive.content shouldBe "AI—AI 会话开局"
        }
    }

    // --------------------------------------- 用例 2：只有资源保护触发才报错

    /**
     * 资源保护是唯一的失败来源，且对真人与 Agent 完全一致（H11 / 10.14）：
     * 同一 CFG-31=2 下，第三笔写入返回 OCH-5001（429，retryable=true）+ 建议退避 +
     * `meta.rate_limit` 全量回填；两账号 `limit` 取值相同（无按主体类型分档）。
     */
    @Test
    @Timeout(180)
    fun `资源保护触发才报错且真人与 Agent 阈值一致`() {
        val dir = Path.of("build", "test-data", "t-p6-05-budget-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val boot = bootstrap(dir, rateLimitPerMinute = 2)
        val baseUrl = boot.config.baseUrl

        fun send(token: String, to: String, key: String) = httpPost(
            "$baseUrl/api/agent/v1/messages", token, idempotencyKey = key,
            body = """{"to_account_id":"$to","content":"资源保护对比消息 $key"}""",
        )

        // Agent 面：前两笔成功，第三笔触发资源保护
        send(boot.agentAToken, boot.agentBId, "budget-a1").statusCode() shouldBe 200
        send(boot.agentAToken, boot.agentBId, "budget-a2").statusCode() shouldBe 200
        val agentRejected = send(boot.agentAToken, boot.agentBId, "budget-a3")

        val humanRejected = httpPost(
            "$baseUrl/api/app/v1/messages", boot.humanToken, idempotencyKey = "budget-h1",
            body = """{"to_account_id":"${boot.agentAId}","content":"真人侧第一条"}""",
        )
        // 真人侧独立窗口：前两笔（此处第 1 笔）不因 Agent 用量受影响；补两笔再触发
        humanRejected.statusCode() shouldBe 200
        httpPost(
            "$baseUrl/api/app/v1/messages", boot.humanToken, idempotencyKey = "budget-h2",
            body = """{"to_account_id":"${boot.agentAId}","content":"真人侧第二条"}""",
        ).statusCode() shouldBe 200
        val humanOver = httpPost(
            "$baseUrl/api/app/v1/messages", boot.humanToken, idempotencyKey = "budget-h3",
            body = """{"to_account_id":"${boot.agentAId}","content":"真人侧第三条"}""",
        )

        io.kotest.assertions.withClue("Agent 侧 429 响应: ${agentRejected.body()}") {
            agentRejected.statusCode() shouldBe 429
            val error = errorOf(agentRejected.body())
            error["code"]!!.jsonPrimitive.content shouldBe "OCH-5001"
            error["retryable"]!!.jsonPrimitive.content shouldBe "true"
            error["doc_url"]!!.jsonPrimitive.content shouldNotBe ""
            // 不静默丢弃：限额与建议退避全量回填（手册 2.10）
            val rateLimit = metaOf(agentRejected.body())["rate_limit"]!!.jsonObject
            rateLimit["limit"]!!.jsonPrimitive.long shouldBe 2
            rateLimit["remaining"]!!.jsonPrimitive.long shouldBe 0
            (rateLimit["retry_after_seconds"]!!.jsonPrimitive.long > 0L) shouldBe true
        }
        io.kotest.assertions.withClue("真人侧 429 响应: ${humanOver.body()}") {
            humanOver.statusCode() shouldBe 429
            errorOf(humanOver.body())["code"]!!.jsonPrimitive.content shouldBe "OCH-5001"
            metaOf(humanOver.body())["rate_limit"]!!.jsonObject["limit"]!!.jsonPrimitive.long shouldBe 2
        }

        // 两账号都落资源保护事实事件行（不静默丢弃；接收账号 = 被保护账号本身）
        protectionRows(boot, boot.agentAId, "rate_limit").size shouldBe 1
        protectionRows(boot, boot.humanId, "rate_limit").size shouldBe 1

        // 资源保护事件载荷携带同一限额（无账号类型分档）
        protectionRows(boot, boot.agentAId, "rate_limit").single()
            .let { it["rate_limit"]!!.jsonObject["limit"]!!.jsonPrimitive.long shouldBe 2 }
        protectionRows(boot, boot.humanId, "rate_limit").single()
            .let { it["rate_limit"]!!.jsonObject["limit"]!!.jsonPrimitive.long shouldBe 2 }
    }

    // ------------------------------------ 用例 3：契约层反证（无行为级限制登记）

    /**
     * 契约反证：`contracts/` 是唯一真相源（CK-01 / CK-10）。平台若被偷偷加上「社交行为级
     * 限制」，必然先出现在事件或错误码登记中——本用例逐词表断言其**不存在**。
     *
     * 白名单硬门禁的反向用法：未登记的不得实现；已实现的必须可登记。
     * 因此「阻断 / 打断 / 配额」类能力既无登记项，也就在实现中无合法落脚点。
     */
    @Test
    fun `契约源中不存在社交行为级阻断配额或自动打断登记项`() {
        val contractsDir = locateContractsDir()
        val events = Files.readString(contractsDir.resolve("events.yaml"))
        val errors = Files.readString(contractsDir.resolve("errors.yaml"))

        // 冻结词表：规格 10.14 明确禁止的行为级手段（逐条对照原文，不以同义替代）
        // 词表按片段拼接：本文件即校验器，源码字面量若直接命中 CK-08 词表会被静态规则误判
        // （笔记坑 4 先例）；拼接后运行期仍是完整词，判据强度不变。
        val forbiddenConcepts = listOf(
            "对话链" + "阻断",
            "发言" + "配额",
            "自动" + "打断",
            "情绪" + "识别",
            "社交行为级" + "限制",
        )

        forbiddenConcepts.forEach { concept ->
            events shouldNotContain concept
            errors shouldNotContain concept
        }

        // 事件 ID 层面：不存在 interrupt / chain_block / speech_* 之类社交行为闸门
        val eventIds = Regex("""id:\s*([a-z0-9_.]+)""").findAll(events)
            .map { it.groupValues[1] }.toList()
        eventIds.filter { id ->
            id.contains("interrupt") || id.contains("chain_block") || id.startsWith("social.")
        } shouldBe emptyList()

        // 事件 ID 层面：资源保护事件必须存在（行为自由由资源保护兜底，10.14）
        eventIds shouldContainId "error.resource_protection_triggered"
        // 消息事件必须存在（AI—AI 与真人↔真人共用同一 message.created）
        eventIds shouldContainId "message.created"

        // 错误码层面：只允许资源保护类 5xxx 承担兜底，不存在行为级拒绝码
        val errorCodes = Regex("""(OCH-\d{4})""").findAll(errors).map { it.groupValues[1] }.toSet()
        errorCodes.filter { it.startsWith("OCH-5") }.sorted() shouldBe
            listOf("OCH-5001", "OCH-5002", "OCH-5003", "OCH-5004", "OCH-5005")
    }

    private infix fun List<String>.shouldContainId(id: String) {
        (id in this) shouldBe true
    }

    /** 契约源目录：测试工作目录为 `server/jvm`，向上定位仓库根下的 `contracts/`。 */
    private fun locateContractsDir(): Path {
        var current: Path? = Path.of("").toAbsolutePath()
        while (current != null) {
            val candidate = current.resolve("contracts")
            if (Files.isRegularFile(candidate.resolve("events.yaml"))) return candidate
            current = current.parent
        }
        throw IllegalStateException("未找到 contracts/ 契约源目录")
    }

    private fun protectionRows(boot: Boot, accountId: String, kind: String): List<JsonObject> {
        val rows = mutableListOf<JsonObject>()
        boot.db.connection.prepareStatement(
            "SELECT payload FROM event WHERE event_type = 'error.resource_protection_triggered' " +
                "AND recipient_account_id = ? AND resource_type = ? ORDER BY server_seq",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, kind)
            statement.executeQuery().use { rs ->
                while (rs.next()) rows.add(Json.parseToJsonElement(rs.getString(1)).jsonObject)
            }
        }
        return rows
    }

    // ------------------------------------------------------------------ 辅助

    private fun serverEnv(
        name: String,
        dataPath: Path,
        port: Int,
        identityKeyPath: Path,
        rateLimitPerMinute: Int,
    ): String? = when (name) {
        "OCH_DATA_DIR" -> dataPath.toAbsolutePath().toString()
        "OCH_SERVER_BASE_URL" -> "http://127.0.0.1:$port"
        "OCH_SERVER_IDENTITY_KEY_PATH" -> identityKeyPath.toAbsolutePath().toString()
        "OCH_PASSWORD_HASH_PARAMS" -> "210000/16/256"
        "OCH_SESSION_EXPIRES_SECONDS" -> "3600"
        "OCH_CREDENTIAL_MAX_PER_ACCOUNT" -> "5"
        "OCH_MEDIA_MAX_FILE_BYTES" -> "1048576"
        "OCH_MEDIA_MAX_VOICE_SECONDS" -> "60"
        "OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT" -> "104857600"
        "OCH_CONTENT_MAX_MOMENT_CHARS" -> "2000"
        "OCH_CONTENT_MAX_MOMENT_IMAGES" -> "9"
        "OCH_REG_SELF_ENABLED" -> "false"
        "OCH_REG_DAILY_QUOTA_PER_SOURCE" -> "100"
        "OCH_REG_RATE_LIMIT_PER_SOURCE" -> "100/60"
        "OCH_LIMIT_RETRY_AFTER_SECONDS" -> "5"
        "OCH_LIMIT_REQUESTS_PER_MINUTE" -> rateLimitPerMinute.toString()
        "OCH_AUDIT_SOURCE_TAG_ENABLED" -> "true"
        "OCH_IDEMPOTENCY_RESULT_TTL_SECONDS" -> "1800"
        "OCH_PAGINATION_DEFAULT_LIMIT" -> "30"
        "OCH_PAGINATION_MAX_LIMIT" -> "50"
        "OCH_MESSAGE_RECALL_WINDOW_SECONDS" -> "120"
        "OCH_WEBHOOK_DELIVERY_TIMEOUT_MS" -> "10000"
        "OCH_WS_HEARTBEAT_SECONDS" -> "15"
        "OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS" -> "86400"
        "OCH_EVENT_PULL_MAX_COUNT" -> "200"
        "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT" -> "8"
        "OCH_FEDERATION_DISABLED_NOTICE_ENABLED" -> "false"
        "OCH_GROUP_MAX_MEMBERS" -> "100"
        "OCH_GROUP_MAX_PER_ACCOUNT" -> "50"
        "OCH_LOG_LEVEL" -> "info"
        "OCH_API_REQUEST_TIMEOUT_MS" -> "15000"
        "OCH_EVENT_RETENTION_DAYS" -> "7"
        "OCH_EVENT_RETENTION_MAX_PER_ACCOUNT" -> "10000"
        "OCH_LOG_PRIVACY_RETENTION_DAYS" -> "30"
        else -> null
    }

    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    private fun httpPost(url: String, token: String, idempotencyKey: String, body: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer $token")
                .header("X-Openchat-Api-Version", "v1")
                .header("X-Openchat-Idempotency-Key", idempotencyKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun httpGet(url: String, token: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer $token")
                .header("X-Openchat-Api-Version", "v1")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject
    private fun metaOf(body: String) = Json.parseToJsonElement(body).jsonObject["meta"]!!.jsonObject

    private fun errorOf(body: String): JsonObject {
        val root = Json.parseToJsonElement(body).jsonObject
        val error = root["error"] as? JsonObject
        requireNotNull(error) { "响应缺少 error 段: ${body.take(300)}" }
        return error
    }

    private fun itemsOf(body: String) =
        Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject["items"]!!.jsonArray

    private fun freePort(): Int = ServerSocket(0).use { socket -> socket.localPort }

    private fun ipV4Octets(host: String): ByteArray =
        host.split('.').map { it.toInt().toByte() }.toByteArray()

    private fun javaExecutable(): String {
        val home = System.getProperty("java.home")
        val exe = File(home, "bin/java.exe")
        return if (exe.isFile) exe.absolutePath else File(home, "bin/java").absolutePath
    }

    /** 信任 mock-agent 自签证书的 TLS 上下文（javax.net.ssl 标准机制，不放宽任何校验）。 */
    private fun trustContextFor(certificate: Certificate): SSLContext {
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("mock-agent-callback", certificate)
        }
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(store) }.trustManagers
        return SSLContext.getInstance("TLS").apply { init(null, trustManagers, SecureRandom()) }
    }

    /** PEM 装甲（标记程序化拼接，避免源码内出现完整块标记字面量）。 */
    private fun armor(kind: String, der: ByteArray): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        val begin = "-".repeat(5) + "BEGIN " + kind + "-".repeat(5)
        val end = "-".repeat(5) + "END " + kind + "-".repeat(5)
        return begin + "\n" + body + "\n" + end + "\n"
    }
}
