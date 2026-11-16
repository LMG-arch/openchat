package openchat.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.contracts.error.OchErrorCode
import openchat.persistence.DataRoot
import openchat.persistence.MigrationRegistry
import openchat.persistence.PersistenceException
import openchat.persistence.Platform
import openchat.persistence.SqliteDatabase
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * AC-23 集成矩阵：Windows / Linux / 容器三端**相同接口与迁移版本**，数据根目录默认路径可查、
 * 可自定义（规格 10.16.2 / 10.16.6；计划书 T-P7-01；P7 退出条件「三端同迁移版本」）。
 *
 * 判据形状（D-A-128，本任务零新增业务路由）：
 * 1. **同一构建产物**：三端部署物（容器镜像、systemd 单元、Windows 服务、compose）引用的
 *    jar 名是唯一一份 `openchat-server.jar`，且容器镜像内**不编译源码**——否则「三端相同
 *    接口」只能靠「三份各自构建恰好一致」来维持，属于不可验证的巧合；本用例以「部署物不得
 *    出现构建命令」把这一点变成机械判据。
 * 2. **同迁移版本**：迁移唯一来源是 classpath 的 `migrations/MANIFEST.txt`，三端数据根各自
 *    初始化后 schema 版本必须逐端等于注册表最新版本；升级路径（旧库 + 新程序）自动前进且
 *    版本单调、既有数据不丢，降级运行被拒绝（R30 / R81）。
 * 3. **数据根目录**：三端默认路径按 10.16.2 可算可查、固定子目录清单三端同一份、显式
 *    `OCH_DATA_DIR` 可自定义、相对路径拒绝、`secrets/` 与 `backups/` 不得出现在根目录内、
 *    备份输出目录在根目录之外。
 * 4. **健康检查不造接口**：容器健康检查只打已登记的 `GET /api/server/v1/metadata`，
 *    与 `openchatctl server health` 同一路由（白名单硬门禁）。
 *
 * Android 执行端缺席：B-002（无 Android SDK，用户裁决「推迟安装、保持跳过」），
 * 本用例只覆盖平台无关的迁移与数据根判据，执行侧缺席原因登记在 P7 门禁行。
 */
class DeploymentMatrixTest {

    // ---------------- 1) 同一 jar，三端都不重建 ----------------

    @Test
    fun `three deployment ends run one jar and never rebuild it`() {
        val serverBuild = readRepo("server/jvm/build.gradle.kts")
        serverBuild shouldContain "archiveFileName.set(\"openchat-server.jar\")"
        serverBuild shouldContain "attributes[\"Main-Class\"] = \"openchat.server.MainKt\""
        serverBuild shouldContain "runtimeClasspath.get()"

        // 三端部署物都按同一个固定文件名引用这份产物
        for (artifact in listOf(
            "Dockerfile",
            "deploy/linux/openchat.service",
            "deploy/windows/install-service.ps1",
        )) {
            readRepo(artifact) shouldContain "openchat-server.jar"
        }
        readRepo("Dockerfile") shouldContain "server/jvm/build/libs/openchat-server.jar"
        // 容器上下文必须放行该 jar，否则镜像里只能退化成「容器内自行构建」
        readRepo(".dockerignore") shouldContain "!server/jvm/build/libs/openchat-server.jar"

        // Dockerfile 的**指令行**（去注释）里不得出现任何构建命令：
        // 镜像只装发布侧产物，三端接口面与迁移版本因此由同一份 jar 决定。
        val instructions = readRepo("Dockerfile").lines()
            .filterNot { it.trimStart().startsWith("#") }
        instructions.any { it.contains("gradle", ignoreCase = true) } shouldBe false
        instructions.any { it.contains("kotlinc", ignoreCase = true) } shouldBe false

        // compose 与 systemd / Windows 服务引用同一份 jar 的安装位置语义
        val compose = readRepo("docker-compose.yml")
        compose shouldContain "dockerfile: Dockerfile"
        compose shouldContain "openchat/server:local"
        val unit = readRepo("deploy/linux/openchat.service")
        unit shouldContain "ExecStart=/usr/bin/java -jar /opt/openchat/openchat-server.jar"
        unit shouldContain "EnvironmentFile=/etc/openchat/openchat.env"
        // 数据根目录（CFG-64）与身份私钥目录（CFG-04）在 unit 里分离授权
        unit shouldContain "ReadWritePaths=/var/lib/openchat"
        unit shouldContain "ReadOnlyPaths=/etc/openchat"

        val installScript = readRepo("deploy/windows/install-service.ps1")
        installScript shouldContain "OCH_DATA_DIR"
        installScript shouldContain "New-Service"
        // 三端重启语义一致：只拉起异常退出，不掩盖配置错误
        unit shouldContain "Restart=on-failure"
        installScript shouldContain "sc.exe failure"
    }

    // ---------------- 2) 同迁移版本 + 升级单调 + 降级拒绝 ----------------

    @Test
    fun `same migration version on every end and upgrade stays monotonic`() {
        val registry = MigrationRegistry.embedded()
        val latest = registry.latestVersion
        // 迁移版本单调且从 1 连续（R30：不可变、可校验）
        registry.migrations.map { it.version } shouldBe (1..latest).toList()
        (latest >= 33) shouldBe true

        // 三端数据根各自初始化（Windows / Linux / 容器挂载各自一条路径），
        // 迁移来源是同一份 classpath 资源 → schema 版本必须逐端相同。
        val perEnd = listOf("windows-end", "linux-end", "container-end").map { end ->
            val dataRoot = DataRoot.of(newRoot(end), resolvedFrom = "test:$end")
            val db = SqliteDatabase.open(dataRoot)
            try {
                db.schemaVersion() shouldBe latest
                db.appliedMigrations().map { it.version } shouldBe (1..latest).toList()
                db.schemaVersion()
            } finally {
                db.close()
            }
        }
        perEnd.toSet() shouldBe setOf(latest)

        // 升级路径：旧库（只跑过 M001..M{n-1}）+ 新程序 → 自动前进到最新版本，原有数据不丢
        val upgradeRoot = DataRoot.of(newRoot("upgrade-in-place"), resolvedFrom = "test:upgrade")
        val oldRegistry = truncatedRegistry(keep = latest - 1)
        val oldDb = SqliteDatabase.open(upgradeRoot, oldRegistry)
        oldDb.schemaVersion() shouldBe latest - 1
        oldDb.connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE matrix_probe (id INTEGER PRIMARY KEY, note TEXT NOT NULL)")
            statement.executeUpdate("INSERT INTO matrix_probe (id, note) VALUES (1, 'pre-upgrade')")
        }
        oldDb.close()

        val upgraded = SqliteDatabase.open(upgradeRoot, registry)
        try {
            upgraded.schemaVersion() shouldBe latest
            upgraded.appliedMigrations().size shouldBe latest
            upgraded.connection.createStatement().use { statement ->
                statement.executeQuery("SELECT note FROM matrix_probe WHERE id = 1").use { rs ->
                    rs.next() shouldBe true
                    rs.getString(1) shouldBe "pre-upgrade"
                }
            }
        } finally {
            upgraded.close()
        }

        // 降级运行（库版本高于程序）必须拒绝启动，不允许带病服务（OCH-7002）
        val downgrade = shouldThrow<PersistenceException> { SqliteDatabase.open(upgradeRoot, oldRegistry) }
        downgrade.errorCode shouldBe OchErrorCode.OCH_7002
        downgrade.message!! shouldContain "禁止降级运行"
    }

    // ---------------- 3) 数据根目录：默认可查、可自定义、结构单一 ----------------

    @Test
    fun `data root default path is queryable and customisable on every platform`() {
        val base = newRoot("data-root-defaults")
        val localAppData = base.resolve("LocalAppData")
        val windows = DataRoot.fromEnvironment(
            env = mapOf("LOCALAPPDATA" to localAppData.toString()),
            platform = Platform.WINDOWS,
        )
        windows.path shouldBe localAppData.resolve("openchat").resolve("data")
        windows.resolvedFrom shouldContain "平台默认"

        val xdgHome = base.resolve("xdg")
        val linuxXdg = DataRoot.fromEnvironment(
            env = mapOf("XDG_DATA_HOME" to xdgHome.toString()),
            platform = Platform.LINUX,
        )
        linuxXdg.path shouldBe xdgHome.resolve("openchat").resolve("data")

        val home = base.resolve("home")
        val linuxHome = DataRoot.fromEnvironment(
            env = mapOf("HOME" to home.toString()),
            platform = Platform.LINUX,
        )
        linuxHome.path shouldBe home.resolve(".local").resolve("share").resolve("openchat").resolve("data")

        val androidBase = base.resolve("android-private")
        val android = DataRoot.fromEnvironment(
            env = emptyMap(),
            platform = Platform.ANDROID,
            androidPrivateBaseDir = androidBase,
        )
        android.path shouldBe androidBase.resolve("openchat").resolve("data")

        // 固定子目录清单三端同一份（10.16.3）：结构不同即三端数据无法互相搬迁
        windows.requiredSubdirs shouldBe linuxXdg.requiredSubdirs
        android.requiredSubdirs shouldBe windows.requiredSubdirs
        windows.requiredSubdirs.contains("db") shouldBe true
        windows.requiredSubdirs.contains("manifests") shouldBe true

        // 可自定义：显式绝对路径被接受，解析来源可查（部署日志据此打印实际路径）
        val custom = base.resolve("custom-data")
        val explicit = DataRoot.fromEnvironment(
            env = mapOf("OCH_DATA_DIR" to custom.toString()),
            platform = Platform.LINUX,
        )
        explicit.path shouldBe custom
        explicit.resolvedFrom shouldContain "OCH_DATA_DIR"

        // 相对路径拒绝并点名变量（CFG-64 三端一致）
        val relative = shouldThrow<PersistenceException> {
            DataRoot.of(Path.of("relative", "data"), resolvedFrom = "test")
        }
        relative.errorCode shouldBe OchErrorCode.OCH_1007
        relative.message!! shouldContain "OCH_DATA_DIR"
    }

    @Test
    fun `data root keeps subdirectories inside and rejects secrets and backups`() {
        val root = newRoot("data-root-structure")
        val dataRoot = DataRoot.of(root, resolvedFrom = "test")
        dataRoot.ensureStructure()
        for (subdir in dataRoot.requiredSubdirs) {
            Files.isDirectory(root.resolve(subdir)) shouldBe true
        }
        // 备份输出目录在根目录之外（CFG-10），根目录内不得出现 backups/ 与 secrets/
        dataRoot.isInsideRoot(root) shouldBe true
        dataRoot.backupDefaultDir shouldBe root.parent.resolve("openchat-backups")
        dataRoot.isInsideRoot(dataRoot.backupDefaultDir) shouldBe false

        for (forbidden in listOf("secrets", "backups")) {
            val candidate = root.resolve(forbidden)
            Files.createDirectories(candidate)
            val failure = shouldThrow<PersistenceException> { dataRoot.ensureStructure() }
            failure.errorCode shouldBe OchErrorCode.OCH_1007
            failure.message!! shouldContain forbidden
            Files.delete(candidate)
        }
    }

    // ---------------- 4) 健康检查复用已登记路由 ----------------

    @Test
    fun `health check reuses the single registered metadata route`() {
        val allowlist = readRepo("contracts/routes.allowlist.yaml")
        allowlist shouldContain "path: /api/server/v1/metadata"
        val entry = allowlist.substringAfter("path: /api/server/v1/metadata").substringBefore("- method:")
        entry shouldContain "auth: none"

        // 健康检查脚本只能出现这一条 /api 路径（新造诊断路由即白名单破门）
        val script = readRepo("deploy/container/healthcheck.sh")
        val apiPaths = Regex("/api/[A-Za-z0-9/_.-]*").findAll(script).map { it.value }.toSet()
        apiPaths shouldBe setOf("/api/server/v1/metadata")

        readRepo("Dockerfile") shouldContain "openchat-healthcheck.sh"
        readRepo("docker-compose.yml") shouldContain "openchat-healthcheck.sh"

        // CLI 健康检查与容器健康检查打同一条路由（FG-01 / CT-01）
        readRepo("tools/openchatctl/openchatctl/servercmd.py") shouldContain
            "METADATA_PATH = \"/api/server/v1/metadata\""
    }

    // ---------------- 辅助 ----------------

    private fun newRoot(label: String): Path {
        val dir = Path.of("build", "test-data", "ac23-$label-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        return dir
    }

    /** 只装载前 [keep] 条迁移的注册表，模拟「旧版本程序 + 已升级的库」。 */
    private fun truncatedRegistry(keep: Int): MigrationRegistry {
        val kept = mutableListOf<String>()
        var registered = 0
        for (line in readResource("/migrations/MANIFEST.txt").lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                kept.add(line)
                continue
            }
            if (registered == keep) break
            kept.add(line)
            registered++
        }
        return MigrationRegistry.fromManifestText(kept.joinToString("\n")) { fileName ->
            readResource("/migrations/$fileName")
        }
    }

    private fun readResource(path: String): String =
        MigrationRegistry::class.java.getResourceAsStream(path)!!.use {
            it.readBytes().toString(Charsets.UTF_8)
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

    private fun readRepo(relative: String): String = Files.readString(repoRoot().resolve(relative))
}
