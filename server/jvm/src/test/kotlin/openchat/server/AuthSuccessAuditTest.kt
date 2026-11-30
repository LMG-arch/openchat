package openchat.server

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.auth.PasswordHashParams
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import openchat.registration.RegistrationPolicy
import openchat.registration.RegistrationService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 匿名入口成功审计写失败不得覆盖成功结果（D-A-447，承接审查交接 SUGGESTION-1 / D-A-441 同族）。
 *
 * 调用方复用 `X-Openchat-Request-Id`（契约允许的追踪 ID）时，第二次成功认证的审计 INSERT
 * 触发 `api_request.request_id` 主键 UNIQUE 冲突。业务（设备会话签发）已落库、明文令牌只在
 * 待返回响应里，若审计冲突冒泡则用户看到 OCH-7002 且令牌丢失。判据要求：第二次仍返回 200
 * 且 `access_token` 非空，`device_session` 新增一行，`api_request` 按该 request_id 恰一行。
 */
class AuthSuccessAuditTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val t0 = "2026-11-14T09:00:00.000Z"
    private val password = "{{SECRET_auths1}}"
    private val username = "d-a-447-human"
    private val hashParams = PasswordHashParams(
        iterations = PasswordHashParams.MIN_ITERATIONS,
        saltBytes = PasswordHashParams.MIN_SALT_BYTES,
        keyBits = PasswordHashParams.MIN_KEY_BITS,
    )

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

    private inner class Stack {
        val db: SqliteDatabase

        init {
            val dir = Path.of("build", "test-data", "auth-success-audit-${System.nanoTime()}").toAbsolutePath()
            Files.createDirectories(dir)
            roots.add(dir)
            db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
            db.connection.prepareStatement(
                "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                    "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
                    "'active', ?, ?)",
            ).use { statement ->
                statement.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c4470")
                statement.setString(2, t0)
                statement.setString(3, t0)
                statement.executeUpdate()
            }
        }

        fun install(test: ApplicationTestBuilder): HttpClient {
            val registration = RegistrationService(
                db = db,
                policy = RegistrationPolicy(
                    selfRegistrationEnabled = false,
                    verificationMethod = null,
                    dailyQuotaPerSource = 10,
                    rateLimitRequests = 1000,
                    rateLimitWindowSeconds = 60,
                    retryAfterSeconds = 30,
                ),
            )
            test.application {
                routing {
                    authAppV1(
                        db = db,
                        registration = registration,
                        limits = AuthRouteLimits(
                            sessionTtlSeconds = 3600,
                            credentialTtlSeconds = 3600,
                            credentialMaxPerAccount = 5,
                        ),
                        passwordHashParams = hashParams,
                    )
                }
            }
            return test.createClient { }
        }
    }

    private suspend fun HttpClient.authPost(
        path: String,
        body: String,
        idempotencyKey: String,
        requestId: String,
    ): HttpResponse = post("/api/app/v1$path") {
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        header("X-Openchat-Request-Id", requestId)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun field(body: String, name: String): String? =
        dataOf(body)[name]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.content

    private fun countRowsWhere(db: SqliteDatabase, sql: String, vararg params: String): Int =
        db.connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }

    @Test
    fun `reused request id on successful human login keeps token and one audit row`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val requestId = UuidV7.generate()

            // 第一次成功写：注册（含设备会话）+ 成功审计落库，占用 request_id
            val registered = client.authPost(
                "/auth/registrations",
                """{"display_name":"甲","username":"$username","password":"$password",""" +
                    """"device_id":"d-a-447-device-1"}""",
                idempotencyKey = "d-a-447-reg",
                requestId = requestId,
            )
            registered.status shouldBe HttpStatusCode.OK
            countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM api_request WHERE request_id = ?",
                requestId,
            ) shouldBe 1
            val sessionsAfterRegistration = countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM device_session",
            )

            // 同一 request_id 用正确口令成功登录：业务已签发会话，审计主键冲突不得顶替成功响应
            val loggedIn = client.authPost(
                "/auth/sessions",
                """{"username":"$username","password":"$password","device_id":"d-a-447-device-2"}""",
                idempotencyKey = "d-a-447-login",
                requestId = requestId,
            )
            loggedIn.status shouldBe HttpStatusCode.OK
            field(loggedIn.bodyAsText(), "access_token")?.isNotBlank() shouldBe true
            countRowsWhere(stack.db, "SELECT COUNT(*) FROM device_session") shouldBe
                sessionsAfterRegistration + 1
            countRowsWhere(
                stack.db,
                "SELECT COUNT(*) FROM api_request WHERE request_id = ?",
                requestId,
            ) shouldBe 1
        }
    }
}
