package openchat.server

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.DeviceSessionService
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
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
 * CHG-032（D-A-553）行为判据：
 * 1. 点赞与评论永久落库后，`GET /moments`、`GET /moments/{id}` 与 `GET /accounts/{id}/moments`
 *    必须下发真实持久化的 `author_display_name`、`like_count`、`liked_by_me`、`likes`（含点赞人昵称）与 `comments`；
 * 2. 切换账号 / 重新拉取后点赞状态、点赞人清单与评论完全不丢失；
 * 3. 取消点赞与删除评论后，再次拉取立即同步移除；
 * 4. 非受众陌生人 C 仍收 404 OCH-3002，不泄露任何互动信息。
 */
class MomentInteractionPersistenceTest {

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
        val baseUrl: String,
        val accA: String,
        val accB: String,
        val tokenA: String,
        val tokenB: String,
        val tokenC: String,
    )

    private fun bootServer(): Boot {
        val dir = Path.of("build", "test-data", "moment-persist-${System.nanoTime()}").toAbsolutePath()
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
            "OCH_SERVER_DISPLAY_NAME" to "moment-persist-test",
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
            "OCH_CREDENTIAL_MAX_PER_ACCOUNT" to "10",
            "OCH_ADMIN_INITIAL_ACCOUNT" to "admin_root",
        )
        val config = OchRuntimeConfig.fromEnv { env[it] }
        val db = SqliteDatabase.open(DataRoot.of(dataDir, resolvedFrom = "test")).also { dbs.add(it) }
        ServerIdentityBootstrap.ensure(db, config.identityKeyPath)

        val accounts = AccountService(db)
        val sessions = DeviceSessionService(db)
        val relReqs = RelationRequestService(db)
        val now = UtcClock.now()

        val accA = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "惊鸿").accountId
        val accB = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "小李").accountId
        val accC = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "陌生人丙").accountId
        val req = relReqs.send(accA, accB, "hi", "idem-rel-ab", now)
        relReqs.accept(req.requestId, accB, now)

        val tokenA = sessions.issue(accA, "dev-a", 3600L, now).accessToken
        val tokenB = sessions.issue(accB, "dev-b", 3600L, now).accessToken
        val tokenC = sessions.issue(accC, "dev-c", 3600L, now).accessToken

        val server = buildOpenchatServer(config, db, webhookPollSeconds = 60)
        server.start(wait = false)
        servers.add(server)
        return Boot("http://127.0.0.1:$port", accA, accB, tokenA, tokenB, tokenC)
    }

    @Test
    fun `moment feed detail and personal space persist likes likers liked_by_me and comments across views`() {
        val boot = bootServer()

        // 1. 惊鸿发布动态
        val pub = httpPostJson(
            "${boot.baseUrl}/api/app/v1/moments",
            boot.tokenA,
            "idem-mom-1",
            """{"content":"持久化互动验证动态","audience":{"scope":"all_contacts"}}""",
        )
        pub.statusCode() shouldBe 200
        val momentId = dataOf(pub.body())["moment_id"]!!.jsonPrimitive.content

        // 2. 小李点赞并评论
        val likeResp = httpPostJson(
            "${boot.baseUrl}/api/app/v1/interactions/likes",
            boot.tokenB,
            "idem-like-1",
            """{"moment_id":"$momentId"}""",
        )
        likeResp.statusCode() shouldBe 200

        val cmtResp = httpPostJson(
            "${boot.baseUrl}/api/app/v1/interactions/comments",
            boot.tokenB,
            "idem-cmt-1",
            """{"moment_id":"$momentId","content":"赞得很棒！"}""",
        )
        cmtResp.statusCode() shouldBe 200
        val cmtId = dataOf(cmtResp.body())["comment_id"]!!.jsonPrimitive.content

        // 3. 惊鸿重新拉取动态流，必须看到小李的点赞人记录与评论，且 liked_by_me=false
        val feedA = httpGet("${boot.baseUrl}/api/app/v1/moments", boot.tokenA)
        feedA.statusCode() shouldBe 200
        val itemA = dataOf(feedA.body())["items"]!!.jsonArray.first().jsonObject
        itemA["author_display_name"]!!.jsonPrimitive.content shouldBe "惊鸿"
        itemA["like_count"]!!.jsonPrimitive.int shouldBe 1
        itemA["liked_by_me"]!!.jsonPrimitive.boolean shouldBe false
        val likesA = itemA["likes"]!!.jsonArray
        likesA.size shouldBe 1
        likesA[0].jsonObject["account_id"]!!.jsonPrimitive.content shouldBe boot.accB
        likesA[0].jsonObject["display_name"]!!.jsonPrimitive.content shouldBe "小李"
        val commentsA = itemA["comments"]!!.jsonArray
        commentsA.size shouldBe 1
        commentsA[0].jsonObject["author_display_name"]!!.jsonPrimitive.content shouldBe "小李"
        commentsA[0].jsonObject["content"]!!.jsonPrimitive.content shouldBe "赞得很棒！"

        // 4. 小李重新拉取动态详情与个人空间（模拟切号/刷新），必须看到 liked_by_me=true 且持久化保留
        val detailB = httpGet("${boot.baseUrl}/api/app/v1/moments/$momentId", boot.tokenB)
        detailB.statusCode() shouldBe 200
        val dB = dataOf(detailB.body())
        dB["like_count"]!!.jsonPrimitive.int shouldBe 1
        dB["liked_by_me"]!!.jsonPrimitive.boolean shouldBe true
        dB["likes"]!!.jsonArray.size shouldBe 1
        dB["comments"]!!.jsonArray.size shouldBe 1

        val spaceB = httpGet("${boot.baseUrl}/api/app/v1/accounts/${boot.accA}/moments", boot.tokenB)
        spaceB.statusCode() shouldBe 200
        val spItem = dataOf(spaceB.body())["items"]!!.jsonArray.first().jsonObject
        spItem["liked_by_me"]!!.jsonPrimitive.boolean shouldBe true
        spItem["like_count"]!!.jsonPrimitive.int shouldBe 1

        // 5. 陌生人 C 无权查看，返回 404 OCH-3002
        val detailC = httpGet("${boot.baseUrl}/api/app/v1/moments/$momentId", boot.tokenC)
        detailC.statusCode() shouldBe 404
        errorCodeOf(detailC.body()) shouldBe "OCH-3002"

        // 6. 小李取消点赞并删除评论，再次拉取立即归零
        httpDelete("${boot.baseUrl}/api/app/v1/interactions/likes/$momentId", boot.tokenB, "idem-unlike-1").statusCode() shouldBe 200
        httpDelete("${boot.baseUrl}/api/app/v1/interactions/comments/$cmtId", boot.tokenB, "idem-del-cmt-1").statusCode() shouldBe 200

        val afterA = httpGet("${boot.baseUrl}/api/app/v1/moments/$momentId", boot.tokenA)
        val afterData = dataOf(afterA.body())
        afterData["like_count"]!!.jsonPrimitive.int shouldBe 0
        afterData["liked_by_me"]!!.jsonPrimitive.boolean shouldBe false
        afterData["likes"]!!.jsonArray.size shouldBe 0
        afterData["comments"]!!.jsonArray.size shouldBe 0
    }

    private fun httpGet(url: String, token: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer $token")
                .header("X-Openchat-Api-Version", "v1")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun httpPostJson(url: String, token: String, idem: String, body: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer $token")
                .header("X-Openchat-Api-Version", "v1")
                .header("X-Openchat-Idempotency-Key", idem)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun httpDelete(url: String, token: String, idem: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer $token")
                .header("X-Openchat-Api-Version", "v1")
                .header("X-Openchat-Idempotency-Key", idem)
                .DELETE()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    private fun errorCodeOf(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
}
