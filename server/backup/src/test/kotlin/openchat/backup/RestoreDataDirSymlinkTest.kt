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
 * D-A-433：恢复流程不得跟随数据根内的目录符号链接。
 *
 * `moveCurrentAside` / `installStaged` 用 `Files.isDirectory` + `Files.list` + `Files.move`
 * 处理 `db/` 与 `media/originals/`，这些 API 默认跟随符号链接。数据根内目录被替换成指向
 * 数据根外的符号链接时，恢复会把外部真实文件移入回滚目录（成功后删除），并把新文件写进
 * 外部目录。预检必须 fail-closed，外部文件逐字节不变、零新增。
 */
class RestoreDataDirSymlinkTest {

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

    /** 把数据根内目录替换为指向 [outside] 的符号链接（原目录须为空）。 */
    private fun replaceWithSymlink(path: Path, outside: Path) {
        if (Files.exists(path)) Files.delete(path)
        Files.createSymbolicLink(path, outside)
        Files.isSymbolicLink(path) shouldBe true
    }

    @Test
    fun `restore refuses when media originals is a symlink outside the data root`() {
        val pkg = sourceBackup()
        val target = newDataRoot("target-media-link")
        target.ensureStructure()
        val outside = newDir("outside-media")
        val keep = outside.resolve("keep.txt")
        Files.write(keep, "outside-keep".toByteArray())
        replaceWithSymlink(target.mediaDir.resolve("originals"), outside)

        val error = shouldThrow<RestoreException> {
            RestoreService(target).restore(restoreOptions(pkg, newDir("out-restore")), current = null)
        }
        error.message shouldContain "符号链接"
        error.message shouldContain "数据根"
        error.rolledBack shouldBe false

        // 数据根外文件仍在原处、字节不变、没有新文件被写进来
        Files.exists(keep) shouldBe true
        Files.readAllBytes(keep).contentEquals("outside-keep".toByteArray()) shouldBe true
        Files.list(outside).use { s -> s.map { it.fileName.toString() }.toList() } shouldBe listOf("keep.txt")
        // 目标数据根未被写入数据库
        Files.exists(target.dbFile) shouldBe false
    }

    @Test
    fun `restore refuses when the db directory is a symlink outside the data root`() {
        val pkg = sourceBackup()
        val target = newDataRoot("target-db-link")
        target.ensureStructure()
        val outside = newDir("outside-db")
        val keep = outside.resolve("keep.txt")
        Files.write(keep, "outside-db-keep".toByteArray())
        replaceWithSymlink(target.dbDir, outside)

        val error = shouldThrow<RestoreException> {
            RestoreService(target).restore(restoreOptions(pkg, newDir("out-restore")), current = null)
        }
        error.message shouldContain "符号链接"
        error.rolledBack shouldBe false

        Files.readAllBytes(keep).contentEquals("outside-db-keep".toByteArray()) shouldBe true
        Files.list(outside).use { s -> s.map { it.fileName.toString() }.toList() } shouldBe listOf("keep.txt")
    }

    @Test
    fun `restore still succeeds on a normal data root`() {
        val pkg = sourceBackup()
        val target = newDataRoot("target-ok")
        target.ensureStructure()

        val result = RestoreService(target).restore(restoreOptions(pkg, newDir("out-restore")), current = null)

        result.passed shouldBe true
        Files.exists(target.mediaDir.resolve("originals/m1")) shouldBe true
    }
}
