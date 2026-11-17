package openchat.backup

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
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
 * T-P7-07（规格 10.11「恢复与迁移」808—815；10.16.4；AC-28）。
 *
 * 七步流程逐项验证，重点是**失败不覆盖原实例**（规格 807）：
 * 1. 正常恢复：账号 / 媒体 / 逐表行数全部与清单一致；
 * 2. 版本预检双向：包更旧允许、包更新拒绝（旧程序写新库会写坏）；
 * 3. 校验预检：包被篡改 → 拒绝且现有数据零改动；
 * 4. CFG-55 保护副本不足 → 拒绝且现有数据零改动；0 份在选项层就非法；
 * 5. 恢复后默认撤销活跃设备会话（AC-28 明列）；
 * 6. 跨平台：包内路径一律 `/` 相对路径，任何平台都能还原（D-A-151）；
 * 7. 有实例时先建保护备份，且保护备份必须加密（无口令拒绝）。
 */
class RestoreServiceTest {

    private val roots = mutableListOf<Path>()

    private fun base(): Path = Path.of("build", "test-data").toAbsolutePath()

    private fun newDir(label: String): Path {
        val dir = base().resolve("$label-${System.nanoTime()}")
        Files.createDirectories(dir)
        roots.add(dir)
        return dir
    }

    private fun newDataRoot(label: String): DataRoot {
        val dir = newDir("data-$label")
        return DataRoot.of(dir, resolvedFrom = "test")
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

    /** 造一个账号 + 一条活跃设备会话（用于验证「恢复后默认撤销」）。 */
    private fun seedAccountWithSession(db: SqliteDatabase, accountId: String, sessionId: String, deviceId: String) {
        val at = stamp()
        db.connection.prepareStatement(
            "INSERT INTO account (account_id, actor_type, status, register_channel, created_at, " +
                "updated_at, row_version) VALUES (?, 'human', 'active', 'human', ?, ?, 1)",
        ).use { s ->
            s.setString(1, accountId)
            s.setString(2, at)
            s.setString(3, at)
            s.executeUpdate()
        }
        db.connection.prepareStatement(
            "INSERT INTO device_session (session_id, account_id, device_id, access_token_hash, " +
                "refresh_token_hash, expires_at, created_at, updated_at, row_version) " +
                "VALUES (?, ?, ?, 'access-hash', 'refresh-hash', ?, ?, ?, 1)",
        ).use { s ->
            s.setString(1, sessionId)
            s.setString(2, accountId)
            s.setString(3, deviceId)
            s.setString(4, at)
            s.setString(5, at)
            s.setString(6, at)
            s.executeUpdate()
        }
    }

    /** 登记一条活跃推送令牌（D-A-207：备份前存在活跃令牌，恢复后必须被撤销）。 */
    private fun seedActivePushToken(db: SqliteDatabase, accountId: String) {
        val at = stamp()
        db.connection.prepareStatement(
            "INSERT INTO push_token (token_id, account_id, provider, platform, token, " +
                "registered_at, source, created_at, updated_at, row_version) " +
                "VALUES (?, ?, 'fcm', 'android', 'restore-token-1', ?, 'app', ?, ?, 1)",
        ).use { s ->
            s.setString(1, UuidV7.generate())
            s.setString(2, accountId)
            s.setString(3, at)
            s.setString(4, at)
            s.setString(5, at)
            s.executeUpdate()
        }
    }

    private fun writeMedia(root: DataRoot, name: String, bytes: ByteArray) {
        val target = root.mediaDir.resolve("originals").resolve(name)
        Files.createDirectories(target.parent)
        Files.write(target, bytes)
    }

    private fun backupOptions(outputDir: Path) = BackupOptions(
        outputDir = outputDir,
        encryptionEnabled = true,
        passphrase = "correct horse",
        keyEnvName = "TEST_BACKUP_KEY_ENV",
        chunkBytes = 8,
        appVersion = "0.1.0",
    )

    private fun restoreOptions(pkg: Path, outputDir: Path, copies: Int = 1) = RestoreOptions(
        packageDir = pkg,
        passphrase = "correct horse",
        keyEnvName = "TEST_BACKUP_KEY_ENV",
        preRestoreCopies = copies,
        backupOutputDir = outputDir,
    )

    /** 造一份含账号 / 会话 / 媒体的源实例备份包。 */
    private fun sourceBackup(encrypted: Boolean = true): Pair<Path, BackupResult> {
        val root = newDataRoot("source")
        val out = newDir("out-source")
        val db = openDb(root)
        try {
            val seededAccount = UuidV7.generate()
            seedAccountWithSession(db, seededAccount, UuidV7.generate(), "device-1")
            // 活跃推送令牌（D-A-207）：恢复后必须与设备会话同口径撤销
            seedActivePushToken(db, seededAccount)
            writeMedia(root, "m1", "restore-me-please".toByteArray())
            val options = if (encrypted) {
                backupOptions(out)
            } else {
                // 未加密包：验证阶段不需要口令，用于单独验证「保护副本必须加密」这条守卫
                backupOptions(out).copy(encryptionEnabled = false, passphrase = null, keyEnvName = null)
            }
            val result = BackupService(db).createBackup(options)
            return Pair(result.packageDir, result)
        } finally {
            db.close()
        }
    }


    // ---------- 1) 正常恢复 ----------

    @Test
    fun `restore reproduces accounts media and counts from the manifest`() {
        val (pkg, backup) = sourceBackup()
        val target = newDataRoot("target")
        val restoreOut = newDir("out-restore")
        target.ensureStructure()

        val result = RestoreService(target).restore(restoreOptions(pkg, restoreOut), current = null)

        result.passed shouldBe true
        result.failures shouldBe emptyList()
        result.checks.map { it.name } shouldContain "database.integrity_check"
        result.checks.map { it.name } shouldContain "database.tables"
        result.checks.map { it.name } shouldContain "media.files"
        result.schemaVersion shouldBe backup.manifest.schema_version
        // 媒体逐字节还原
        val restored = target.mediaDir.resolve("originals/m1")
        Files.exists(restored) shouldBe true
        Files.readAllBytes(restored).contentEquals("restore-me-please".toByteArray()) shouldBe true
        // 数据库里账号行存在
        SqliteDatabase.open(target).use { db ->
            db.connection.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*) FROM account").use { rs ->
                    rs.next()
                    rs.getInt(1) shouldBe 1
                }
            }
        }
    }

    // ---------- 2) 版本预检双向 ----------

    @Test
    fun `restore rejects a package from a newer schema but accepts the matching one`() {
        val (pkg, backup) = sourceBackup()
        val restoreOut = newDir("out-version")
        val target = newDataRoot("target-version")
        target.ensureStructure()

        val manifestPath = pkg.resolve(BackupService.MANIFEST_FILE_NAME)
        val original = Files.readString(manifestPath)
        // 造「包比程序新」：把清单 schema_version 抬高
        val marker = "\"schema_version\": ${backup.manifest.schema_version}"
        val raised = original.replace(marker, "\"schema_version\": ${backup.manifest.schema_version + 1}")
        (raised != original) shouldBe true
        Files.writeString(manifestPath, raised)

        val error = shouldThrow<RestoreException> {
            RestoreService(target).restore(restoreOptions(pkg, restoreOut), current = null)
        }
        error.message shouldContain "高于本程序支持"
        error.rolledBack shouldBe false
        // 目标数据根未被写入任何东西
        Files.exists(target.dbFile) shouldBe false

        // 真清单这一串字符会被上面替换掉，恢复后需重新写回原值
        Files.writeString(manifestPath, original)
        RestoreService(target).restore(restoreOptions(pkg, restoreOut), current = null).passed shouldBe true
    }

    // ---------- 3) 校验预检：篡改拒绝且零改动 ----------

    @Test
    fun `tampered package is rejected before any existing data is touched`() {
        val (pkg, backup) = sourceBackup()
        val restoreOut = newDir("out-tamper")
        // 目标实例：已有自己的库与媒体，逐字节记下
        val target = newDataRoot("target-tamper")
        openDb(target).use { db ->
            seedAccountWithSession(db, UuidV7.generate(), UuidV7.generate(), "device-existing")
        }
        writeMedia(target, "keep-me", "existing-media".toByteArray())
        val dbBytesBefore = Files.readAllBytes(target.dbFile)

        // 篡改一个媒体块（24 字节 / 8 字节块 → 3 块，取第一块）
        val chunk = pkg.resolve(backup.manifest.media.single().chunks.first().path)
        val bytes = Files.readAllBytes(chunk)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1] + 1).toByte()
        Files.write(chunk, bytes)

        val error = shouldThrow<RestoreException> {
            RestoreService(target).restore(restoreOptions(pkg, restoreOut), current = null)
        }
        error.rolledBack shouldBe false
        error.message shouldContain "未改动任何现有数据"

        // 现有数据逐字节不变
        Files.readAllBytes(target.dbFile).contentEquals(dbBytesBefore) shouldBe true
        Files.readAllBytes(target.mediaDir.resolve("originals/keep-me"))
            .contentEquals("existing-media".toByteArray()) shouldBe true
    }

    // ---------- 4) CFG-55 保护副本不足 / 禁止 0 ----------

    @Test
    fun `restore refuses when protection copies are fewer than CFG-55 requires`() {
        val (pkg, _) = sourceBackup()
        val emptyOut = newDir("out-empty")
        val target = newDataRoot("target-copies")
        openDb(target).use { db ->
            seedAccountWithSession(db, UuidV7.generate(), UuidV7.generate(), "d")
        }
        val before = Files.readAllBytes(target.dbFile)

        val error = shouldThrow<RestoreException> {
            RestoreService(target).restore(restoreOptions(pkg, emptyOut, copies = 1), current = null)
        }
        error.message shouldContain "保护副本不足"
        error.rolledBack shouldBe false
        Files.readAllBytes(target.dbFile).contentEquals(before) shouldBe true
    }

    /** CFG-55 禁止设 0（规格 807「禁止设成 0」）。 */
    @Test
    fun `restore options reject zero protection copies`() {
        val error = shouldThrow<IllegalArgumentException> {
            RestoreOptions(
                packageDir = Path.of("build", "unused"),
                backupOutputDir = Path.of("build", "unused-out"),
                preRestoreCopies = 0,
            )
        }
        error.message shouldContain "CFG-55"
    }

    // ---------- 5) 恢复后默认撤销活跃设备会话 ----------

    @Test
    fun `restore revokes every active device session by default`() {
        val (pkg, _) = sourceBackup()
        val restoreOut = newDir("out-session")
        val target = newDataRoot("target-session")
        target.ensureStructure()

        val result = RestoreService(target).restore(restoreOptions(pkg, restoreOut), current = null)

        result.revokedDeviceSessions shouldBe 1
        SqliteDatabase.open(target).use { db ->
            db.connection.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*) FROM device_session WHERE revoked_at IS NULL").use { rs ->
                    rs.next()
                    rs.getInt(1) shouldBe 0
                }
            }
            db.connection.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*) FROM device_session WHERE revoked_at IS NOT NULL").use { rs ->
                    rs.next()
                    rs.getInt(1) shouldBe 1
                }
            }
            // D-A-207：推送令牌与设备会话同口径撤销——活跃 0 行、撤销 1 行且行未被删除
            db.connection.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*) FROM push_token WHERE revoked_at IS NULL").use { rs ->
                    rs.next()
                    rs.getInt(1) shouldBe 0
                }
            }
            db.connection.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*) FROM push_token").use { rs ->
                    rs.next()
                    rs.getInt(1) shouldBe 1
                }
            }
        }
    }

    // ---------- 6) 跨平台可移植路径 ----------

    @Test
    fun `package paths are portable relative paths so any platform can restore`() {
        val (pkg, backup) = sourceBackup()
        val allPaths = mutableListOf(backup.manifest.database.path)
        backup.manifest.media.forEach { entry ->
            allPaths.add(entry.path)
            entry.chunks.forEach { allPaths.add(it.path) }
        }
        allPaths.forEach { path ->
            path.contains('\\') shouldBe false
            path.startsWith("/") shouldBe false
            Path.of(path).isAbsolute shouldBe false
        }
        // 在另一个数据根上还原成功，证明不依赖源机器路径
        val target = newDataRoot("target-portable")
        target.ensureStructure()
        RestoreService(target).restore(restoreOptions(pkg, newDir("out-portable")), current = null).passed shouldBe true
    }

    // ---------- 7) 有实例时先做加密保护备份 ----------

    @Test
    fun `restore from a live instance creates an encrypted protection backup first`() {
        val (pkg, _) = sourceBackup()
        val restoreOut = newDir("out-protect")
        val target = newDataRoot("target-protect")
        val current = openDb(target)
        try {
            seedAccountWithSession(current, UuidV7.generate(), UuidV7.generate(), "live-device")
            writeMedia(target, "live", "live-media".toByteArray())
            // CFG-55：先放一份保护副本（模拟运维者恢复前已备份过）
            BackupService(current).createBackup(backupOptions(restoreOut))

            val result = RestoreService(target).restore(restoreOptions(pkg, restoreOut, copies = 1), current = current)

            result.passed shouldBe true
            val protection = result.protectionBackupDir!!
            Files.exists(protection.resolve(BackupService.MANIFEST_FILE_NAME)) shouldBe true
            // 保护副本身必须加密，且能被验证器独立校验（证明它是真备份，不是空壳）
            val protectionManifest = BackupService.readManifestOf(protection)
            protectionManifest.encryption.enabled shouldBe true
            // CFG-58：清单只记变量名，且必须记「实际配置的那个名字」，不得填字典未登记的虚构名字
            protectionManifest.encryption.key_env_name shouldBe "TEST_BACKUP_KEY_ENV"
            BackupVerifier().verify(protection, "correct horse").passed shouldBe true
        } finally {
            runCatching { current.close() }
        }
    }

    /** 保护副本里是当前实例的全部明文数据：无口令时必须拒绝，不得产出「谁都解得开」的副本。 */
    @Test
    fun `restore without passphrase cannot silently create a weak protection backup`() {
        // 用未加密包，让「验证阶段」能通过，从而真正走到保护备份这一步
        val (pkg, _) = sourceBackup(encrypted = false)
        val restoreOut = newDir("out-nopass")
        val target = newDataRoot("target-nopass")
        val current = openDb(target)
        try {
            seedAccountWithSession(current, UuidV7.generate(), UuidV7.generate(), "d")
            BackupService(current).createBackup(backupOptions(restoreOut))
            val before = Files.readAllBytes(target.dbFile)

            val error = shouldThrow<RestoreException> {
                RestoreService(target).restore(
                    restoreOptions(pkg, restoreOut, copies = 1).copy(passphrase = null),
                    current = current,
                )
            }
            error.message shouldContain "未提供备份口令"
            error.rolledBack shouldBe false
            Files.readAllBytes(target.dbFile).contentEquals(before) shouldBe true
        } finally {
            runCatching { current.close() }
        }
    }

    /**
     * CFG-58：清单记录的是「变量名」，所以变量名必须由调用方按实际配置给出。
     * 缺失时必须点名 CFG-58 并拒绝落盘——不得填一个字典未登记的虚构名字（D-A-234）。
     */
    @Test
    fun `restore without CFG-58 key env name refuses to invent one`() {
        val (pkg, _) = sourceBackup(encrypted = false)
        val restoreOut = newDir("out-nokeyenv")
        val target = newDataRoot("target-nokeyenv")
        val current = openDb(target)
        try {
            seedAccountWithSession(current, UuidV7.generate(), UuidV7.generate(), "d")
            BackupService(current).createBackup(backupOptions(restoreOut))
            val before = Files.readAllBytes(target.dbFile)

            val error = shouldThrow<RestoreException> {
                RestoreService(target).restore(
                    restoreOptions(pkg, restoreOut, copies = 1).copy(keyEnvName = null),
                    current = current,
                )
            }
            error.message!! shouldContain "CFG-58"
            error.message!! shouldContain "OCH_BACKUP_KEY_ENV"
            error.message!!.contains("OCH_BACKUP_PASSPHRASE") shouldBe false
            error.rolledBack shouldBe false
            Files.readAllBytes(target.dbFile).contentEquals(before) shouldBe true
            // 一个保护副本都不该产生（不能以编造的变量名落盘）
            val created = Files.list(restoreOut).use { s ->
                s.map { it.fileName.toString() }.toList()
            }
            created.filter { it.startsWith("pre-restore-") } shouldBe emptyList()
        } finally {
            runCatching { current.close() }
        }
    }
}
