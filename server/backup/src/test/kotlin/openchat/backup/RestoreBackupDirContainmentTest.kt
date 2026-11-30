package openchat.backup

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * D-A-443：恢复流程必须在预检阶段拒绝位于数据根之内的备份输出目录（CFG-10 / 规格 10.16.5）。
 *
 * `BackupService` 与 `MigrationWizard` 都校验了输出目录在数据根之外，`RestoreService` 只校验了
 * 备份包目录。输出目录落在数据根内时，保护副本与 `openchat-restore-stage-*` 暂存目录会建在
 * 数据根内；失败路径的 `deleteTree` 因「根内且不在 tmp/」拒绝删除，解包出的明文库快照 /
 * 媒体块会残留数据根内。判据要求：拒绝发生在任何写入之前，根内零新增。
 */
class RestoreBackupDirContainmentTest {

    private val roots = mutableListOf<Path>()

    private fun base(): Path = Path.of("build", "test-data").toAbsolutePath()

    private fun newDir(label: String): Path {
        val dir = base().resolve("$label-${System.nanoTime()}")
        Files.createDirectories(dir)
        roots.add(dir)
        return dir
    }

    private fun newDataRoot(label: String): DataRoot =
        DataRoot.of(newDir("data-$label"), resolvedFrom = "test")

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

    // ---------- 夹具 ----------

    private fun stamp(): String =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(java.time.ZoneOffset.UTC).format(Instant.now())

    private fun openDb(root: DataRoot): SqliteDatabase {
        root.ensureStructure()
        val db = SqliteDatabase.open(root)
        val at = stamp()
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, ?, ?, 'active', ?, ?)",
        ).use { s ->
            s.setString(1, UuidV7.generate())
            s.setString(2, "pub")
            s.setString(3, "sha256:fp")
            s.setString(4, at)
            s.setString(5, at)
            s.executeUpdate()
        }
        return db
    }

    private fun backupOptions(outputDir: Path) = BackupOptions(
        outputDir = outputDir,
        encryptionEnabled = true,
        passphrase = "correct horse",
        keyEnvName = "TEST_BACKUP_KEY_ENV",
        chunkBytes = 8,
        appVersion = "0.1.0",
    )

    private fun restoreOptions(pkg: Path, outputDir: Path) = RestoreOptions(
        packageDir = pkg,
        passphrase = "correct horse",
        keyEnvName = "TEST_BACKUP_KEY_ENV",
        preRestoreCopies = 1,
        backupOutputDir = outputDir,
    )

    /** 造一份含媒体文件的合法备份包。 */
    private fun sourceBackup(): Path {
        val root = newDataRoot("source")
        val out = newDir("out-source")
        val db = openDb(root)
        return try {
            val media = root.mediaDir.resolve("originals").resolve("m1")
            Files.createDirectories(media.parent)
            Files.write(media, "restore-me-please".toByteArray())
            BackupService(db).createBackup(backupOptions(out)).packageDir
        } finally {
            db.close()
        }
    }

    private fun rootEntries(root: DataRoot): List<String> =
        Files.list(root.path).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    @Test
    fun `restore refuses when the backup output directory is inside the data root`() {
        val pkg = sourceBackup()
        val target = newDataRoot("target-inside-out")
        target.ensureStructure()
        val before = rootEntries(target)
        val outputInside = target.path.resolve("restore-out")

        val error = shouldThrow<RestoreException> {
            RestoreService(target).restore(restoreOptions(pkg, outputInside), current = null)
        }
        error.message shouldContain "数据根"
        error.message shouldContain "之外"
        error.rolledBack shouldBe false

        // 拒绝先于任何写入：输出目录未被创建，数据根条目集不变，无暂存目录、无库文件
        Files.exists(outputInside) shouldBe false
        rootEntries(target) shouldBe before
        Files.exists(target.dbFile) shouldBe false
    }

    @Test
    fun `restore refuses when the backup output directory equals the data root`() {
        val pkg = sourceBackup()
        val target = newDataRoot("target-equal-out")
        target.ensureStructure()
        val before = rootEntries(target)

        val error = shouldThrow<RestoreException> {
            RestoreService(target).restore(restoreOptions(pkg, target.path), current = null)
        }
        error.message shouldContain "之外"
        error.rolledBack shouldBe false

        rootEntries(target) shouldBe before
        Files.exists(target.dbFile) shouldBe false
    }

    @Test
    fun `restore still succeeds when the backup output directory is outside the data root`() {
        val pkg = sourceBackup()
        val target = newDataRoot("target-outside-ok")
        target.ensureStructure()

        val result = RestoreService(target).restore(restoreOptions(pkg, newDir("out-restore")), current = null)

        result.passed shouldBe true
        Files.exists(target.mediaDir.resolve("originals/m1")) shouldBe true
    }
}
