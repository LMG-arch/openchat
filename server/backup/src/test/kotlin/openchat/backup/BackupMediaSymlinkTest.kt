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
 * D-A-434：备份收集媒体时不得跟随数据根内的符号链接。
 *
 * `mediaSources()` 用 `Files.isDirectory` / `Files.walk` / `Files.isRegularFile` 收集
 * `media/originals/`，这些 API 默认跟随符号链接；`chunkMedia` 随后 `Files.newInputStream`
 * 读取。若条目（或 originals 目录本身）是指向数据根之外的符号链接，备份包会把数据根外
 * 文件内容读入，违反「备份包只含本实例媒体」的不变式。实现须 fail-closed 中止备份，
 * 不读取外部文件、不产出含外部内容的块；正常普通文件语义不变。
 */
class BackupMediaSymlinkTest {

    private val roots = mutableListOf<Path>()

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

    /** 输出目录下是否存在内容含 [needle] 的文件（仅用于证明外部内容未进入备份包）。 */
    private fun outputContains(outputDir: Path, needle: ByteArray): Boolean {
        if (!Files.exists(outputDir)) return false
        Files.walk(outputDir).use { stream ->
            for (file in stream.toList()) {
                if (!Files.isRegularFile(file)) continue
                val bytes = Files.readAllBytes(file)
                if (bytes.size >= needle.size && (0..bytes.size - needle.size).any { start ->
                        needle.indices.all { bytes[start + it] == needle[it] }
                    }
                ) {
                    return true
                }
            }
        }
        return false
    }

    @Test
    fun `backup refuses when a media file is a symlink outside the data root`() {
        val source = newDir("src-file-link")
        val root = DataRoot.of(source, resolvedFrom = "test")
        val outside = newDir("outside-media")
        val marker = "OUTSIDE-MARKER-CONTENT".toByteArray()
        val external = outside.resolve("secret.bin")
        Files.write(external, marker)
        val originals = root.mediaDir.resolve("originals")
        Files.createDirectories(originals)
        Files.createSymbolicLink(originals.resolve("m1"), external)
        val out = newDir("out")
        val db = openDb(root)
        try {
            val error = shouldThrow<BackupException> {
                BackupService(db).createBackup(backupOptions(out))
            }
            error.code shouldBe "OCH-7001"
            error.message shouldContain "符号链接"
            // 外部文件字节不变
            Files.readAllBytes(external).contentEquals(marker) shouldBe true
            // 备份输出里没有任何含外部内容的数据块或元数据
            outputContains(out, "OUTSIDE-MARKER-CONTENT".toByteArray()) shouldBe false
        } finally {
            db.close()
        }
    }

    @Test
    fun `backup refuses when the originals directory itself is a symlink outside the data root`() {
        val source = newDir("src-dir-link")
        val root = DataRoot.of(source, resolvedFrom = "test")
        val outside = newDir("outside-originals")
        val marker = "OUTSIDE-DIR-MARKER".toByteArray()
        Files.write(outside.resolve("m1"), marker)
        val originals = root.mediaDir.resolve("originals")
        Files.createDirectories(originals)
        Files.delete(originals)
        Files.createSymbolicLink(originals, outside)
        val out = newDir("out")
        val db = openDb(root)
        try {
            val error = shouldThrow<BackupException> {
                BackupService(db).createBackup(backupOptions(out))
            }
            error.code shouldBe "OCH-7001"
            error.message shouldContain "符号链接"
            Files.readAllBytes(outside.resolve("m1")).contentEquals(marker) shouldBe true
            outputContains(out, marker) shouldBe false
        } finally {
            db.close()
        }
    }

    @Test
    fun `backup still succeeds and includes a normal media file`() {
        val source = newDir("src-ok")
        val root = DataRoot.of(source, resolvedFrom = "test")
        val media = root.mediaDir.resolve("originals").resolve("m1")
        Files.createDirectories(media.parent)
        Files.write(media, "normal-media".toByteArray())
        val out = newDir("out")
        val db = openDb(root)
        try {
            val result = BackupService(db).createBackup(backupOptions(out))
            val manifest = Files.readString(result.packageDir.resolve("manifest.json"))
            manifest shouldContain "originals/m1"
        } finally {
            db.close()
        }
    }
}
