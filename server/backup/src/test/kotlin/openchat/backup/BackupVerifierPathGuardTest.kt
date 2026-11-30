package openchat.backup

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlinx.serialization.encodeToString
import java.nio.file.Files
import java.nio.file.Path

/**
 * D-A-430：校验侧清单路径必须落在包目录之内。
 *
 * `BackupVerifier` 读取的 `database.path` / `media[].chunks[].path` 同样来自包内
 * `manifest.json`（外部不可信）。此前的 `resolve` 直接使用清单字符串：含 `..` 或
 * 绝对路径时，校验流程会把包外任意文件读进来做哈希 / 解密对比，属信息读取越界。
 * 这里验证越界项被判 failed check（不抛异常打死整批），且包外文件不被读入。
 */
class BackupVerifierPathGuardTest {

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

    private fun stamp(): String =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now())

    private fun newDb(root: DataRoot): SqliteDatabase {
        root.ensureStructure()
        val db = SqliteDatabase.open(root)
        seedIdentity(db)
        return db
    }

    private fun seedIdentity(db: SqliteDatabase) {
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
    }

    private fun options(output: Path) = BackupOptions(
        outputDir = output,
        encryptionEnabled = false,
        passphrase = null,
        chunkBytes = 8,
        appVersion = "0.1.0",
    )

    /** 构造一个真实合法包，返回包目录与清单。 */
    private fun validPackage(): Pair<Path, BackupManifest> {
        val root = DataRoot.of(newDir("data"), resolvedFrom = "test")
        root.ensureStructure()
        val manifest: BackupManifest
        val pkg: Path
        newDb(root).use { db ->
            Files.write(root.mediaDir.resolve("originals").resolve("a.bin"), ByteArray(16) { 1 })
            val result = BackupService(db).createBackup(options(newDir("out")))
            pkg = result.packageDir
            manifest = BackupService.readManifestOf(result.packageDir)
        }
        return pkg to manifest
    }

    private fun tamper(packageDir: Path, transform: (BackupManifest) -> BackupManifest) {
        val tampered = transform(BackupService.readManifestOf(packageDir))
        val json = BackupManifest.json.encodeToString(tampered)
        Files.write(packageDir.resolve(BackupService.MANIFEST_FILE_NAME), json.toByteArray())
    }

    @Test
    fun `valid package verifies clean`() {
        val (pkg, _) = validPackage()
        val result = BackupVerifier().verify(pkg)
        result.passed shouldBe true
    }

    @Test
    fun `database path escaping the package is a failed check and outside file is not read`() {
        val (pkg, manifest) = validPackage()
        val outside = newDir("outside")
        val outsideDb = outside.resolve("escaped.db")
        Files.write(outsideDb, ByteArray(64) { 9 })
        tamper(pkg) { it.copy(database = manifest.database.copy(path = "../outside/escaped.db")) }

        val result = BackupVerifier().verify(pkg)
        result.passed shouldBe false
        result.failures.any { it.name == "database" && it.detail.contains("越界") } shouldBe true
        // 包外文件保持原样，未被当作包内数据库读入
        Files.readAllBytes(outsideDb).all { it == 9.toByte() } shouldBe true
    }

    @Test
    fun `chunk path escaping the package is a failed check`() {
        val (pkg, manifest) = validPackage()
        val escaped = "../outside/chunk.bin"
        tamper(pkg) { m ->
            m.copy(media = m.media.map { entry ->
                entry.copy(chunks = entry.chunks.map { it.copy(path = escaped) })
            })
        }
        val result = BackupVerifier().verify(pkg)
        result.passed shouldBe false
        result.failures.any { it.detail.contains("越界") } shouldBe true
    }

    @Test
    fun `absolute database path is a failed check`() {
        val (pkg, manifest) = validPackage()
        tamper(pkg) { it.copy(database = manifest.database.copy(path = "/etc/passwd")) }
        val result = BackupVerifier().verify(pkg)
        result.passed shouldBe false
        result.failures.any { it.detail.contains("越界") } shouldBe true
    }

    /**
     * D-A-431：database 项被判越界后，快照核对不得再从同一个越界路径读取 / 打开数据库。
     * 这里放一个「存在的、合法的」包外 SQLite 库：修复前快照核对会把它打开并算出
     * `database.tables` passed，修复后必须在读取前就判 failed（detail 含「越界」且无 integrity 结果）。
     */
    @Test
    fun `existing outside database is never opened by snapshot checks`() {
        val (pkg, manifest) = validPackage()
        val outside = newDir("outside-db")
        val outsideDb = outside.resolve("escaped-valid.sqlite3")
        Files.copy(pkg.resolve(manifest.database.path), outsideDb)
        val before = Files.readAllBytes(outsideDb)
        tamper(pkg) { it.copy(database = manifest.database.copy(path = outsideDb.toAbsolutePath().toString())) }

        val result = BackupVerifier().verify(pkg)
        result.passed shouldBe false
        val tables = result.checks.first { it.name == "database.tables" }
        tables.passed shouldBe false
        tables.detail shouldContain "越界"
        tables.detail.contains("integrity_check ok") shouldBe false
        Files.readAllBytes(outsideDb).contentEquals(before) shouldBe true
    }

    /**
     * D-A-432：包内文件被替换成指向包外的符号链接时，词法路径仍在包内，但真实路径越界。
     * 校验必须在读取前拒绝，不得把包外文件读进哈希流程。
     */
    @Test
    fun `database symlink to outside file is a failed check`() {
        val (pkg, manifest) = validPackage()
        val outside = newDir("outside-db-link")
        val outsideFile = outside.resolve("secret.bin")
        Files.write(outsideFile, ByteArray(64) { 7 })
        val dbPath = pkg.resolve(manifest.database.path)
        Files.delete(dbPath)
        Files.createSymbolicLink(dbPath, outsideFile.toAbsolutePath())

        val result = BackupVerifier().verify(pkg)
        result.passed shouldBe false
        val database = result.checks.first { it.name == "database" }
        database.passed shouldBe false
        database.detail shouldContain "越界"
        val tables = result.checks.first { it.name == "database.tables" }
        tables.passed shouldBe false
        tables.detail shouldContain "越界"
    }

    @Test
    fun `media chunk symlink to outside file is a failed check`() {
        val (pkg, manifest) = validPackage()
        val outside = newDir("outside-chunk-link")
        val outsideFile = outside.resolve("secret-chunk.bin")
        Files.write(outsideFile, ByteArray(16) { 1 })
        val chunkPath = pkg.resolve(manifest.media.first().chunks.first().path)
        Files.delete(chunkPath)
        Files.createSymbolicLink(chunkPath, outsideFile.toAbsolutePath())

        val result = BackupVerifier().verify(pkg)
        result.passed shouldBe false
        result.failures.any { it.detail.contains("越界") } shouldBe true
    }

    @Test
    fun `fsProblem accepts regular package file and rejects symlink escaping the package`() {
        val (pkg, manifest) = validPackage()
        ManifestPathGuard.fsProblem(manifest.database.path, pkg) shouldBe null

        val outside = newDir("outside-fs")
        val outsideFile = outside.resolve("x.bin")
        Files.write(outsideFile, byteArrayOf(1, 2, 3))
        val link = pkg.resolve("link.bin")
        Files.createSymbolicLink(link, outsideFile.toAbsolutePath())
        (ManifestPathGuard.fsProblem("link.bin", pkg) != null) shouldBe true
    }
}
