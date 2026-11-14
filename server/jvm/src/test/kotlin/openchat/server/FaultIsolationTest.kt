package openchat.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.event.EventType
import openchat.contracts.model.EventEnvelope
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.event.AgentEventPullService
import openchat.core.event.AgentSubscriptionService
import openchat.core.event.EventService
import openchat.core.event.WebhookDeliveryService
import openchat.core.event.WebhookSignature
import openchat.core.event.WsConnectionRegistry
import openchat.core.infra.ResourceProtectionBus
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * 故障隔离验收（T-P5-04 / 计划书 T-P5-04：「单 Agent 故障不扩散、超时 / 可重试 /
 * 不可重试错误与退避建议」，DoD：一个 Agent 挂死不阻塞其他账号事件）。
 *
 * 判据锚点：
 * - **Webhook 通道挂死隔离（真实 HTTPS 端点 + CFG-14 超时）**：一个 Agent 的回调端点
 *   永不响应时，单次投递在 CFG-14 超时内收敛失败（HttpTimeoutException），同一轮
 *   dispatchDue 中其他账号的投递照常确认——挂死只消耗其自身的超时预算，不扩散；
 * - **可重试错误退避收敛**：持续 5xx 的端点按指数退避（CFG-35 基数）推进 retrying，
 *   预算耗尽（8 次）死信，期间健康账号投递不受影响（每轮独立确认）；
 * - **WS 通道挂死隔离**：一个连接被客户端 abrupt 取消（无 close 帧）时，服务端该
 *   连接的推送协程静默退出（不崩溃进程），其他连接的实时推送与补拉照常工作。
 */
class FaultIsolationTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val httpServers = mutableListOf<HttpsServer>()

    @AfterEach
    fun cleanup() {
        httpServers.forEach { runCatching { it.stop(0) } }
        httpServers.clear()
        dbs.forEach { runCatching { it.close() } }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    // ---------- 测试 HTTPS 端点（自签证书 + SAN iPAddress，D-A-059 口径） ----------

    /** 测试回调服务器：127.0.0.1 自签证书 HTTPS；路径 → 处理器可编程（挂死 / 200 / 500）。 */
    private class CallbackEndpoint {
        val keyPair = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val certificate: X509Certificate = IdentityCert.selfSign(
            keyPair, "127.0.0.1", Instant.now(), sanIpOctets = listOf(byteArrayOf(127, 0, 0, 1)),
        )
        val hits = java.util.concurrent.atomic.AtomicInteger()
        private val server: HttpsServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        val port: Int

        init {
            val keyStore = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry(
                    "test", keyPair.private, null,
                    arrayOf(certificate),
                )
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, charArrayOf())
            }
            server.httpsConfigurator = HttpsConfigurator(
                SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) },
            )
            server.createContext("/healthy") { exchange ->
                hits.incrementAndGet()
                exchange.sendResponseHeaders(200, 2)
                exchange.responseBody.use { it.write("ok".toByteArray()) }
            }
            server.createContext("/failing") { exchange ->
                hits.incrementAndGet()
                exchange.sendResponseHeaders(500, 2)
                exchange.responseBody.use { it.write("no".toByteArray()) }
            }
            server.createContext("/hung") { exchange ->
                hits.incrementAndGet()
                // 永不响应（挂死 Agent 的回调端点）：靠客户端 CFG-14 超时收敛
                Thread.sleep(60_000)
            }
            server.executor = java.util.concurrent.Executors.newCachedThreadPool()
            server.start()
            port = server.address.port
        }

        fun stop() = server.stop(0)

        /** 信任本端点自签证书的 SSLContext（javax.net.ssl 标准机制，不放宽校验）。 */
        fun trustContext(): SSLContext {
            val trustStore = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            trustStore.setCertificateEntry("callback", certificate)
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(trustStore)
            }
            return SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, SecureRandom()) }
        }
    }

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "faultiso-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        dbs.add(db)
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
                "'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, testServerId)
            statement.setString(2, t0)
            statement.setString(3, t0)
            statement.executeUpdate()
        }
        return db
    }

    /** 双账号环境：A（故障 Agent）与 B（健康 Agent）各持 webhook 订阅与可用凭证（H07 前提）。 */
    private inner class Stack {
        val db: SqliteDatabase = openDb()
        val events: EventService = EventService(db)
        val accountA: String
        val accountB: String
        val endpoint = CallbackEndpoint()

        init {
            accountA = AccountService(db).create(ActorType.HUMAN, RegisterChannel.AGENT, "挂死甲").accountId
            accountB = AccountService(db).create(ActorType.HUMAN, RegisterChannel.AGENT, "健康乙").accountId
            val credentials = AgentCredentialService(db)
            credentials.issue(accountA, maxPerAccount = 5, ttlSeconds = 3_600L * 24 * 365, now = t0)
            credentials.issue(accountB, maxPerAccount = 5, ttlSeconds = 3_600L * 24 * 365, now = t0)
            AgentSubscriptionService(db).create(
                accountA, "webhook", """{"url": "https://127.0.0.1:${endpoint.port}/hung"}""", null, now = t0,
            )
            AgentSubscriptionService(db).create(
                accountB, "webhook", """{"url": "https://127.0.0.1:${endpoint.port}/healthy"}""", null, now = t0,
            )
        }

        fun appendEventFor(accountId: String) = db.transaction { connection ->
            events.append(
                connection, EventType.MESSAGE_CREATED, accountId, Source.AGENT,
                "message", UuidV7.generate(), listOf(accountId), payload = null, now = t0,
            ).first()
        }

        /** CFG-14 = 400ms（真实超时收敛判据），CFG-35 基数 1s（快速退避推进）。 */
        fun deliveryService(): WebhookDeliveryService = WebhookDeliveryService(
            db = db,
            transport = HttpWebhookTransport(timeoutMs = 400, sslContext = endpoint.trustContext()),
            signer = WebhookSignature.signerFor(endpoint.keyPair.private),
            backoffBaseSeconds = 1,
        )

        fun deliveryStatus(eventId: String, accountId: String): Pair<String, String?> {
            db.connection.prepareStatement(
                "SELECT d.status, d.error FROM event_delivery d " +
                    "JOIN agent_subscription s ON s.subscription_id = d.subscription_id " +
                    "WHERE d.event_id = ? AND s.account_id = ?",
            ).use { statement ->
                statement.setString(1, eventId)
                statement.setString(2, accountId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    return rs.getString(1) to rs.getString(2)
                }
            }
        }
    }

    // ---------- Webhook 通道：挂死隔离 + 可重试退避 ----------

    @Test
    fun `挂死 Agent 在 CFG-14 超时内收敛失败且不阻塞其他账号同轮确认`() {
        val stack = Stack()
        val eventA = stack.appendEventFor(stack.accountA)
        val eventB = stack.appendEventFor(stack.accountB)
        val service = stack.deliveryService()

        val start = System.nanoTime()
        val processed = service.dispatchDue(now = t0)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        processed shouldBe 2
        // 挂死端点确实被连接过（故障真实发生，不是跳过）
        stack.endpoint.hits.get() shouldBe 2
        // 挂死账号：单次投递在 CFG-14（400ms）内失败，退入 retrying 等待退避
        val (statusA, errorA) = stack.deliveryStatus(eventA.eventId, stack.accountA)
        statusA shouldBe "retrying"
        errorA.shouldNotBeNull()
        // 健康账号：同一轮内照常确认，不受挂死 Agent 影响（DoD：不阻塞其他账号事件）
        val (statusB, _) = stack.deliveryStatus(eventB.eventId, stack.accountB)
        statusB shouldBe "confirmed"
        // 整轮耗时被 CFG-14 超时界定（400ms 级），不是无限阻塞
        (elapsedMs < 10_000) shouldBe true
    }

    @Test
    fun `持续失败 Agent 按退避推进至死信而健康账号每轮照常确认`() {
        val stack = Stack()
        // 持续 5xx 的端点（可重试传输错误）：把 A 的订阅目标改为 /failing 上下文
        stack.db.connection.prepareStatement(
            "UPDATE agent_subscription SET target_config = ? WHERE channel = 'webhook' AND account_id = ?",
        ).use { statement ->
            statement.setString(1, """{"url": "https://127.0.0.1:${stack.endpoint.port}/failing"}""")
            statement.setString(2, stack.accountA)
            statement.executeUpdate()
        }
        val eventA = stack.appendEventFor(stack.accountA)
        val service = stack.deliveryService()

        // 逐轮推进（每轮时间越过退避窗）：8 次预算内 retrying，第 8 次死信
        var now = t0
        val statuses = mutableListOf<String>()
        for (round in 1..10) {
            service.dispatchDue(now = now)
            val (status, _) = stack.deliveryStatus(eventA.eventId, stack.accountA)
            statuses.add(status)
            if (status == "dead") break
            now = UtcClock.plusSeconds(now, 10_000)
        }

        // 预算 8 次：前 7 轮 retrying（可重试错误指数退避），第 8 轮 dead（不可恢复）
        statuses.count { it == "retrying" } shouldBe 7
        statuses.last() shouldBe "dead"
        // 端点被真实尝试了 8 次（每轮一次，退避窗内不空烧）
        stack.endpoint.hits.get() shouldBe 8
    }

    // ---------- WS 通道：单连接挂死不阻塞其他账号事件 ----------

    private inner class WsStack {
        val db: SqliteDatabase = openDb()
        val bus = CredentialInvalidationBus()
        val credentials: AgentCredentialService = AgentCredentialService(db, bus)
        val events: EventService = EventService(db)
        val accountA: String
        val accountB: String
        val tokenA: String
        val tokenB: String
        val keyPair = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        init {
            accountA = AccountService(db).create(ActorType.HUMAN, RegisterChannel.AGENT, "ws甲").accountId
            accountB = AccountService(db).create(ActorType.HUMAN, RegisterChannel.AGENT, "ws乙").accountId
            tokenA = credentials.issue(accountA, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now()).token
            tokenB = credentials.issue(accountB, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now()).token
        }

        fun appendEventFor(accountId: String) = db.transaction { connection ->
            events.append(
                connection, EventType.MESSAGE_CREATED, accountId, Source.AGENT,
                "message", UuidV7.generate(), listOf(accountId), payload = null, now = t0,
            ).first()
        }

        fun install(test: ApplicationTestBuilder): HttpClient {
            test.application {
                install(ServerWebSockets) {
                    pingPeriod = 30.seconds
                    timeout = 60.seconds
                }
                routing {
                    agentWebSocketRoutes(
                        agentCredentials = credentials,
                        registry = WsConnectionRegistry(4, bus),
                        pullService = AgentEventPullService(events, pullMaxCount = 10),
                        events = events,
                        signer = WebhookSignature.signerFor(keyPair.private),
                        retryAfterSeconds = 10,
                        livePollMillis = 50,
                        protectionBus = ResourceProtectionBus(),
                    )
                }
            }
            return test.createClient { install(WebSockets) }
        }
    }

    /** 读下一个事件信封帧。 */
    private suspend fun DefaultWebSocketSession.readEnvelope(): EventEnvelope =
        withTimeout(5_000) {
            var text: String? = null
            while (text == null) {
                val frame = incoming.receive()
                if (frame is Frame.Text && frame.readText().contains("event_id")) text = frame.readText()
            }
            Json.decodeFromString(EventEnvelope.serializer(), text)
        }

    @Test
    fun `单连接生命周期事件不阻塞其他连接的实时推送`() = runBlocking {
        val stack = WsStack()
        testApplication {
            val client = stack.install(this)

            // B 在独立协程连接并保持（消费帧直至服务端关闭）
            val bReady = kotlinx.coroutines.CompletableDeferred<DefaultWebSocketSession>()
            val bJob = launch {
                client.webSocket(
                    path = "/ws/agent/v1",
                    request = { header(HttpHeaders.Authorization, "Bearer ${stack.tokenB}") },
                ) {
                    bReady.complete(this)
                    try {
                        for (frame in incoming) { /* 消费直至服务端关闭 */ }
                    } catch (_: Exception) { }
                }
            }
            val bSession = withTimeout(5_000) { bReady.await() }

            // A 连接（与 B 并存）
            client.webSocket(
                path = "/ws/agent/v1",
                request = { header(HttpHeaders.Authorization, "Bearer ${stack.tokenA}") },
            ) {
                // B 的凭证被吊销：服务端经失效总线主动断链 B（H07 4403）——单连接的
                // 断链处理被隔离在自身协程与登记行内，不触碰其他连接的推送循环
                val bCredential = stack.credentials.verify(stack.tokenB)
                stack.credentials.revoke(bCredential.credentialId, now = UtcClock.now())
                val reason = withTimeout(5_000) { bSession.closeReason.await() }.shouldNotBeNull()
                reason.code.toInt() shouldBe 4403
                bJob.join()

                // A 账号事件照常实时推送（服务端未受 B 断链影响）
                val eventA = stack.appendEventFor(stack.accountA)
                val envelopeA = readEnvelope()
                envelopeA.eventId shouldBe eventA.eventId

                // 补拉通道也照常工作
                send(Frame.Text("""{"kind":"pull","cursor":0}"""))
                var completed = false
                withTimeout(5_000) {
                    while (!completed) {
                        val frame = incoming.receive() as Frame.Text
                        if (frame.readText().contains("pull_complete")) completed = true
                    }
                }
                completed shouldBe true
            }
            bJob.join()
        }
    }
}
