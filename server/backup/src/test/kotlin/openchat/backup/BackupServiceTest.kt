package openchat.backup

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
 * T-P7-06（规格 10.11「备份格式与安全」行 790—806；AC-28 的备份侧判据）：
 *
 * 逐条对应规格要求，每条都是可机械验证的产物断言，不是「跑过一次」：
 * 1. 清单字段齐全（801：格式版本、应用版本、迁移版本、服务器 ID、时间、数据与媒体校验值）；
 * 2. 一致性快照（790：不得简单复制 SQLite 文件）；
 * 3. 媒体分块 + 断点续传 + 完整性（803）；
 * 4. 加密默认开启、可显式关闭（CFG-54），关闭时风险警告 + 强审计 + 清单标注三处齐全（804）；
 * 5. 未加密包不得含隐私文件（10.16.5 / AC-28）；
 * 6. 输出目录必须在数据根目录之外（CFG-10）。
 */
class BackupServiceTest {

    private val roots = mutableListOf<Path>()

    private fun newDataRoot(label: String): DataRoot {
        val dir = base().resolve("data-$label-${System.nanoTime()}")
        Files.createDirectories(dir)
        roots.add(dir)
        return DataRoot.of(dir, resolvedFrom = "test")
    }

    private fun newOutputDir(label: String): Path {
        val dir = base().resolve("out-$label-${System.nanoTime()}")
        Files.createDirectories(dir)
        roots.add(dir)
        return dir
    }

    private fun base(): Path = Path.of("build", "test-data").toAbsolutePath()

    @AfterEach
    fun cleanup() {
        for (dir in roots) deleteTree(dir)
        roots.clear()
    }

    /** 只删 `build/test-data` 之下的目录（构建输出，不进 Git）。 */
    private fun deleteTree(dir: Path) {
        val normalized = dir.toAbsolutePath().normalize()
        if (!normalized.startsWith(base())) return
        if (!Files.exists(normalized)) return
        Files.walk(normalized).use { stream ->
            stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun openDb(root: DataRoot): SqliteDatabase {
        root.ensureStructure()
        val db = SqliteDatabase.open(root)
        seedIdentity(db)
        return db
    }

    private fun seedIdentity(db: SqliteDatabase) {
        val now = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(java.time.ZoneOffset.UTC).format(Instant.now())
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, ?, ?, 'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, UuidV7.generate())
            statement.setString(2, "test-public-key")
            statement.setString(3, "sha256:test-fingerprint")
            statement.setString(4, now)
            statement.setString(5, now)
            statement.executeUpdate()
        }
    }

    private fun writeMedia(root: DataRoot, name: String, bytes: ByteArray) {
        val target = root.mediaDir.resolve("originals").resolve(name)
        Files.createDirectories(target.parent)
        Files.write(target, bytes)
    }

    private fun options(outputDir: Path, encryption: Boolean = true, passphrase: String? = "correct horse") =
        BackupOptions(
            outputDir = outputDir,
            encryptionEnabled = encryption,
            passphrase = passphrase,
            keyEnvName = if (encryption) "OCH_BACKUP_PASSPHRASE" else null,
            chunkBytes = 8,
            appVersion = "0.1.0",
        )

    // ---------- 1) 清单字段齐全（规格 801） ----------

    @Test
    fun `manifest carries every field required by spec 801`() {
        val root = newDataRoot("manifest")
        val output = newOutputDir("manifest")
        openDb(root).use { db ->
            writeMedia(root, "m1", "0123456789ABCDEF".toByteArray())

            val result = BackupService(db).createBackup(options(output))
            val manifest = result.manifest

            manifest.format_version shouldBe BackupManifest.FORMAT_VERSION
            manifest.app_version shouldBe "0.1.0"
            // 迁移版本随每次新增迁移前进，断言「与实际运行库一致」而不是硬编码字面量，
            // 杜绝同类基线漂移（D-A-210 / D-A-211 连续两轮都被同一处硬编码绊到）
            manifest.schema_version shouldBe db.schemaVersion()
            manifest.server_id.isNotEmpty() shouldBe true
            UuidV7.isValid(manifest.backup_id) shouldBe true
            manifest.created_at.matches(Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z""")) shouldBe true

            // 数据校验值：数据库条目带明文摘要与长度
            manifest.database.sha256.length shouldBe 64
            // 落盘字节数是密文长度（IV + 密文 + GCM 标签），明文长度单独登记
            manifest.database.encrypted shouldBe true
            (manifest.database.bytes > manifest.database.plain_bytes) shouldBe true
            // 媒体校验值：整文件摘要 + 逐块摘要
            manifest.media.size shouldBe 1
            val media = manifest.media.single()
            media.path shouldBe "originals/m1"
            media.bytes shouldBe 16L
            media.sha256.length shouldBe 64
            media.chunks.size shouldBe 2
            media.chunks.all { it.sha256.length == 64 } shouldBe true
            media.chunks.map { it.plain_bytes } shouldBe listOf(8L, 8L)
            // 清单文件本身落盘且可读回（恢复侧唯一入口）
            BackupService.readManifestOf(result.packageDir).backup_id shouldBe manifest.backup_id
        }
    }

    /** 加密包的 `bytes`（落盘密文长度）必须大于明文——证明它不是「标注加密但其实没加密」。 */
    @Test
    fun `encrypted package stores ciphertext longer than plaintext and no plaintext at rest`() {
        val root = newDataRoot("cipher")
        val output = newOutputDir("cipher")
        openDb(root).use { db ->
            val plain = "SECRET-MEDIA-CONTENT-XYZ".toByteArray()
            writeMedia(root, "m1", plain)

            val result = BackupService(db).createBackup(options(output))
            val entry = result.manifest.media.single()
            // 24 字节 / 8 字节块 → 3 块；逐块断言密文形态（不假设单块，规格 803 本来就是分块）
            entry.chunks.size shouldBe 3
            entry.chunks.forEach { chunk ->
                chunk.encrypted shouldBe true
                chunk.bytes shouldBe chunk.plain_bytes + BackupCrypto.IV_BYTES + 16 // IV + GCM 标签
                Files.readAllBytes(result.packageDir.resolve(chunk.path)).toString(Charsets.ISO_8859_1)
                    .contains("SECRET-MEDIA-CONTENT") shouldBe false
            }
            // 数据库快照同样不得留明文 SQLite 头
            val dbEntry = result.manifest.database
            dbEntry.encrypted shouldBe true
            val head = Files.readAllBytes(result.packageDir.resolve(dbEntry.path)).copyOfRange(0, 16)
            String(head, Charsets.ISO_8859_1) shouldNotBe "SQLite format 3"
        }
    }

    // ---------- 2) 一致性快照 ----------

    /**
     * 规格 790：不得简单复制 SQLite 文件。判据：快照是独立的合法库（integrity_check ok、
     * 迁移版本与源库一致、含全部已写入行），并且在源库继续写入后**不随之改变**。
     */
    @Test
    fun `database is a consistent snapshot that does not follow later writes`() {
        val root = newDataRoot("snapshot")
        val output = newOutputDir("snapshot")
        openDb(root).use { db ->
            insertTheme(db, "t1")
            val result = BackupService(db).createBackup(options(output))
            val snapshotPath = result.packageDir.resolve(result.manifest.database.path)
            val before = BackupCrypto.sha256(Files.readAllBytes(snapshotPath))

            insertTheme(db, "t2")
            BackupCrypto.sha256(Files.readAllBytes(snapshotPath)) shouldBe before

            val verified = BackupVerifier().verify(result.packageDir, "correct horse")
            verified.passed shouldBe true
            val tablesCheck = verified.checks.first { it.name == "database.tables" }
            tablesCheck.passed shouldBe true
            tablesCheck.detail shouldContain "integrity_check ok"
        }
    }

    private fun insertTheme(db: SqliteDatabase, name: String) {
        db.transaction { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "INSERT INTO theme_definition (theme_id, theme_version, design_tokens, " +
                        "resource_manifest, compat_range, status, created_at, updated_at, source) VALUES " +
                        "('${UuidV7.generate()}', 1, '{\"name\":\"$name\"}', '{}', '0.1.x', 'active', " +
                        "'2026-11-16T00:00:00.000Z', '2026-11-16T00:00:00.000Z', 'admin')",
                )
            }
        }
    }

    // ---------- 3) 分块与断点续传 ----------

    @Test
    fun `media is chunked and a resumed run reuses already valid chunks`() {
        val root = newDataRoot("resume")
        val output = newOutputDir("resume")
        openDb(root).use { db ->
            writeMedia(root, "big", ByteArray(40) { (it % 251).toByte() })

            val first = BackupService(db).createBackup(options(output))
            first.manifest.media.single().chunks.size shouldBe 5 // 40 字节 / 8 字节块
            first.mediaChunksWritten shouldBe 5
            first.mediaChunksSkipped shouldBe 0

            // 用同一个包目录再跑一次：全部块明文摘要一致 → 全部复用（规格 803 断点续传）
            val resumed = BackupService(db).createBackup(
                options(output).copy(resumePackage = first.packageDir),
            )
            resumed.mediaChunksSkipped shouldBe 5
            resumed.mediaChunksWritten shouldBe 0
            resumed.manifest.media.single().sha256 shouldBe first.manifest.media.single().sha256

            // 篡改一块后重跑：该块被解不开 → 重写，其余仍复用
            val chunkPath = resumed.packageDir.resolve(resumed.manifest.media.single().chunks[2].path)
            Files.write(chunkPath, ByteArray(Files.readAllBytes(chunkPath).size) { 0x7f })
            val repaired = BackupService(db).createBackup(
                options(output).copy(resumePackage = first.packageDir),
            )
            repaired.mediaChunksWritten shouldBe 1
            repaired.mediaChunksSkipped shouldBe 4
            BackupVerifier().verify(repaired.packageDir, "correct horse").passed shouldBe true
        }
    }

    // ---------- 4) 未加密：警告 + 强审计 + 清单标注 ----------

    @Test
    fun `unencrypted backup emits risk warning strong audit and manifest annotation`() {
        val root = newDataRoot("plain")
        val output = newOutputDir("plain")
        openDb(root).use { db ->
            writeMedia(root, "m1", "plain-media".toByteArray())

            val result = BackupService(db).createBackup(options(output, encryption = false))

            // (a) 返回值与清单 warnings 都有风险警告（显著风险警告）
            result.warnings.size shouldBe 1
            result.warnings.single() shouldContain "未加密"
            result.manifest.warnings shouldBe result.warnings
            // (b) 清单明确标注未加密（CFG-54）
            result.manifest.encryption.enabled shouldBe false
            result.manifest.encryption.risk_warning shouldContain "未加密"
            result.manifest.encryption.algorithm shouldBe null
            result.manifest.encryption.salt_base64 shouldBe null
            // (c) 强审计事件：包内与数据根各一条
            val packageAudit = Files.readString(result.packageDir.resolve("audit/backup-audit.jsonl"))
            packageAudit shouldContain "backup.unencrypted"
            packageAudit shouldContain "\"severity\":\"high\""
            val rootAudit = Files.readString(root.path.resolve("audit/backup-audit.jsonl"))
            rootAudit shouldBe packageAudit
            // (d) 未加密包确实未加密（文件内容可直接读）
            result.manifest.media.single().chunks.forEach { it.encrypted shouldBe false }
            BackupVerifier().verify(result.packageDir).passed shouldBe true
        }
    }

    /** 加密开启但缺口令必须失败，禁止静默降级成不加密（规格 804）。 */
    @Test
    fun `encryption enabled without passphrase fails instead of degrading`() {
        val error = shouldThrow<IllegalArgumentException> {
            BackupOptions(
                outputDir = Path.of("build", "unused"),
                encryptionEnabled = true,
                passphrase = null,
                keyEnvName = "OCH_BACKUP_PASSPHRASE",
            )
        }
        error.message shouldContain "禁止降级为不加密"
    }

    // ---------- 5) 未加密包不得含隐私文件（AC-28） ----------

    @Test
    fun `backup package never contains secrets or private keys`() {
        val root = newDataRoot("privacy")
        val output = newOutputDir("privacy")
        openDb(root).use { db ->
            // 数据根本身禁止 secrets/ 存在（10.16.1），备份包更不得凭空产生
            val result = BackupService(db).createBackup(options(output, encryption = false))
            val names = mutableListOf<String>()
            Files.walk(result.packageDir).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .forEach { names.add(result.packageDir.relativize(it).toString().replace('\\', '/')) }
            }
            names.none { it.contains("secret") } shouldBe true
            names.none { it.endsWith(".pem") || it.endsWith(".key") || it.endsWith(".p12") } shouldBe true
            // 配置快照只记录变量名：敏感变量 value 为 null
            result.manifest.config.filter { it.sensitive }.forEach { it.value shouldBe null }
        }
    }

    /** 数据根内出现 secrets/ 时不得启动（既有约束），备份包也因此不可能把它带出去。 */
    @Test
    fun `data root refuses secrets directory so backups cannot capture it`() {
        val root = newDataRoot("secrets")
        Files.createDirectories(root.path.resolve("secrets"))
        shouldThrow<Exception> { root.ensureStructure() }
    }

    // ---------- 6) 输出目录边界（CFG-10） ----------

    @Test
    fun `output directory inside data root is rejected`() {
        val root = newDataRoot("inside")
        openDb(root).use { db ->
            val error = shouldThrow<BackupException> {
                BackupService(db).createBackup(options(root.path.resolve("inside-out")))
            }
            error.code shouldBe "OCH-7001"
            error.message shouldContain "CFG-10"
            error.message shouldContain "OCH_DATA_DIR"
            Files.exists(root.path.resolve("inside-out")) shouldBe false
        }
    }

    // ---------- 7) 范围取证（规格 790—795） ----------

    @Test
    fun `scope evidence maps every spec clause to tables and row counts`() {
        val root = newDataRoot("scope")
        val output = newOutputDir("scope")
        openDb(root).use { db ->
            val manifest = BackupService(db).createBackup(options(output)).manifest
            manifest.scope.size shouldBe 6
            manifest.scope.map { it.clause } shouldContain "10.11-范围-1"
            manifest.scope.map { it.clause } shouldContain "10.11-范围-6"
            // 每条条款都必须落到真实存在的表（空表也如实登记，不虚报）
            manifest.scope.forEach { entry ->
                entry.tables.isNotEmpty() shouldBe true
                entry.tables.forEach { table ->
                    manifest.tables.map { it.name } shouldContain table
                }
            }
            // server_identity 必有 1 行（本测试显式 seed 过）
            manifest.tables.first { it.name == "server_identity" }.rows shouldBe 1L
            // 排除项必须写明理由（规格 796）
            manifest.excluded.map { it.item }.any { it.contains("thumbs") } shouldBe true
            manifest.excluded.all { it.reason.isNotBlank() } shouldBe true
            // D-A-207：账号绑定类数据（含推送令牌）必须落在某一条取证条款下，不得漏格
            manifest.scope.flatMap { it.tables } shouldContain "push_token"
            // 推送令牌随快照保存但恢复默认撤销，必须像设备会话一样登记在排除说明里
            manifest.excluded.map { it.item }.any { it.contains("push_token") } shouldBe true

            // D-A-209 封闭守卫：**库里每一张业务表都必须在某一条取证条款下**，一表都不许漏格。
            // 判据直接读运行库的 sqlite_master，不硬编码表清单——未来新增迁移表若忘记登记，
            // 这条断言立刻红，不再靠人肉逐表对账（D-A-207 / D-A-209 两次漏格都是这么漏的）。
            val bookkeeping = setOf("schema_migrations", "sqlite_sequence")
            val liveTables = mutableSetOf<String>()
            db.connection.createStatement().use { statement ->
                statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rs ->
                    while (rs.next()) {
                        val name = rs.getString(1)
                        if (!name.startsWith("sqlite_") && name !in bookkeeping) liveTables.add(name)
                    }
                }
            }
            val covered = manifest.scope.flatMap { it.tables }.toSet()
            liveTables.isNotEmpty() shouldBe true
            (liveTables - covered) shouldBe emptySet()
            // 设备会话与推送令牌都是「账号绑定的设备侧凭证」，必须在取证条款内声明已备份
            covered shouldContain "device_session"
            covered shouldContain "push_token"
        }
    }

    // ---------- 8) 备份历史落库（M002） ----------

    @Test
    fun `backup history row is recorded in backup_manifest`() {
        val root = newDataRoot("history")
        val output = newOutputDir("history")
        openDb(root).use { db ->
            val result = BackupService(db).createBackup(options(output))
            val row = db.connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT backup_id, format_version, server_id, migration_version, source, " +
                        "length(scope), length(checksums), length(encryption_info) FROM backup_manifest",
                ).use { rs ->
                    rs.next()
                    listOf(
                        rs.getString(1), rs.getInt(2).toString(), rs.getString(3),
                        rs.getInt(4).toString(), rs.getString(5),
                    )
                }
            }
            row[0] shouldBe result.manifest.backup_id
            row[1] shouldBe BackupManifest.FORMAT_VERSION.toString()
            row[2] shouldBe result.manifest.server_id
            // 清单行的迁移版本必须等于**当前库的实际 schema 版本**（不硬编码常量，
            // 避免每加一条迁移就要手改这处判据——D-A-209 同型基线漂移）
            row[3] shouldBe db.schemaVersion().toString()
            row[4] shouldBe "admin"
        }
    }

    // ---------- 9) 校验器能识别损坏 ----------

    @Test
    fun `verifier detects corrupted chunk and wrong passphrase`() {
        val root = newDataRoot("corrupt")
        val output = newOutputDir("corrupt")
        openDb(root).use { db ->
            writeMedia(root, "m1", ByteArray(16) { it.toByte() })
            val result = BackupService(db).createBackup(options(output))

            // 口令错误：必须失败，不得「跳过校验算通过」
            val wrong = BackupVerifier().verify(result.packageDir, "wrong passphrase")
            wrong.passed shouldBe false
            wrong.failures.map { it.name }.any { it.startsWith("database") } shouldBe true

            // 缺口令：显式失败
            BackupVerifier().verify(result.packageDir).passed shouldBe false

            // 篡改一个字节：GCM 认证失败被识别（16 字节 / 8 字节块 → 2 块，逐块篡改）
            result.manifest.media.single().chunks.forEach { chunkEntry ->
                val chunk = result.packageDir.resolve(chunkEntry.path)
                val bytes = Files.readAllBytes(chunk)
                bytes[bytes.size - 1] = (bytes[bytes.size - 1] + 1).toByte()
                Files.write(chunk, bytes)
            }
            val tampered = BackupVerifier().verify(result.packageDir, "correct horse")
            tampered.passed shouldBe false
        }
    }
}
