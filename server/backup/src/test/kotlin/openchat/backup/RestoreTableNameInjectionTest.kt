package openchat.backup

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.encodeToString
import openchat.persistence.DataRoot
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

/**
 * D-A-425：清单表名不得直接拼进 SQL。
 *
 * `tables[].name` 来自包内 `manifest.json`，此前被原样用于
 * `SELECT COUNT(*) FROM <name>`。恶意清单可注入任意 SQL。这里验证预检阶段即拒绝
 * 非标识符表名，且恢复核对只接受目标库中真实存在的用户表（`sqlite_` 内部表不算）。
 */
class RestoreTableNameInjectionTest {

    private val roots = mutableListOf<Path>()
    private val zeroDigest = "0".repeat(64)

    private fun base(): Path = Path.of("build", "test-data").toAbsolutePath()

    private fun newDir(label: String): Path {
        val dir = base().resolve("$label-${System.nanoTime()}")
        Files.createDirectories(dir)
        roots.add(dir)
        return dir
    }

    @AfterEach
    fun cleanup() {
        for (dir in roots) deleteTree(dir)
        roots.clear()
    }

    private fun deleteTree(dir: Path) {
        val normalized = dir.toAbsolutePath().normalize()
        if (!normalized.startsWith(base()) || !Files.exists(normalized)) return
        Files.walk(normalized).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun manifest(tables: List<BackupTableCount>) = BackupManifest(
        backup_id = UuidV7.generate(),
        app_version = "0.1.0",
        schema_version = 0,
        server_id = UuidV7.generate(),
        created_at = "2026-11-30T00:00:00.000Z",
        encryption = BackupEncryption(enabled = false, risk_warning = "测试夹具未加密"),
        database = BackupFile(path = "db/openchat.db", bytes = 0, sha256 = zeroDigest, plain_bytes = 0),
        media = emptyList(),
        tables = tables,
    )

    private fun packageWith(manifest: BackupManifest): Path {
        val pkg = newDir("pkg")
        val json = BackupManifest.json.encodeToString(manifest)
        Files.write(pkg.resolve(BackupService.MANIFEST_FILE_NAME), json.toByteArray())
        return pkg
    }

    private fun rejectRestore(pkg: Path, out: Path): RestoreException {
        val root = DataRoot.of(newDir("data"), resolvedFrom = "test")
        root.ensureStructure()
        return shouldThrow<RestoreException> {
            RestoreService(root).restore(
                RestoreOptions(
                    packageDir = pkg,
                    passphrase = "correct horse",
                    keyEnvName = "TEST_BACKUP_KEY_ENV",
                    preRestoreCopies = 1,
                    backupOutputDir = out,
                ),
            )
        }
    }

    @Test
    fun `injected table name is rejected before any unpacking`() {
        val out = newDir("out")
        val pkg = packageWith(manifest(listOf(BackupTableCount("account; DROP TABLE account;--", 1))))
        val error = rejectRestore(pkg, out)
        error.message shouldContain "清单表名不安全"
        error.message shouldContain "tables[0].name"
        error.rolledBack shouldBe false
        Files.list(out).use { stream -> stream.count() shouldBe 0L }
    }

    @Test
    fun `safe table names pass the table guard and fail later on package verification`() {
        val out = newDir("out")
        val pkg = packageWith(manifest(listOf(BackupTableCount("account", 1))))
        val error = rejectRestore(pkg, out)
        error.message shouldNotContain "清单表名不安全"
        error.rolledBack shouldBe false
    }

    @Test
    fun `pure guard accepts identifiers and rejects anything else`() {
        ManifestTableGuard.problem("account") shouldBe null
        ManifestTableGuard.problem("_migration_v2") shouldBe null
        ManifestTableGuard.problem("account;--") shouldNotBe null
        ManifestTableGuard.problem("a b") shouldNotBe null
        ManifestTableGuard.problem("1account") shouldNotBe null
        ManifestTableGuard.problem("") shouldNotBe null
        ManifestTableGuard.problem("   ") shouldNotBe null
        ManifestTableGuard.problem("a".repeat(129)) shouldNotBe null
    }

    @Test
    fun `firstProblem names the offending manifest field`() {
        val problem = ManifestTableGuard.firstProblem(
            listOf(BackupTableCount("account", 1), BackupTableCount("bad name", 1)),
        )
        problem shouldNotBe null
        problem!! shouldContain "tables[1].name"
    }

    @Test
    fun `user tables exclude sqlite internal tables`() {
        val file = newDir("db").resolve("probe.db")
        DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE account (id TEXT PRIMARY KEY)")
            }
            val tables = ManifestTableGuard.userTables(connection)
            tables shouldContain "account"
            tables shouldNotContain "sqlite_master"
            tables shouldNotContain "sqlite_sequence"
        }
    }
}
