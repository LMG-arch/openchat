package openchat.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.PasswordCredentialService
import openchat.core.auth.PasswordHashParams
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.util.Base64

/**
 * CHG-031（D-A-552）行为判据：
 * 1. `AccountProfileView` 返回人类账号登录用户名 `username`；
 * 2. App 设备会话可签发、列表查询（脱密无明文）并一键吊销名下 Agent 凭证，签发出的令牌立即可调 `/api/agent/v1/`，
 *    吊销后立刻失效（OCH-2003）；
 * 3. 越权吊销他人凭证与不存在同形返回 `403 OCH-3001`；
 * 4. Agent 凭证不得越面调用 App 凭证管理接口（全部 `401 OCH-2001`）；
 * 5. 非法有效期与超出 CFG-30 上限返回 `422 OCH-1007`。
 */
class AgentCredentialRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private val servers = mutableListOf<io.ktor.server.engine.EmbeddedServer<*, *>>()
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    @AfterEach
    fun cleanup() {
        servers.forEach { runCatching { it.stop(200, 500) } }
        servers.clear()
        dbs.forEach { runCatching { it.close() } }
        dbs.clear()
        roots.forEach { dir ->
            runCatching {
                Files.walk(dir).use { stream ->
                    stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
        roots.clear()
    }

    private data class Boot(
        val db: SqliteDatabase,
        val baseUrl: String,
        val tokenA: String,
        val tokenB: String,
        val accountA: String,
    )

    private fun bootServer(maxCredsPerAccount: Int = 2): Boot {
        val dir = Path.of("build", "test-data", "agent-cred-routes-${System.nanoTime()}").toAbsolutePath()
        val dataDir = dir.resolve("data")
        val secretDir = dir.resolve("secrets")
        Files.createDirectories(dataDir)
        Files.createDirectories(secretDir)
        roots.add(dir)

        val keyPath = secretDir.resolve("identity.pem")
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded)
        val beginTag = "-".repeat(5) + "BEGIN PRIVATE KEY" + "-".repeat(5)
        val endTag = "-".repeat(5) + "END PRIVATE KEY" + "-".repeat(5)
        Files.writeString(keyPath, "$beginTag\n$b64\n$endTag\n")

        val port = ServerSocket(0).use { it.localPort }
        val env = mapOf(
            "OCH_DATA_DIR" to dataDir.toString(),
            "OCH_SERVER_BASE_URL" to "http://127.0.0.1:$port",
            "OCH_SERVER_DISPLAY_NAME" to "cred-test-server",
            "OCH_SERVER_IDENTITY_KEY_PATH" to keyPath.toString(),
            "OCH_MEDIA_MAX_FILE_BYTES" to "1048576",
            "OCH_MEDIA_MAX_VOICE_SECONDS" to "60",
            "OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT" to "10485760",
            "OCH_CONTENT_MAX_MOMENT_CHARS" to "1000",
            "OCH_CONTENT_MAX_MOMENT_IMAGES" to "9",
            "OCH_REG_SELF_ENABLED" to "false",
            "OCH_REG_DAILY_QUOTA_PER_SOURCE" to "100",
            "OCH_REG_RATE_LIMIT_PER_SOURCE" to "30/60",
            "OCH_LIMIT_RETRY_AFTER_SECONDS" to "5",
            "OCH_LIMIT_REQUESTS_PER_MINUTE" to "600",
            "OCH_AUDIT_SOURCE_TAG_ENABLED" to "true",
            "OCH_IDEMPOTENCY_RESULT_TTL_SECONDS" to "3600",
            "OCH_PAGINATION_DEFAULT_LIMIT" to "30",
            "OCH_PAGINATION_MAX_LIMIT" to "100",
            "OCH_MESSAGE_RECALL_WINDOW_SECONDS" to "120",
            "OCH_WEBHOOK_DELIVERY_TIMEOUT_MS" to "3000",
            "OCH_API_REQUEST_TIMEOUT_MS" to "15000",
            "OCH_WS_HEARTBEAT_SECONDS" to "30",
            "OCH_EVENT_RETENTION_DAYS" to "7",
            "OCH_EVENT_RETENTION_MAX_PER_ACCOUNT" to "10000",
            "OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS" to "86400",
            "OCH_EVENT_PULL_MAX_COUNT" to "200",
            "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT" to "5",
            "OCH_GROUP_MAX_MEMBERS" to "100",
            "OCH_GROUP_MAX_PER_ACCOUNT" to "20",
            "OCH_LOG_LEVEL" to "info",
            "OCH_LOG_PRIVACY_RETENTION_DAYS" to "30",
            "OCH_FEDERATION_DISABLED_NOTICE_ENABLED" to "true",
            "OCH_PASSWORD_HASH_PARAMS" to "210000/16/256",
            "OCH_SESSION_EXPIRES_SECONDS" to "3600",
            "OCH_CREDENTIAL_MAX_PER_ACCOUNT" to maxCredsPerAccount.toString(),
            "OCH_ADMIN_INITIAL_ACCOUNT" to "admin_root",
        )
        val config = OchRuntimeConfig.fromEnv { env[it] }
        val db = SqliteDatabase.open(DataRoot.of(dataDir, resolvedFrom = "test")).also { dbs.add(it) }
        ServerIdentityBootstrap.ensure(db, config.identityKeyPath)

        val accounts = AccountService(db)
        val passwords = PasswordCredentialService(db)
        val sessions = DeviceSessionService(db)
        val now = UtcClock.now()

        val accA = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "惊鸿").accountId
        passwords.create(accA, "jinghong_user", "Passw0rd1234!", config.passwordHashParams, now)
        val tokenA = sessions.issue(accA, "dev-a", 3600L, now).accessToken

        val accB = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "小李").accountId
        passwords.create(accB, "xiaoli_user", "Passw0rd1234!", config.passwordHashParams, now)
        val tokenB = sessions.issue(accB, "dev-b", 3600L, now).accessToken

        val server = buildOpenchatServer(config, db, webhookPollSeconds = 60)
        server.start(wait = false)
        servers.add(server)
        return Boot(db, "http://127.0.0.1:$port", tokenA, tokenB, accA)
    }

    @Test
    fun `profile returns login username and session manages agent credentials end to end`() {
        val boot = bootServer(maxCredsPerAccount = 2)

        // 1. 资料接口返回登录用户名 username
        val profResp = httpGet("${boot.baseUrl}/api/app/v1/accounts/me/profile", boot.tokenA)
        profResp.statusCode() shouldBe 200
        val profData = dataOf(profResp.body())
        profData["display_name"]!!.jsonPrimitive.content shouldBe "惊鸿"
        profData["username"]!!.jsonPrimitive.content shouldBe "jinghong_user"

        // 2. 初始凭证列表为空
        val emptyList = httpGet("${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials", boot.tokenA)
        emptyList.statusCode() shouldBe 200
        dataOf(emptyList.body())["items"]!!.jsonArray.size shouldBe 0

        // 3. 签发新 Agent 凭证并拿一次性明文令牌
        val issuedResp = httpPostJson(
            "${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials",
            boot.tokenA,
            "idem-issue-1",
            """{"ttl_seconds":86400}""",
        )
        issuedResp.statusCode() shouldBe 200
        val issuedData = dataOf(issuedResp.body())
        val agentToken = issuedData["credential_token"]!!.jsonPrimitive.content
        val credObj = issuedData["credential"]!!.jsonObject
        val credId = credObj["credential_id"]!!.jsonPrimitive.content
        credObj["account_id"]!!.jsonPrimitive.content shouldBe boot.accountA
        credObj["status"]!!.jsonPrimitive.content shouldBe "active"

        // 4. 列表查询不含明文 token
        val listAfter = httpGet("${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials", boot.tokenA)
        listAfter.statusCode() shouldBe 200
        listAfter.body() shouldNotContain agentToken
        dataOf(listAfter.body())["items"]!!.jsonArray.size shouldBe 1

        // 5. 用签发出的 Agent 令牌直接调用 Agent 面读写资料成功
        val agentProf = httpGet("${boot.baseUrl}/api/agent/v1/accounts/me/profile", agentToken)
        agentProf.statusCode() shouldBe 200
        dataOf(agentProf.body())["username"]!!.jsonPrimitive.content shouldBe "jinghong_user"

        val agentPatch = httpPatchJson(
            "${boot.baseUrl}/api/agent/v1/accounts/me/profile",
            agentToken,
            "idem-agent-patch-1",
            """{"signature":"Agent 开放接口签名测试"}""",
        )
        agentPatch.statusCode() shouldBe 200
        dataOf(agentPatch.body())["signature"]!!.jsonPrimitive.content shouldBe "Agent 开放接口签名测试"

        // 6. 列表已刷新 last_used_at
        val listUsed = httpGet("${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials", boot.tokenA)
        val usedItem = dataOf(listUsed.body())["items"]!!.jsonArray.first().jsonObject
        usedItem["last_used_at"]!!.jsonPrimitive.content shouldNotBe ""

        // 7. Agent 凭证严禁调用 App 凭证管理接口（全部 401 OCH-2001）
        val agentListDenied = httpGet("${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials", agentToken)
        agentListDenied.statusCode() shouldBe 401
        errorCodeOf(agentListDenied.body()) shouldBe "OCH-2001"

        val agentIssueDenied = httpPostJson(
            "${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials",
            agentToken,
            "idem-agent-issue-denied",
            """{"ttl_seconds":3600}""",
        )
        agentIssueDenied.statusCode() shouldBe 401
        errorCodeOf(agentIssueDenied.body()) shouldBe "OCH-2001"

        // 8. 越权吊销他人凭证：账号 B 吊销 A 的凭证 → 403 OCH-3001
        val crossRevoke = httpDelete(
            "${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials/$credId",
            boot.tokenB,
            "idem-cross-revoke",
        )
        crossRevoke.statusCode() shouldBe 403
        errorCodeOf(crossRevoke.body()) shouldBe "OCH-3001"

        // 9. 本人一键吊销后，Agent 令牌立刻失效（401 OCH-2003）
        val revokeResp = httpDelete(
            "${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials/$credId",
            boot.tokenA,
            "idem-revoke-1",
        )
        revokeResp.statusCode() shouldBe 200
        dataOf(revokeResp.body())["status"]!!.jsonPrimitive.content shouldBe "revoked"

        val afterRevoke = httpGet("${boot.baseUrl}/api/agent/v1/accounts/me/profile", agentToken)
        afterRevoke.statusCode() shouldBe 401
        errorCodeOf(afterRevoke.body()) shouldBe "OCH-2003"
    }

    @Test
    fun `invalid ttl and cfg 30 credential limit are rejected with OCH-1007`() {
        val boot = bootServer(maxCredsPerAccount = 1)

        val badTtl = httpPostJson(
            "${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials",
            boot.tokenA,
            "idem-bad-ttl",
            """{"ttl_seconds":10}""",
        )
        badTtl.statusCode() shouldBe 422
        errorCodeOf(badTtl.body()) shouldBe "OCH-1007"

        val first = httpPostJson(
            "${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials",
            boot.tokenA,
            "idem-cap-1",
            """{"ttl_seconds":3600}""",
        )
        first.statusCode() shouldBe 200

        val second = httpPostJson(
            "${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials",
            boot.tokenA,
            "idem-cap-2",
            """{"ttl_seconds":3600}""",
        )
        second.statusCode() shouldBe 422
        errorCodeOf(second.body()) shouldBe "OCH-1007"

        val missingRevoke = httpDelete(
            "${boot.baseUrl}/api/app/v1/accounts/me/agent_credentials/${UuidV7.generate()}",
            boot.tokenA,
            "idem-missing-revoke",
        )
        missingRevoke.statusCode() shouldBe 403
        errorCodeOf(missingRevoke.body()) shouldBe "OCH-3001"
    }

    private fun httpGet(url: String, token: String): HttpResponse<String> {
        val req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $token")
            .header("X-Openchat-Api-Version", "v1")
            .GET()
            .build()
        return http.send(req, HttpResponse.BodyHandlers.ofString())
    }

    private fun httpPostJson(url: String, token: String, idem: String, body: String): HttpResponse<String> {
        val req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $token")
            .header("X-Openchat-Api-Version", "v1")
            .header("X-Openchat-Idempotency-Key", idem)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(req, HttpResponse.BodyHandlers.ofString())
    }

    private fun httpPatchJson(url: String, token: String, idem: String, body: String): HttpResponse<String> {
        val req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $token")
            .header("X-Openchat-Api-Version", "v1")
            .header("X-Openchat-Idempotency-Key", idem)
            .header("Content-Type", "application/json")
            .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(req, HttpResponse.BodyHandlers.ofString())
    }

    private fun httpDelete(url: String, token: String, idem: String): HttpResponse<String> {
        val req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $token")
            .header("X-Openchat-Api-Version", "v1")
            .header("X-Openchat-Idempotency-Key", idem)
            .DELETE()
            .build()
        return http.send(req, HttpResponse.BodyHandlers.ofString())
    }

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun errorCodeOf(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
}
