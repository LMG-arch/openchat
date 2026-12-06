package openchat.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.backup.BackupOptions
import openchat.backup.BackupService
import openchat.backup.BackupVerifier
import openchat.backup.RestoreOptions
import openchat.backup.RestoreService
import openchat.persistence.DataRoot
import openchat.persistence.MigrationRegistry
import openchat.persistence.SqliteDatabase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * T-P8-04 全新环境自部署演练（计划书 7.9 第 414 行 / DoD「全新环境可依文档完成部署、升级、
 * 备份、恢复」）。
 *
 * 演练链路（全部经真实生产装配与真实 TCP，不 mock 服务端）：
 * 1. **全新环境部署**：空目录 + 身份私钥 → `buildOpenchatServer` 启动 → `GET /api/server/v1/metadata`
 *    200，数据库自动迁移到程序支持的最新版本（M001 → 最新）；
 * 2. **准备业务数据**：经开放注册路由建真人账号（口令凭证 + 设备会话），记录资料原值；
 * 3. **备份**：停服后以同一数据根做一次**加密**全量备份（CFG-54 / CFG-58 口径）；
 * 4. **破坏性变更**：直接改库把资料改成 `MUTATED`（模拟误操作 / 演练「恢复前状态」）；
 * 5. **恢复**：`RestoreService` 七步流程（保护副本 → 暂存 → 切换 → 撤销设备会话 → 核对）；
 * 6. **恢复后验证**：资料回到备份时刻的值、迁移版本不降级、设备会话已按规格 799 撤销；
 * 7. **重新部署**：同一数据根再次启动服务，metadata 200，且用备份中的口令可重新登录
 *    （证明账号与凭证随备份完整还原）。
 *
 * 环境边界（如实登记，不伪造）：本机仅有 Windows 宿主，无 Docker / Linux 宿主与 Android 设备；
 * 容器 / systemd 三端同产物判据由 `DeploymentMatrixTest` 承担，升级单调与降级拒绝同见该类。
 */
class FreshEnvironmentDrillTest {

    private val roots = mutableListOf<Path>()
    private var db: SqliteDatabase? = null
    private var server: io.ktor.server.engine.EmbeddedServer<*, *>? = null

    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    /** 统一记录最近一次打开的连接，确保演练无论在哪一步失败都能释放 Windows 文件句柄。 */
    private fun openDatabase(dataPath: Path): SqliteDatabase =
        SqliteDatabase.open(DataRoot.of(dataPath, resolvedFrom = "drill")).also { db = it }

    @AfterEach
    fun cleanup() {
        runCatching { server?.stop(500, 2_000) }
        server = null
        runCatching { db?.close() }
        db = null
        roots.forEach { dir ->
            runCatching {
                Files.walk(dir).use { stream ->
                    stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
        roots.clear()
    }

    @Test
    @Timeout(300)
    fun `fresh environment deploys backs up restores and redeploys over real tcp`() {
        val root = Path.of("build", "test-data", "drill-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(root)
        roots.add(root)
        val dataPath = root.resolve("data")
        val backupRoot = root.resolve("backups")
        val identityKeyPath = root.resolve("identity-key.pem")
        Files.createDirectories(dataPath)
        Files.createDirectories(backupRoot)
        Files.writeString(identityKeyPath, IdentityCert.generateKeyPem())

        // ---- 1) 全新环境部署：空数据根 + 身份私钥，服务端自行迁移到最新版本 ----
        var port = ServerSocket(0).use { it.localPort }
        var config = OchRuntimeConfig.fromEnv { name -> serverEnv(name, dataPath, port, identityKeyPath) }
        var db = openDatabase(dataPath)
        ServerIdentityBootstrap.ensure(db, config.identityKeyPath)
        val latestVersion = MigrationRegistry.embedded().latestVersion
        db.schemaVersion() shouldBe latestVersion
        server = buildOpenchatServer(config, db).also { it.start(wait = false) }

        val metadata = getJson("${config.baseUrl}/api/server/v1/metadata")
        metadata.status shouldBe 200
        metadata.body shouldContain "server_version"
        metadata.body shouldContain "contract_version"

        // ---- 2) 业务数据：经开放注册路由建账号（口令 + 设备会话）----
        val username = "drill-human"
        val password = HUMAN_PASSWORD
        val registration = postJson(
            "${config.baseUrl}/api/app/v1/auth/registrations",
            """{"display_name":"演练原值","username":"$username","password":"$password",""" +
                """"device_id":"drill-device-1"}""",
            idempotencyKey = "drill-registration",
        )
        registration.status shouldBe 200
        val accountId = Json.parseToJsonElement(registration.body).jsonObject
            .get("data")!!.jsonObject.get("account_id")!!.jsonPrimitive.content
        accountId.isNotBlank() shouldBe true

        // ---- 3) 停服 → 加密全量备份（保护性副本口径与 CFG-54 / CFG-58 一致）----
        server!!.stop(1_000, 5_000)
        server = null
        db.close()

        db = openDatabase(dataPath)
        val backup = BackupService(db).createBackup(
            BackupOptions(
                outputDir = backupRoot,
                encryptionEnabled = true,
                passphrase = BACKUP_PASSPHRASE,
                keyEnvName = "TEST_BACKUP_KEY_ENV",
                appVersion = "0.1.0",
            ),
        )
        backup.manifest.schema_version shouldBe latestVersion
        backup.manifest.encryption.enabled shouldBe true
        backup.manifest.server_id.isNotBlank() shouldBe true

        // ---- 3b) 隐私 / 安全：备份包八类校验全过（含 privacy.no_secrets），
        //          数据根与包内均无 PEM 私钥明文（身份私钥在数据根之外，D-A-164）----
        val verification = BackupVerifier().verify(backup.packageDir, BACKUP_PASSPHRASE)
        verification.passed shouldBe true
        verification.failures shouldBe emptyList()
        Files.exists(identityKeyPath) shouldBe true
        Files.exists(dataPath.resolve("secrets")) shouldBe false
        containsPemPrivateKey(dataPath) shouldBe false
        containsPemPrivateKey(backup.packageDir) shouldBe false

        // ---- 4) 破坏性变更：把资料改脏（模拟误操作，恢复前状态可辨认）----
        mutateDisplayName(dataPath, "MUTATED-BY-DRILL")

        // ---- 5) 恢复：七步流程，保护副本 + 回滚保护 ----
        val restore = RestoreService(DataRoot.of(dataPath, resolvedFrom = "drill")).restore(
            RestoreOptions(
                packageDir = backup.packageDir,
                passphrase = BACKUP_PASSPHRASE,
                keyEnvName = "TEST_BACKUP_KEY_ENV",
                preRestoreCopies = 1,
                backupOutputDir = backupRoot,
                appVersion = "0.1.0",
                revokeDeviceSessions = true,
            ),
            current = db,
        )
        restore.passed shouldBe true
        restore.failures shouldBe emptyList()
        restore.protectionBackupDir shouldNotBe null
        // 规格 799：恢复后默认撤销活跃设备会话
        (restore.revokedDeviceSessions >= 1) shouldBe true

        // ---- 6) 恢复后验证：数据回到备份时刻、迁移版本不降级 ----
        db = openDatabase(dataPath)
        db.schemaVersion() shouldBe latestVersion
        displayNameOf(dataPath, accountId) shouldBe "演练原值"

        // ---- 7) 重新部署：同一数据根再次启动，用备份中的口令重新登录 ----
        port = ServerSocket(0).use { it.localPort }
        config = OchRuntimeConfig.fromEnv { name -> serverEnv(name, dataPath, port, identityKeyPath) }
        server = buildOpenchatServer(config, db).also { it.start(wait = false) }

        val health = getJson("${config.baseUrl}/api/server/v1/metadata")
        health.status shouldBe 200

        // 安全：未认证调用已登记读面必须 401（凭据校验真实生效，D-A-164）
        getJson("${config.baseUrl}/api/app/v1/relations").status shouldBe 401

        val login = postJson(
            "${config.baseUrl}/api/app/v1/auth/sessions",
            """{"username":"$username","password":"$password","device_id":"drill-device-2"}""",
            idempotencyKey = "drill-login",
        )
        login.status shouldBe 200
        val loginData = Json.parseToJsonElement(login.body).jsonObject["data"]!!.jsonObject
        loginData["account_id"]!!.jsonPrimitive.content shouldBe accountId
        loginData["access_token"]!!.jsonPrimitive.content.isNotBlank() shouldBe true
    }

    // ---------------- 数据根直读工具（演练核对用） ----------------

    private fun displayNameOf(dataPath: Path, accountId: String): String =
        SqliteDatabase.open(DataRoot.of(dataPath, resolvedFrom = "drill")).use { db ->
            db.connection.prepareStatement(
                "SELECT display_name FROM account_profile WHERE account_id = ?",
            ).use { statement ->
                statement.setString(1, accountId)
                statement.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    rs.getString(1)
                }
            }
        }

    /** 隐私判据：目录下任何文件都不得含 PEM 私钥明文（D-A-164）。 */
    private fun containsPemPrivateKey(dir: Path): Boolean {
        if (!Files.exists(dir)) return false
        Files.walk(dir).use { stream ->
            return stream.filter { Files.isRegularFile(it) }.anyMatch { file ->
                runCatching {
                    Files.readString(file, Charsets.ISO_8859_1).contains("PRIVATE KEY")
                }.getOrDefault(false)
            }
        }
    }

    private fun mutateDisplayName(dataPath: Path, value: String) {
        SqliteDatabase.open(DataRoot.of(dataPath, resolvedFrom = "drill")).use { db ->
            db.connection.prepareStatement("UPDATE account_profile SET display_name = ?").use { statement ->
                statement.setString(1, value)
                statement.executeUpdate()
            }
        }
    }

    // ---------------- 环境与 HTTP ----------------

    private fun serverEnv(name: String, dataPath: Path, port: Int, identityKeyPath: Path): String? =
        when (name) {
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
            "OCH_REG_SELF_METHOD" -> "invite_code"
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

    private data class Res(val status: Int, val body: String)

    private fun postJson(url: String, body: String, idempotencyKey: String): Res = send(
        HttpRequest.newBuilder(URI.create(url))
            .header("X-Openchat-Api-Version", "v1")
            .header("X-Openchat-Idempotency-Key", idempotencyKey)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8))
            .timeout(Duration.ofSeconds(30))
            .build(),
    )

    private fun getJson(url: String): Res = send(
        HttpRequest.newBuilder(URI.create(url))
            .header("X-Openchat-Api-Version", "v1")
            .GET()
            .timeout(Duration.ofSeconds(30))
            .build(),
    )

    private fun send(request: HttpRequest): Res {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
        return Res(response.statusCode(), response.body())
    }

    private companion object {
        const val HUMAN_PASSWORD = "drill-Passw0rd!"
        const val BACKUP_PASSPHRASE = "drill-backup-passphrase"
    }
}
