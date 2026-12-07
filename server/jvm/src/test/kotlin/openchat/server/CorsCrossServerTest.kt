package openchat.server

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import openchat.core.servermeta.ServerMetadataService
import openchat.core.servermeta.ServerMetadataSettings
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 桌面端与多服务器跨域互通测试（D-A-557）：
 * 验证合法 http/https Origin 的 OPTIONS 预检、GET 元数据回显与非法协议 Origin 拦截。
 */
class CorsCrossServerTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()

    private val settings = ServerMetadataSettings(
        baseUrl = "http://127.0.0.1:18117",
        displayName = "星语测试第二服",
        serverVersion = ServerVersions.SERVER_VERSION,
        contractVersion = openchat.contracts.ApiVersions.CONTRACT_VERSION,
        federationNoticeEnabled = true,
        selfRegistrationEnabled = true,
        registrationMethod = "open",
        registrationDailyQuota = 100,
        mediaMaxFileBytes = 20971520,
        mediaMaxVoiceSeconds = 60,
        storageBytesPerAccount = 536870912,
        transcribeAdapter = null,
        pushAdapter = null,
        relayType = null,
        relayUrl = null,
    )

    private fun openMetadataService(): ServerMetadataService {
        val dir = Path.of("build", "test-data", "cors-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        dbs.add(db)
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'k', ?, 'active', ?, ?)",
        ).use { statement ->
            val now = UtcClock.now()
            statement.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c7777")
            statement.setString(2, "aa11bb22cc33dd44ee55ff6677889900aabbccddeeff00112233445566778899")
            statement.setString(3, now)
            statement.setString(4, now)
            statement.executeUpdate()
        }
        return ServerMetadataService(db, settings)
    }

    @AfterEach
    fun cleanup() {
        dbs.forEach { it.close() }
        dbs.clear()
        roots.forEach { ServerJvmTestDirs.delete(it) }
        roots.clear()
    }

    private fun io.ktor.server.application.Application.installCorsAndMetadata(service: ServerMetadataService) {
        installOpenchatCors()
        routing { serverV1(service) }
    }

    @Test
    fun `合法 Origin 的 OPTIONS 预检返回 204 并放行全部星语请求头`() = testApplication {
        val service = openMetadataService()
        application { installCorsAndMetadata(service) }

        val response = client.options("/api/server/v1/metadata") {
            header(HttpHeaders.Origin, "http://127.0.0.1:18116")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(
                HttpHeaders.AccessControlRequestHeaders,
                "Authorization, Content-Type, X-Openchat-Api-Version, X-Openchat-Request-Id, X-Openchat-Idempotency-Key, X-Openchat-Client",
            )
        }

        response.status shouldBe HttpStatusCode.NoContent
        response.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe "http://127.0.0.1:18116"
        response.headers[HttpHeaders.Vary] shouldContain "Origin"
        val allowMethods = response.headers[HttpHeaders.AccessControlAllowMethods] ?: ""
        allowMethods shouldContain "GET"
        allowMethods shouldContain "POST"
        allowMethods shouldContain "PUT"
        allowMethods shouldContain "PATCH"
        allowMethods shouldContain "DELETE"
        allowMethods shouldContain "OPTIONS"
        val allowHeaders = response.headers[HttpHeaders.AccessControlAllowHeaders] ?: ""
        allowHeaders shouldContain "Authorization"
        allowHeaders shouldContain "Content-Type"
        allowHeaders shouldContain "X-Openchat-Api-Version"
        allowHeaders shouldContain "X-Openchat-Request-Id"
        allowHeaders shouldContain "X-Openchat-Idempotency-Key"
        allowHeaders shouldContain "X-Openchat-Client"
    }

    @Test
    fun `合法局域网 Origin 请求 GET 元数据返回 200 并回显 CORS 响应头`() = testApplication {
        val service = openMetadataService()
        application { installCorsAndMetadata(service) }

        val response = client.get("/api/server/v1/metadata") {
            header(HttpHeaders.Origin, "http://192.168.1.20:17650")
            header("X-Openchat-Api-Version", "v1")
        }

        response.status shouldBe HttpStatusCode.OK
        response.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe "http://192.168.1.20:17650"
        response.headers[HttpHeaders.Vary] shouldContain "Origin"
    }

    @Test
    fun `非法协议或包含换行注入的 Origin 不得回显 Access-Control-Allow-Origin`() = testApplication {
        val service = openMetadataService()
        application { installCorsAndMetadata(service) }

        val jsOrigin = client.get("/api/server/v1/metadata") {
            header(HttpHeaders.Origin, "javascript:alert(1)")
            header("X-Openchat-Api-Version", "v1")
        }
        jsOrigin.status shouldBe HttpStatusCode.OK
        jsOrigin.headers[HttpHeaders.AccessControlAllowOrigin].shouldBeNull()

        val pathOrigin = client.get("/api/server/v1/metadata") {
            header(HttpHeaders.Origin, "https://example.com/unexpected")
            header("X-Openchat-Api-Version", "v1")
        }
        pathOrigin.headers[HttpHeaders.AccessControlAllowOrigin].shouldBeNull()
    }

    @Test
    fun `无 Origin 请求保持正常响应且不注入多余允许源`() = testApplication {
        val service = openMetadataService()
        application { installCorsAndMetadata(service) }

        val response = client.get("/api/server/v1/metadata") {
            header("X-Openchat-Api-Version", "v1")
        }

        response.status shouldBe HttpStatusCode.OK
        response.headers[HttpHeaders.AccessControlAllowOrigin].shouldBeNull()
    }
}
