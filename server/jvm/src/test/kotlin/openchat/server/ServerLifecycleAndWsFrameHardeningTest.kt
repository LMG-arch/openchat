package openchat.server

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.event.AgentEventPullService
import openchat.core.event.EventService
import openchat.core.event.WebhookSignature
import openchat.core.event.WsConnectionRegistry
import openchat.core.infra.ResourceProtectionBus
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/**
 * D-A-527: WebSocket 错误帧 JSON 转义与 Main.kt 停机资源释放判据。
 */
class ServerLifecycleAndWsFrameHardeningTest {

    @Test
    fun `ws error frame escapes backslashes and newlines into valid JSON`() = testApplication {
        val dir = Path.of("build", "test-data", "ws-escape-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        try {
            val t0 = "2026-11-14T09:00:00.000Z"
            db.connection.prepareStatement(
                "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                    "status, created_at, updated_at) VALUES (1, ?, 'pub', 'fp', 'active', ?, ?)",
            ).use { s ->
                s.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c8888")
                s.setString(2, t0)
                s.setString(3, t0)
                s.executeUpdate()
            }
            val bus = CredentialInvalidationBus()
            val accountId = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            val creds = AgentCredentialService(db, bus)
            val issued = creds.issue(
                accountId,
                maxPerAccount = 4,
                ttlSeconds = 3_600,
                now = openchat.persistence.UtcClock.now(),
            )
            val keyPair = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val registry = WsConnectionRegistry(4, bus)

            application {
                install(ServerWebSockets)
                routing {
                    agentWebSocketRoutes(
                        agentCredentials = creds,
                        registry = registry,
                        pullService = AgentEventPullService(EventService(db), 50),
                        events = EventService(db),
                        signer = WebhookSignature.signerFor(keyPair.private),
                        retryAfterSeconds = 5,
                        protectionBus = ResourceProtectionBus(),
                    )
                }
            }

            val client = createClient { install(WebSockets) }
            client.webSocket(
                urlString = "/ws/agent/v1",
                request = { header(HttpHeaders.Authorization, "Bearer ${issued.token}") },
            ) {
                // 发送含真实换行符与反斜杠的未知 kind 控制帧：输出帧不得含未转义换行符，且须可被严格解析
                send(Frame.Text("{\n\"kind\":\"bad\\\\x\"\n}"))
                val frame = incoming.receive() as Frame.Text
                val raw = frame.readText()
                raw.contains('\n') shouldBe false
                raw.contains('\r') shouldBe false
                val parsed = Json.parseToJsonElement(raw).jsonObject
                parsed["kind"]?.jsonPrimitive?.content shouldBe "error"
            }
            registry.close()
        } finally {
            runCatching { db.close() }
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    @Test
    fun `Main buildOpenchatServer subscribes to ApplicationStopped to close schedulers and wsRegistry`() {
        val candidates = listOf(
            File("src/main/kotlin/openchat/server/Main.kt"),
            File("server/jvm/src/main/kotlin/openchat/server/Main.kt"),
        )
        val mainSource = candidates.first { it.isFile }.readText(Charsets.UTF_8)
        mainSource.contains("ApplicationStopped") shouldBe true
        val stopBlock = mainSource.substringAfter("ApplicationStopped")
        stopBlock.contains("webhookScheduler.shutdownNow()") shouldBe true
        stopBlock.contains("transcriptionScheduler.shutdownNow()") shouldBe true
        stopBlock.contains("deletionScheduler.shutdownNow()") shouldBe true
        stopBlock.contains("wsRegistry.close()") shouldBe true
    }
}
