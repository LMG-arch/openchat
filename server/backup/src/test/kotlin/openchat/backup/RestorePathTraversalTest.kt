package openchat.backup

import io.kotest.assertions.throwables.shouldThrow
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

/**
 * D-A-424：恢复清单路径必须落在基准目录之内。
 *
 * 清单由包内 `manifest.json` 提供，是恢复侧唯一入口。此前的 `resolve` 直接使用清单
 * 字符串：`../` 或绝对路径会让读 / 写越出包目录、暂存目录与媒体目录。这里逐项验证
 * 预检阶段即拒绝，且**任何情况下都不会在包外产生文件、不会改动现有数据**。
 */
class RestorePathTraversalTest {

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

    private fun manifest(
        databasePath: String = "db/openchat.db",
        mediaPath: String = "originals/ok.bin",
        chunkPath: String = "media/chunk-0001.bin",
    ) = BackupManifest(
        backup_id = UuidV7.generate(),
        app_version = "0.1.0",
        schema_version = 0,
        server_id = UuidV7.generate(),
        created_at = "2026-11-30T00:00:00.000Z",
        encryption = BackupEncryption(enabled = false, risk_warning = "测试夹具未加密"),
        database = BackupFile(path = databasePath, bytes = 0, sha256 = zeroDigest, plain_bytes = 0),
        media = listOf(
            BackupMediaEntry(
                path = mediaPath,
                bytes = 0,
                sha256 = zeroDigest,
                chunks = listOf(BackupFile(path = chunkPath, bytes = 0, sha256 = zeroDigest, plain_bytes = 0)),
            ),
        ),
    )

    private fun packageWith(manifest: BackupManifest): Path {
        val pkg = newDir("pkg")
        val json = BackupManifest.json.encodeToString(manifest)
        Files.write(pkg.resolve(BackupService.MANIFEST_FILE_NAME), json.toByteArray())
        return pkg
    }

    /** 预检拒绝的恢复：数据根与备份输出目录各一，包目录与它们同级的独立目录。 */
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
    fun `media path escaping the target directory is rejected before unpacking`() {
        val out = newDir("out")
        val error = rejectRestore(packageWith(manifest(mediaPath = "../../escaped.bin")), out)
        error.message shouldContain "清单路径不安全"
        error.message shouldContain "media[0].path"
        error.rolledBack shouldBe false
        Files.exists(out.resolve("escaped.bin")) shouldBe false
    }

    @Test
    fun `database path escaping the package directory is rejected`() {
        val error = rejectRestore(packageWith(manifest(databasePath = "../openchat.db")), newDir("out"))
        error.message shouldContain "清单路径不安全"
        error.message shouldContain "database.path"
        error.rolledBack shouldBe false
    }

    @Test
    fun `chunk path escaping the package directory is rejected`() {
        val error = rejectRestore(packageWith(manifest(chunkPath = "../../chunk.bin")), newDir("out"))
        error.message shouldContain "清单路径不安全"
        error.message shouldContain "chunks[0].path"
        error.rolledBack shouldBe false
    }

    @Test
    fun `absolute chunk path is rejected`() {
        val error = rejectRestore(packageWith(manifest(chunkPath = "/etc/passwd")), newDir("out"))
        error.message shouldContain "清单路径不安全"
        error.rolledBack shouldBe false
    }

    @Test
    fun `safe relative paths pass the guard and fail later on missing files`() {
        val out = newDir("out")
        val error = rejectRestore(packageWith(manifest()), out)
        error.message shouldNotContain "清单路径不安全"
        error.message shouldContain "校验"
        error.rolledBack shouldBe false
    }

    @Test
    fun `pure guard accepts contained paths and rejects escapes`() {
        val boundary = base().resolve("boundary")
        Files.createDirectories(boundary)
        ManifestPathGuard.problem("originals/a.bin", boundary) shouldBe null
        ManifestPathGuard.problem("media/2026/11/a.bin", boundary) shouldBe null
        ManifestPathGuard.problem("a/../../b", boundary) shouldNotBe null
        ManifestPathGuard.problem("..", boundary) shouldNotBe null
        ManifestPathGuard.problem("", boundary) shouldNotBe null
        ManifestPathGuard.problem("/etc/passwd", boundary) shouldNotBe null
    }
}
