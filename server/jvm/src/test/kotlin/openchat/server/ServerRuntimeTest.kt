package openchat.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.contracts.error.OchErrorCode
import openchat.persistence.PersistenceException
import openchat.persistence.Platform
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 启动期数据根解析判据（CFG-64 / 规格 10.16.2；D-A-389）。
 *
 * 缺陷背景：`DataRoot.fromEnvironment()` 早已实现三端默认路径，但 `main()` 直接
 * `required("OCH_DATA_DIR")`，默认路径只有测试在用，按文档生成空值 env 的部署会启动失败。
 * 本用例把「默认解析 → 配置装配 → 启动入口接线」串成机械判据。
 */
class ServerRuntimeTest {

    private fun base(tag: String): Path =
        Path.of("build", "test-data", "server-runtime-$tag").toAbsolutePath().normalize()

    /** 除 `OCH_DATA_DIR` 外的完整必填集合（与 OchRuntimeConfigTest 同口径）。 */
    private fun fullEnvWithoutDataDir(): Map<String, String> = mapOf(
        "OCH_SERVER_BASE_URL" to "https://home.example.internal:8443",
        "OCH_SERVER_IDENTITY_KEY_PATH" to "D:/secrets/identity.pem",
        "OCH_PASSWORD_HASH_PARAMS" to "210000/16/256",
        "OCH_SESSION_EXPIRES_SECONDS" to "3600",
        "OCH_CREDENTIAL_MAX_PER_ACCOUNT" to "5",
        "OCH_MEDIA_MAX_FILE_BYTES" to "20971520",
        "OCH_MEDIA_MAX_VOICE_SECONDS" to "60",
        "OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT" to "536870912",
        "OCH_CONTENT_MAX_MOMENT_CHARS" to "2000",
        "OCH_CONTENT_MAX_MOMENT_IMAGES" to "9",
        "OCH_REG_SELF_ENABLED" to "false",
        "OCH_REG_DAILY_QUOTA_PER_SOURCE" to "5",
        "OCH_REG_RATE_LIMIT_PER_SOURCE" to "30/60",
        "OCH_LIMIT_RETRY_AFTER_SECONDS" to "5",
        "OCH_LIMIT_REQUESTS_PER_MINUTE" to "120",
        "OCH_AUDIT_SOURCE_TAG_ENABLED" to "true",
        "OCH_IDEMPOTENCY_RESULT_TTL_SECONDS" to "1800",
        "OCH_PAGINATION_DEFAULT_LIMIT" to "50",
        "OCH_PAGINATION_MAX_LIMIT" to "200",
        "OCH_MESSAGE_RECALL_WINDOW_SECONDS" to "120",
        "OCH_WEBHOOK_DELIVERY_TIMEOUT_MS" to "10000",
        "OCH_WS_HEARTBEAT_SECONDS" to "30",
        "OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS" to "86400",
        "OCH_EVENT_PULL_MAX_COUNT" to "200",
        "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT" to "8",
        "OCH_FEDERATION_DISABLED_NOTICE_ENABLED" to "true",
        "OCH_GROUP_MAX_MEMBERS" to "100",
        "OCH_GROUP_MAX_PER_ACCOUNT" to "50",
        "OCH_LOG_LEVEL" to "info",
        "OCH_API_REQUEST_TIMEOUT_MS" to "15000",
        "OCH_EVENT_RETENTION_DAYS" to "7",
        "OCH_EVENT_RETENTION_MAX_PER_ACCOUNT" to "10000",
        "OCH_LOG_PRIVACY_RETENTION_DAYS" to "30",
    )

    @Test
    fun `missing data dir resolves platform default and feeds config assembly`() {
        val home = base("home")
        val runtime = loadServerRuntime(
            env = fullEnvWithoutDataDir() + ("HOME" to home.toString()),
            platform = Platform.LINUX,
        )
        val expected = home.resolve(".local").resolve("share").resolve("openchat").resolve("data")
        runtime.dataRoot.path shouldBe expected
        runtime.dataRoot.resolvedFrom shouldContain "平台默认"
        Path.of(runtime.config.dataDir) shouldBe expected
    }

    @Test
    fun `blank data dir behaves like missing and explicit path wins`() {
        val home = base("blank-home")
        val xdg = base("blank-xdg")
        val blank = loadServerRuntime(
            env = fullEnvWithoutDataDir() + mapOf(
                "OCH_DATA_DIR" to "",
                "XDG_DATA_HOME" to xdg.toString(),
            ),
            platform = Platform.LINUX,
        )
        blank.dataRoot.path shouldBe xdg.resolve("openchat").resolve("data")
        blank.config.dataDir shouldBe blank.dataRoot.path.toString()

        val explicitPath = base("explicit")
        val explicit = loadServerRuntime(
            env = fullEnvWithoutDataDir() + mapOf(
                "OCH_DATA_DIR" to explicitPath.toString(),
                "HOME" to home.toString(),
            ),
            platform = Platform.LINUX,
        )
        explicit.dataRoot.path shouldBe explicitPath
        explicit.dataRoot.resolvedFrom shouldContain "OCH_DATA_DIR="
        explicit.config.dataDir shouldBe explicitPath.toString()
    }

    @Test
    fun `relative data dir is rejected naming the variable`() {
        val failure = shouldThrow<PersistenceException> {
            loadServerRuntime(
                env = fullEnvWithoutDataDir() + ("OCH_DATA_DIR" to "relative/data"),
                platform = Platform.LINUX,
            )
        }
        failure.errorCode shouldBe OchErrorCode.OCH_1007
        failure.message!! shouldContain "OCH_DATA_DIR"
    }

    @Test
    fun `missing data dir without derivable default fails naming CFG-64`() {
        val failure = shouldThrow<PersistenceException> {
            loadServerRuntime(env = fullEnvWithoutDataDir(), platform = Platform.LINUX)
        }
        failure.errorCode shouldBe OchErrorCode.OCH_1007
        failure.message!! shouldContain "OCH_DATA_DIR"
    }

    @Test
    fun `empty derived variables from generated env file are not rejected`() {
        // 部署文档推荐 `grep -h '^OCH_' config/*.example > openchat.env`，会带出两行空值；
        // EnvironmentFile 把空值设为环境变量，不能被当成「单独配置派生只读值」（D-A-389）。
        val env = fullEnvWithoutDataDir() + mapOf(
            "OCH_DATA_DIR" to base("derived-empty").toString(),
            "OCH_DB_SQLITE_PATH" to "",
            "OCH_MEDIA_DIR" to "  ",
        )
        val runtime = loadServerRuntime(env = env, platform = Platform.LINUX)
        runtime.dataRoot.path shouldBe base("derived-empty")

        val failure = shouldThrow<PersistenceException> {
            loadServerRuntime(
                env = env + ("OCH_MEDIA_DIR" to base("derived-nonempty").toString()),
                platform = Platform.LINUX,
            )
        }
        failure.message!! shouldContain "OCH_MEDIA_DIR"
    }

    @Test
    fun `main entry resolves the data root before config assembly`() {
        val main = Files.readString(repoRoot().resolve("server/jvm/src/main/kotlin/openchat/server/Main.kt"))
        main shouldContain "val runtime = loadServerRuntime()"
        main shouldContain "val dataRoot = runtime.dataRoot"
        // 旧写法（required + DataRoot.of）不得回潮：那会让平台默认路径重新失效。
        (main.contains("DataRoot.of(Path.of(config.dataDir)")) shouldBe false
        main shouldContain "resolved=\${dataRoot.resolvedFrom}"
    }

    /** 测试工作目录是 `server/jvm`，向上定位仓库根。 */
    private fun repoRoot(): Path {
        var current: Path? = Path.of("").toAbsolutePath()
        while (current != null) {
            if (Files.isRegularFile(current.resolve("settings.gradle.kts"))) return current
            current = current.parent
        }
        throw IllegalStateException("未找到仓库根（settings.gradle.kts）")
    }
}
