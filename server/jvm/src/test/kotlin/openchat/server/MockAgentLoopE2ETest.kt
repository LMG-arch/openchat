package openchat.server

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.io.ByteArrayOutputStream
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
 * mock-agent 外部进程端到端验收（真实外部进程 + 真实 TCP，装配面 = 生产装配面 D-A-058）。
 *
 * - 文字闭环（T-P2-10 / AC-03）：mock-agent 独立于 App 收事件（Webhook HTTPS + WS 双通道，
 *   按 event_id 去重 H20 只回复一次）→ REST 回复落历史（source = agent）→ 投递行 confirmed；
 * - 媒体闭环（T-P3-05 / AC-04 场景 B）：真人两步上传图片并发送媒体消息（FR-MED-006）→
 *   message.created 载荷携带受控媒体访问方式与必要元数据（规格 211 行）→ mock-agent 按
 *   引用派生授权经 GET /api/agent/v1/media/{media_id}/content 读取，并以载荷 SHA-256
 *   核对完整性 → Agent 自行决定回复文字。
 *
 * 共同判据锚点：
 * - mock-agent 以真实外部进程（java -jar）运行，与本测试 JVM 无任何代码耦合（计划书 3.3：
 *   不依赖 App 内部代码——jar 路径是测试与工具之间唯一的接缝）；
 * - 服务端经 [buildOpenchatServer] 以真实 TCP 监听、真实 Webhook 投递循环（1s 轮询）运行；
 * - 双通道同时启用（D-A-054）：同一事件两通道都送达，mock-agent 去重只处理一次。
 */
class MockAgentLoopE2ETest {

    private val roots = mutableListOf<Path>()

    @AfterEach
    fun cleanup() {
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    /** 装配产物（两个场景共用：配置 / 数据库 / 运行中服务端 / 播种账号与凭证 / 回调证书材料）。 */
    private class Boot(
        val db: SqliteDatabase,
        val config: OchRuntimeConfig,
        val server: io.ktor.server.engine.EmbeddedServer<*, *>,
        val humanId: String,
        val agentId: String,
        val deviceToken: String,
        val agentToken: String,
        val mockKeyPath: Path,
        val mockCertPath: Path,
    )

    /** 公共装配：身份 / 配置 / 数据库 / 播种 / mock-agent 回调证书 / 服务端启动（真实 TCP）。 */
    private fun bootstrap(dir: Path): Boot {
        val dbPath = dir.resolve("data")
        Files.createDirectories(dbPath)

        // ---- 服务端配置与身份（真实启动路径：CFG-04 由部署侧提前放置，I.5 纪律）----
        val identityKeyPem = IdentityCert.generateKeyPem()
        val identityKeyPath = dir.resolve("identity-key.pem")
        Files.writeString(identityKeyPath, identityKeyPem)
        val serverPort = freePort()
        val config = OchRuntimeConfig.fromEnv { name -> serverEnv(name, dbPath, serverPort, identityKeyPath) }

        val db = SqliteDatabase.open(DataRoot.of(dbPath, resolvedFrom = "test"))
        ServerIdentityBootstrap.ensure(db, config.identityKeyPath)
        // ---- 领域播种：真人 / Agent 账号、关系、凭证（E2E 只验收事件 / 媒体闭环，
        //      注册 / 登录 HTTP 路由属 B-003 断点，账号创建走域服务不代表绕过管线验收面）----
        val humanId = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "真人").accountId
        val agentId = AccountService(db).create(ActorType.AI, RegisterChannel.AGENT, "mock-agent").accountId
        val requests = RelationRequestService(db)
        val relation = requests.send(humanId, agentId, idempotencyKey = "e2e-rel", now = UtcClock.now())
        requests.accept(relation.requestId, agentId, now = UtcClock.now())
        val deviceToken = DeviceSessionService(db).issue(
            humanId, deviceId = "e2e-human-device", sessionTtlSeconds = 3600, now = UtcClock.now(),
        ).accessToken
        val agentToken = AgentCredentialService(db).issue(
            agentId, maxPerAccount = 5, ttlSeconds = 3600, now = UtcClock.now(),
        ).token

        // ---- mock-agent HTTPS 回调证书（自签，CN = 回调地址主机；信任注入装配侧）----
        val mockAgentJar = File(System.getProperty("openchat.mockagent.jar") ?: "")
        if (!mockAgentJar.isFile) {
            throw IllegalStateException("openchat.mockagent.jar 系统属性未指向 mock-agent.jar")
        }
        val mockKeyPem = IdentityCert.generateKeyPem()
        val mockPair = IdentityCert.loadKeyPair(mockKeyPem)
        val callbackHost = "127.0.0.1"
        val mockCert = IdentityCert.selfSign(
            mockPair,
            callbackHost,
            Instant.now(),
            // TLS 主机名校验只认 SAN（v3 证书不回退 CN，IP 目标必须有 iPAddress 条目，
            // KI-004）：回调证书以合格形态通过标准 TLS 校验，验收侧不放宽任何 TLS 语义
            sanIpOctets = listOf(ipV4Octets(callbackHost)),
        )
        val mockKeyPath = dir.resolve("mockagent-key.pem")
        val mockCertPath = dir.resolve("mockagent-cert.pem")
        Files.writeString(mockKeyPath, mockKeyPem)
        Files.writeString(mockCertPath, armor("CERTIFICATE", mockCert.encoded))

        // ---- 服务端启动（真实 TCP；Webhook 传输信任 mock-agent 自签证书，D-A-058）----
        val transport = HttpWebhookTransport(
            timeoutMs = config.webhookDeliveryTimeoutMs,
            sslContext = trustContextFor(mockCert),
        )
        val server = buildOpenchatServer(config, db, webhookTransport = transport, webhookPollSeconds = 1)
        server.start(wait = false)
        return Boot(db, config, server, humanId, agentId, deviceToken, agentToken, mockKeyPath, mockCertPath)
    }

    /** mock-agent 外部进程启动 + READY 同步（双通道在线 = 回调端点 + Webhook 订阅 + WS）。 */
    private fun startMockAgent(
        boot: Boot,
        callbackPort: Int,
        replyText: String,
        agentLog: ConcurrentLinkedQueue<String>,
        ready: CountDownLatch,
    ): Process {
        val process = ProcessBuilder(
            javaExecutable(),
            "-jar", File(System.getProperty("openchat.mockagent.jar")!!).absolutePath,
            "--base-url", boot.config.baseUrl,
            "--token", boot.agentToken,
            "--account-id", boot.agentId,
            "--reply-text", replyText,
            "--channel", "both",
            "--callback-port", callbackPort.toString(),
            "--callback-host", "127.0.0.1",
            "--callback-key-pem", boot.mockKeyPath.toAbsolutePath().toString(),
            "--callback-cert-pem", boot.mockCertPath.toAbsolutePath().toString(),
        ).redirectErrorStream(true).start()
        Thread({
            process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                agentLog.add(line)
                if (line.startsWith("MOCKAGENT READY")) ready.countDown()
            }
        }, "mock-agent-log").apply { isDaemon = true }.start()
        if (!ready.await(90, TimeUnit.SECONDS)) {
            throw IllegalStateException(
                "mock-agent 未在期限内就绪；日志:\n" + agentLog.joinToString("\n"),
            )
        }
        return process
    }

    @Test
    @Timeout(240)
    fun `mock agent receives events over webhook and websocket and replies via rest`() {
        val dir = Path.of("build", "test-data", "e2e-mockagent-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val boot = bootstrap(dir)
        var process: Process? = null
        try {
            // ---- mock-agent 外部进程（双通道同时收事件）----
            val agentLog = ConcurrentLinkedQueue<String>()
            val ready = CountDownLatch(1)
            val replyText = "mock-agent 已收到你的消息（AC-03）"
            process = startMockAgent(boot, freePort(), replyText, agentLog, ready)

            // ---- 真人经 App 面发送（真实 HTTP / 设备会话 / 写管线全链路）----
            val baseUrl = boot.config.baseUrl
            val content = "你好，这是 AC-03 闭环的第一条消息"
            val send = httpPost(
                "$baseUrl/api/app/v1/messages",
                boot.deviceToken,
                idempotencyKey = "e2e-first-message",
                body = """{"to_account_id":"${boot.agentId}","content":"${jsonEscape(content)}"}""",
            )
            io.kotest.assertions.withClue("发送响应体: ${send.body()}") {
                send.statusCode() shouldBe 200
            }
            val sendData = dataOf(send.body())
            val conversationId = sendData["conversation_id"]!!.jsonPrimitive.content
            sendData["source"]!!.jsonPrimitive.content shouldBe "app"

            // ---- 等待 mock-agent 回复落到历史（Webhook 投递 1s 轮询 + WS 推送并行）----
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            var agentReplies = listOf<kotlinx.serialization.json.JsonObject>()
            while (System.nanoTime() < deadline) {
                val history = httpGet(
                    "$baseUrl/api/app/v1/conversations/$conversationId/messages?limit=50", boot.deviceToken,
                )
                history.statusCode() shouldBe 200
                agentReplies = itemsOf(history.body())
                    .map { it.jsonObject }
                    .filter { it["source"]?.jsonPrimitive?.content == "agent" }
                if (agentReplies.isNotEmpty()) break
                Thread.sleep(250)
            }
            // 闭环判据：真人看到了 mock-agent 的文字回复，恰好一条（双通道去重 H20）
            agentReplies.size shouldBe 1
            agentReplies[0]["content"]!!.jsonPrimitive.content shouldBe replyText
            agentReplies[0]["sender_account_id"]!!.jsonPrimitive.content shouldBe boot.agentId

            // ---- mock-agent 日志判据：两个通道都收到事件、回复只发生一次 ----
            // 双通道独立投递（D-A-054）：WS 实时推送与 Webhook 投递循环节奏不同，
            // 先到者回复、后到者 DUP——轮询等待双通道回执到齐再判定，不做即时断言
            val receiptDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (System.nanoTime() < receiptDeadline) {
                val webhookSeen = agentLog.any {
                    it.startsWith("MOCKAGENT EVENT channel=webhook") ||
                        it.startsWith("MOCKAGENT DUP channel=webhook")
                }
                val wsSeen = agentLog.any {
                    it.startsWith("MOCKAGENT EVENT channel=ws") || it.startsWith("MOCKAGENT DUP channel=ws")
                }
                if (webhookSeen && wsSeen) break
                Thread.sleep(250)
            }
            val webhookReceipts = agentLog.count {
                it.startsWith("MOCKAGENT EVENT channel=webhook") ||
                    it.startsWith("MOCKAGENT DUP channel=webhook")
            }
            val wsReceipts = agentLog.count {
                it.startsWith("MOCKAGENT EVENT channel=ws") || it.startsWith("MOCKAGENT DUP channel=ws")
            }
            io.kotest.assertions.withClue("mock-agent 日志:\n${agentLog.joinToString("\n")}") {
                webhookReceipts shouldBe 1
                wsReceipts shouldBe 1
                agentLog.count { it.startsWith("MOCKAGENT REPLIED ") } shouldBe 1
            }

            // ---- 投递状态机：本人投递行全部 confirmed（含 mock-agent 自己回复产生的事件）----
            val deliveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            var deliveries = listOf<kotlinx.serialization.json.JsonObject>()
            while (System.nanoTime() < deliveryDeadline) {
                val page = httpGet("$baseUrl/api/agent/v1/webhooks/deliveries?limit=50", boot.agentToken)
                page.statusCode() shouldBe 200
                deliveries = itemsOf(page.body()).map { it.jsonObject }
                if (deliveries.isNotEmpty() && deliveries.all { it["status"]!!.jsonPrimitive.content == "confirmed" }) {
                    break
                }
                Thread.sleep(250)
            }
            deliveries.size shouldBe 2 // 真人消息 + mock-agent 回复，各一行（M023 每接收账号一行）
            deliveries.forEach { it["status"]!!.jsonPrimitive.content shouldBe "confirmed" }
        } finally {
            process?.destroy()
            process?.waitFor(5, TimeUnit.SECONDS)
            boot.server.stop(500, 2000)
            boot.db.close()
        }
    }

    @Test
    @Timeout(240)
    fun `human sends image message and agent fetches media via derived authorization`() {
        val dir = Path.of("build", "test-data", "e2e-mockagent-media-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val boot = bootstrap(dir)
        var process: Process? = null
        try {
            val agentLog = ConcurrentLinkedQueue<String>()
            val ready = CountDownLatch(1)
            process = startMockAgent(boot, freePort(), "mock-agent 已收到你的图片（AC-04）", agentLog, ready)

            val baseUrl = boot.config.baseUrl
            // ---- 真人两步上传（App 面真实 HTTP：申请声明 → 受理实测字节，FR-MED-004）----
            val image = pngBytes(4L, 3L)
            val uploadRequest = httpPost(
                "$baseUrl/api/app/v1/media/uploads",
                boot.deviceToken,
                idempotencyKey = "e2e-media-request",
                body = """{"media_type":"image","format":"png","byte_size":${image.size},"width":4,"height":3}""",
            )
            io.kotest.assertions.withClue("上传申请响应体: ${uploadRequest.body()}") {
                uploadRequest.statusCode() shouldBe 200
            }
            val mediaId = dataOf(uploadRequest.body())["media_id"]!!.jsonPrimitive.content
            val uploadContent = httpPostBytes(
                "$baseUrl/api/app/v1/media/uploads/$mediaId/content",
                boot.deviceToken,
                idempotencyKey = "e2e-media-content",
                bytes = image,
            )
            uploadContent.statusCode() shouldBe 200

            // ---- 发送媒体消息（FR-MED-006 三选一 media_id；真实 HTTP / 写管线全链路）----
            val send = httpPost(
                "$baseUrl/api/app/v1/messages",
                boot.deviceToken,
                idempotencyKey = "e2e-media-message",
                body = """{"to_account_id":"${boot.agentId}","media_id":"$mediaId"}""",
            )
            io.kotest.assertions.withClue("发送响应体: ${send.body()}") {
                send.statusCode() shouldBe 200
            }

            // ---- 闭环判据（AC-04 / 规格 211 行）：mock-agent 收到图片消息事件（载荷 media
            //      段 = 受控媒体访问方式与必要元数据），经引用派生授权受控读取并核对校验值；
            //      双通道去重 H20：读取恰好一次且 sha256_ok=true ----
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            var mediaLines = listOf<String>()
            while (System.nanoTime() < deadline) {
                mediaLines = agentLog.filter { it.startsWith("MOCKAGENT MEDIA event_id=") }
                if (mediaLines.isNotEmpty()) break
                Thread.sleep(250)
            }
            io.kotest.assertions.withClue("mock-agent 日志:\n${agentLog.joinToString("\n")}") {
                mediaLines.size shouldBe 1
                mediaLines[0].contains("media_id=$mediaId") shouldBe true
                mediaLines[0].contains("bytes=${image.size}") shouldBe true
                mediaLines[0].contains("sha256_ok=true") shouldBe true
            }

            // Agent 对媒体消息同样文字回复（场景 B 第 4 步：Agent 自行决定如何回复），
            // 回复落历史 source=agent；且无一次受控读取失败
            val replyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            var agentReplies = listOf<kotlinx.serialization.json.JsonObject>()
            while (System.nanoTime() < replyDeadline) {
                val conversations = httpGet("$baseUrl/api/app/v1/conversations?limit=50", boot.deviceToken)
                conversations.statusCode() shouldBe 200
                val conversationId = itemsOf(conversations.body()).first().jsonObject["conversation_id"]!!
                    .jsonPrimitive.content
                val history = httpGet(
                    "$baseUrl/api/app/v1/conversations/$conversationId/messages?limit=50", boot.deviceToken,
                )
                history.statusCode() shouldBe 200
                agentReplies = itemsOf(history.body())
                    .map { it.jsonObject }
                    .filter { it["source"]?.jsonPrimitive?.content == "agent" }
                if (agentReplies.isNotEmpty()) break
                Thread.sleep(250)
            }
            agentReplies.size shouldBe 1
            agentReplies[0]["sender_account_id"]!!.jsonPrimitive.content shouldBe boot.agentId
            agentLog.any { it.startsWith("MOCKAGENT MEDIA_FETCH_FAILED") } shouldBe false
        } finally {
            process?.destroy()
            process?.waitFor(5, TimeUnit.SECONDS)
            boot.server.stop(500, 2000)
            boot.db.close()
        }
    }

    // ---------- 基础设施 ----------

    /** 测试环境部署配置（全部必填 CFG 变量显式给出；速率 / 分页按验收规模放宽）。 */
    private fun serverEnv(name: String, dataPath: Path, port: Int, identityKeyPath: Path): String? = when (name) {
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
        "OCH_LIMIT_REQUESTS_PER_MINUTE" -> "1000"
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

    private fun freePort(): Int = ServerSocket(0).use { socket -> socket.localPort }

    /** IPv4 点分十进制 → 4 字节（SAN iPAddress 编码入参；仅验收本地回环使用）。 */
    private fun ipV4Octets(host: String): ByteArray =
        host.split('.').map { it.toInt().toByte() }.toByteArray()

    private fun javaExecutable(): String {
        val home = System.getProperty("java.home")
        val exe = File(home, "bin/java.exe")
        return if (exe.isFile) exe.absolutePath else File(home, "bin/java").absolutePath
    }

    /** 信任 mock-agent 自签证书的 TLS 上下文（javax.net.ssl 标准机制，D-A-058：不放宽校验）。 */
    private fun trustContextFor(certificate: Certificate): SSLContext {
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("mock-agent-callback", certificate)
        }
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(store) }.trustManagers
        return SSLContext.getInstance("TLS").apply { init(null, trustManagers, SecureRandom()) }
    }

    /** PEM 装甲（标记程序化拼接，避免源码完整块标记字面量——IdentityCert 同纪律）。 */
    private fun armor(kind: String, der: ByteArray): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-".repeat(5) + "BEGIN $kind" + "-".repeat(5) + "\n$body\n" + "-".repeat(5) + "END $kind" + "-".repeat(5) + "\n"
    }

    private fun jsonEscape(text: String): String =
        text.replace("\\", "\\\\").replace("\"", "\\\"")

    /** 最小合法 PNG（恒 33 字节，8 字节签名 + IHDR 宽高——MediaRoutesTest 同夹具）。 */
    private fun pngBytes(width: Long, height: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (width shr 24).toByte(), (width shr 16).toByte(), (width shr 8).toByte(), width.toByte(),
            ),
        )
        out.write(
            byteArrayOf(
                (height shr 24).toByte(), (height shr 16).toByte(), (height shr 8).toByte(), height.toByte(),
            ),
        )
        out.write(byteArrayOf(0x08, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        return out.toByteArray()
    }

    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    private fun httpPost(url: String, token: String, idempotencyKey: String, body: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer $token")
                .header("X-Openchat-Api-Version", "v1")
                .header("X-Openchat-Idempotency-Key", idempotencyKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun httpPostBytes(
        url: String,
        token: String,
        idempotencyKey: String,
        bytes: ByteArray,
    ): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer $token")
                .header("X-Openchat-Api-Version", "v1")
                .header("X-Openchat-Idempotency-Key", idempotencyKey)
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun httpGet(url: String, token: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer $token")
                .header("X-Openchat-Api-Version", "v1")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun itemsOf(body: String) =
        Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject["items"]!!.jsonArray
}
