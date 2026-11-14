package openchat.server

import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.model.ServerMetadata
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
 * 元信息 HTTP 路由测试（T-P1-07 / CT-01 / AC-38 / 手册 2.4）：
 * 统一三段封装；X-Openchat-Api-Version 缺失 / 不一致 OCH-4003（守卫失效用例）；
 * 联邦未启动机读字段；身份未初始化 OCH-7005；request_id 缺失回填。
 */
class MetadataRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()

    private val settings = ServerMetadataSettings(
        baseUrl = "https://home.example.internal",
        displayName = "星语自建实例",
        serverVersion = ServerVersions.SERVER_VERSION,
        contractVersion = openchat.contracts.ApiVersions.CONTRACT_VERSION,
        federationNoticeEnabled = true,
        selfRegistrationEnabled = false,
        registrationMethod = null,
        registrationDailyQuota = null,
        mediaMaxFileBytes = 20971520,
        mediaMaxVoiceSeconds = 60,
        storageBytesPerAccount = 536870912,
        transcribeAdapter = null,
        pushAdapter = null,
        relayType = null,
        relayUrl = null,
    )

    private fun openDb(seedIdentity: Boolean): ServerMetadataService {
        val dir = Path.of("build", "test-data", "routes-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        dbs.add(db)
        if (seedIdentity) {
            db.connection.prepareStatement(
                "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                    "status, created_at, updated_at) VALUES (1, ?, 'k', ?, 'active', ?, ?)",
            ).use { statement ->
                val now = UtcClock.now()
                statement.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999")
                statement.setString(2, "aa11bb22cc33dd44ee55ff6677889900aabbccddeeff00112233445566778899")
                statement.setString(3, now)
                statement.setString(4, now)
                statement.executeUpdate()
            }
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

    /** 统一装配：routing 调用收进以 Application 为唯一接收者的扩展，规避测试块多接收者歧义。 */
    private fun io.ktor.server.application.Application.installMetadataRoutes(service: ServerMetadataService) {
        routing { serverV1(service) }
    }

    private fun metadataJson(body: String) =
        Json.parseToJsonElement(body).jsonObject

    @Test
    fun `metadata returns unified envelope with machine readable federation disabled`() = testApplication {
        val service = openDb(seedIdentity = true)
        application { installMetadataRoutes(service) }

        val response = client.get("/api/server/v1/metadata") {
            headers["X-Openchat-Api-Version"] = "v1"
        }
        response.status shouldBe HttpStatusCode.OK

        val envelope = metadataJson(response.bodyAsText())
        envelope.keys shouldBe setOf("data", "meta", "error")
        val data = envelope["data"]!!.jsonObject

        // AC-38 / H12：联邦未启用，机读
        val federation = data["federation"]!!.jsonObject
        federation["enabled"]!!.jsonPrimitive.content shouldBe "false"
        federation["disabled_notice_enabled"]!!.jsonPrimitive.content shouldBe "true"

        // 稳定身份与 TLS 指纹在场
        data["server_id"]!!.jsonPrimitive.content shouldBe "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
        data["cert_fingerprint"]!!.jsonPrimitive.content shouldBe
            "aa11bb22cc33dd44ee55ff6677889900aabbccddeeff00112233445566778899"

        // 注册关闭：method / daily_quota_per_source 省略，不填假值
        val registration = data["registration"]!!.jsonObject
        registration.keys shouldBe setOf("self_enabled")

        // meta：request_id 回填、api_version、server_id
        val meta = envelope["meta"]!!.jsonObject
        meta["api_version"]!!.jsonPrimitive.content shouldBe "v1"
        meta["server_id"]!!.jsonPrimitive.content shouldBe "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
        meta["request_id"]!!.jsonPrimitive.content.isNotEmpty() shouldBe true
        // 成功封装 error 恒在场且为 JSON null（三段结构，手册 2.4）
        envelope["error"] shouldBe JsonNull
    }

    @Test
    fun `caller request id is echoed back`() = testApplication {
        val service = openDb(seedIdentity = true)
        application { installMetadataRoutes(service) }
        val response = client.get("/api/server/v1/metadata") {
            headers["X-Openchat-Api-Version"] = "v1"
            headers["X-Openchat-Request-Id"] = "trace-abc-123"
        }
        metadataJson(response.bodyAsText())["meta"]!!.jsonObject["request_id"]!!
            .jsonPrimitive.content shouldBe "trace-abc-123"
    }

    // ---------- 守卫失效：版本门 OCH-4003 ----------

    @Test
    fun `missing version header is refused with OCH-4003`() = testApplication {
        val service = openDb(seedIdentity = true)
        application { installMetadataRoutes(service) }
        val response = client.get("/api/server/v1/metadata")
        response.status shouldBe HttpStatusCode.Conflict
        val envelope = metadataJson(response.bodyAsText())
        envelope["error"]!!.jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-4003"
        envelope["data"] shouldBe JsonNull
    }

    @Test
    fun `mismatched version header is refused with OCH-4003`() = testApplication {
        val service = openDb(seedIdentity = true)
        application { installMetadataRoutes(service) }
        val response = client.get("/api/server/v1/metadata") {
            headers["X-Openchat-Api-Version"] = "v2"
        }
        response.status shouldBe HttpStatusCode.Conflict
        metadataJson(response.bodyAsText())["error"]!!.jsonObject["code"]!!
            .jsonPrimitive.content shouldBe "OCH-4003"
    }

    // ---------- 守卫失效：身份未初始化 OCH-7005 ----------

    @Test
    fun `uninitialized identity is a platform error OCH-7005`() = testApplication {
        val service = openDb(seedIdentity = false)
        application { installMetadataRoutes(service) }
        val response = client.get("/api/server/v1/metadata") {
            headers["X-Openchat-Api-Version"] = "v1"
        }
        response.status shouldBe HttpStatusCode.ServiceUnavailable
        val envelope = metadataJson(response.bodyAsText())
        envelope["error"]!!.jsonObject["code"]!!.jsonPrimitive.content shouldBe "OCH-7005"
        envelope["error"]!!.jsonObject["retryable"]!!.jsonPrimitive.content shouldBe "false"
    }

    @Test
    fun `response decodes as the generated ServerMetadata contract DTO`() = testApplication {
        val service = openDb(seedIdentity = true)
        application { installMetadataRoutes(service) }
        val response = client.get("/api/server/v1/metadata") {
            headers["X-Openchat-Api-Version"] = "v1"
        }
        // 契约可解码（字段可机读的机器判据）：生成物 DTO 无损往返
        val envelope = openchat.contracts.OpenchatJson.decodeFromString(
            kotlinx.serialization.builtins.MapSerializer(
                String.serializer(),
                kotlinx.serialization.json.JsonElement.serializer(),
            ),
            response.bodyAsText(),
        )
        val dataJson = envelope["data"]!!.toString()
        val decoded = openchat.contracts.OpenchatJson.decodeFromString(
            ServerMetadata.serializer(), dataJson)
        decoded.serverVersion shouldBe ServerVersions.SERVER_VERSION
        decoded.federation.enabled shouldBe false
    }
}
