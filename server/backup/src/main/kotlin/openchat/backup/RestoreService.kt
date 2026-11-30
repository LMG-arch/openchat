package openchat.backup

import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import javax.crypto.spec.SecretKeySpec

/**
 * 跨平台恢复（规格 10.11「恢复与迁移」，计划书 T-P7-07 / AC-28）。
 *
 * 七步，**任何一步失败都不进入下一个破坏性阶段**，且第 4 步之后失败必定回滚
 * （规格 807「失败不得覆盖现有数据」/ 10.16.4「不得产生一半旧一半新」）：
 *
 * 1. **预检**（只读）：清单可解析 → 整包校验通过 → 版本双向判定 → 空间足够 → CFG-55 副本够；
 * 2. **恢复前保护备份**：对当前实例先做一次一致性备份（规格 807「恢复前自动创建当前实例的新备份」）；
 * 3. **暂存解包**：解到**数据根之外**的临时目录，逐块复核 sha256——此阶段现有数据零改动；
 * 4. **切换**：旧库与旧媒体先改名到回滚目录（**不删除**），再把暂存内容移入正式位置；
 * 5. **撤销活跃设备会话**（规格 799 / AC-28 明列「恢复后默认撤销」）；
 * 6. **完整性核对**（规格 808）：`integrity_check` + 迁移版本 + 逐表行数 + 媒体文件数与字节数；
 * 7. **提交或回滚**：核对全过才清掉回滚目录；否则把回滚目录原样移回。
 *
 * 恢复侧的路径判据全部来自清单，且清单里的 `path` 一律是 `/` 分隔的相对路径——
 * 因此同一份包可以在 Windows / Linux / 容器三端还原到同一结构（D-A-151）。
 */
class RestoreService(private val dataRoot: DataRoot) {

    /**
     * 执行恢复。
     *
     * @param current 当前实例的数据库连接（用于第 2 步的保护备份；`null` 表示没有可备份的实例，
     *   例如首次安装后直接恢复。恢复流程会在保护备份完成后**关闭**它，再替换文件——
     *   这是「保留服务器身份的迁移必须要求原实例停止或下线」的机械体现，规格 798）。
     */
    fun restore(options: RestoreOptions, current: SqliteDatabase? = null): RestoreResult {
        // ---- 1) 预检：全部只读，任何一项不过都不动数据 ----
        val manifest = BackupService.readManifestOf(options.packageDir)
        checkFormatVersion(manifest)
        checkSchemaVersion(manifest)
        checkManifestPaths(manifest, options.packageDir)
        checkManifestTables(manifest)
        checkDataDirectories()
        if (dataRoot.isInsideRoot(options.packageDir)) {
            throw RestoreException(
                "备份包目录位于数据根目录之内（OCH_DATA_DIR=${dataRoot.path}）：${options.packageDir}；" +
                    "请把包放在数据根之外再恢复",
                rolledBack = false,
            )
        }
        // CFG-10 / 规格 10.16.5（D-A-443）：备份输出目录同样必须在数据根之外。保护副本与
        // 解包暂存目录都建在该目录下；落在数据根内时，失败路径的 deleteTree 会因「根内且
        // 不在 tmp/」拒绝删除，解包出的明文库快照 / 媒体块将残留数据根内。预检 fail-closed。
        if (dataRoot.isInsideRoot(options.backupOutputDir)) {
            throw RestoreException(
                "保护副本 / 暂存目录必须位于数据根目录之外（CFG-10 / 规格 10.16.5）：" +
                    "${options.backupOutputDir} 在 OCH_DATA_DIR=${dataRoot.path} 之内；" +
                    "请把备份输出目录指到数据根之外再恢复",
                rolledBack = false,
            )
        }
        val verification = BackupVerifier().verify(options.packageDir, options.passphrase)
        if (!verification.passed) {
            throw RestoreException(
                "备份包校验未通过，未改动任何现有数据：${verification.failures.joinToString("；") { it.detail }}",
                rolledBack = false,
            )
        }
        val key = deriveKey(manifest, options.passphrase)
        val packageBytes = manifest.database.bytes + manifest.media.sumOf { entry -> entry.chunks.sumOf { it.bytes } }
        val protectionEstimate = currentInstanceBytes()
        val requiredBytes = packageBytes * 2 + protectionEstimate
        val usableBytes = usableBytesOf(dataRoot.path)
        if (usableBytes in 0 until requiredBytes) {
            throw RestoreException(
                "空间不足：本次恢复需要约 $requiredBytes 字节（解包 + 切换临时副本 + 保护副本），" +
                    "数据根所在卷可用 $usableBytes 字节，未改动任何现有数据",
                rolledBack = false,
            )
        }
        val existingCopies = countProtectionCopies(options.backupOutputDir)
        // CFG-55 的目的是「别把原数据一起弄没」：没有原数据就没有可丢的东西，此时豁免。
        // 反之，数据根里已有库而调用方没给可备份的实例（current=null）→ 没有保护手段，
        // 必须要求备份目录里事先已有足够副本，否则拒绝（这正是规格 807 要防的场景）。
        val hasCurrentData = Files.isRegularFile(dataRoot.dbFile) && Files.size(dataRoot.dbFile) > 0
        val willCreateProtection = current != null && hasCurrentData
        if (!willCreateProtection && hasCurrentData && existingCopies < options.preRestoreCopies) {
            throw RestoreException(
                "恢复前保护副本不足：CFG-55 要求至少 ${options.preRestoreCopies} 份，" +
                    "备份目录 ${options.backupOutputDir} 现有 $existingCopies 份；" +
                    "且本次调用未提供可备份的当前实例，无法自动补一份。拒绝恢复，未改动任何现有数据",
                rolledBack = false,
            )
        }
        val preflight = RestorePreflight(
            manifest = manifest,
            packageBytes = packageBytes,
            usableBytes = usableBytes,
            requiredBytes = requiredBytes,
            existingProtectionCopies = existingCopies,
        )

        // ---- 2) 恢复前保护备份：对当前实例先备份一份（规格 807）----
        val protectionDir = createProtectionBackup(options, current)
        // 保护备份拿到的是当前库的一致性快照；随后必须关闭连接才能替换库文件（规格 798）
        current?.close()

        // ---- 3) 暂存解包：数据根之外，逐块复核 ----
        val staging = Files.createTempDirectory(
            options.backupOutputDir.toAbsolutePath().normalize(),
            "openchat-restore-stage-",
        )
        val staged = try {
            stagePackage(options, manifest, key, staging)
        } catch (exc: Exception) {
            deleteTree(staging)
            throw RestoreException(
                "解包失败（现有数据未改动）：${exc.message}",
                rolledBack = false,
                cause = exc,
            )
        }

        // ---- 4) 切换：旧内容改名到回滚目录，不删除 ----
        val rollback = dataRoot.path.resolve("tmp").resolve(
            "restore-rollback-" + BackupClock.stamp(options.clock()).replace("'", ""),
        )
        Files.createDirectories(rollback)
        try {
            moveCurrentAside(rollback)
            installStaged(staged)
        } catch (exc: Exception) {
            // 切换阶段失败：能移回多少移回多少，宁可保留现场也不留半旧半新
            restoreFromRollback(rollback)
            deleteTree(staging)
            throw RestoreException(
                "切换数据时失败，已回滚到原数据：${exc.message}",
                rolledBack = true,
                cause = exc,
            )
        }

        // ---- 5) 撤销活跃设备会话 + 6) 完整性核对 ----
        val reopened = try {
            SqliteDatabase.open(dataRoot)
        } catch (exc: Exception) {
            // 新库打不开（例如迁移失败）：回滚，绝不留在半可用状态
            restoreFromRollback(rollback)
            deleteTree(staging)
            throw RestoreException(
                "恢复后的数据库无法打开，已回滚到原数据：${exc.message}",
                rolledBack = true,
                cause = exc,
            )
        }

        return reopened.use { database ->
            val revoked = if (options.revokeDeviceSessions) revokeAllDeviceSessions(database, options) else 0
            val checks = verifyRestored(database, manifest)
            val allPassed = checks.all { it.passed }
            if (!allPassed) {
                // 核对失败：回滚（此时已重新打开连接，必须先关掉才能移文件）
                database.close()
                restoreFromRollback(rollback)
                deleteTree(staging)
                throw RestoreException(
                    "恢复后核对未通过，已回滚到原数据：${checks.filter { !it.passed }.joinToString("；") { it.detail }}",
                    rolledBack = true,
                )
            }
            deleteTree(staging)
            deleteTree(rollback)
            RestoreResult(
                packageDir = options.packageDir,
                dataRoot = dataRoot.path,
                preflight = preflight,
                protectionBackupDir = protectionDir,
                rollbackDir = null,
                checks = checks,
                revokedDeviceSessions = revoked,
                schemaVersion = database.schemaVersion(),
            )
        }
    }

    // ------------- 预检 -------------

    private fun checkFormatVersion(manifest: BackupManifest) {
        if (manifest.format_version != BackupManifest.FORMAT_VERSION) {
            throw RestoreException(
                "备份清单格式版本 ${manifest.format_version} 与本程序支持的 " +
                    "${BackupManifest.FORMAT_VERSION} 不兼容；请使用与备份时相同或更新的程序",
                rolledBack = false,
            )
        }
    }

    /**
     * 版本双向判定（D-A150）：包更旧 → 允许（打开时自动前进迁移）；
     * 包更新 → 拒绝（旧程序写新库会写坏）。
     */
    private fun checkSchemaVersion(manifest: BackupManifest) {
        val supported = openchat.persistence.MigrationRegistry.embedded().latestVersion
        if (manifest.schema_version > supported) {
            throw RestoreException(
                "备份的数据库迁移版本 ${manifest.schema_version} 高于本程序支持的 $supported；" +
                    "请先升级程序再恢复（旧程序写新库会破坏数据）",
                rolledBack = false,
            )
        }
    }

    /**
     * 清单路径守卫（D-A-424）：清单里的 `path` 全部来自包内 `manifest.json`，
     * 含 `..` 或绝对路径时 `resolve` 会越出包目录 / 暂存目录，可读包外文件、
     * 甚至在解包阶段写任意文件。预检阶段一次性全检，**先于任何保护备份与解包**。
     */
    private fun checkManifestPaths(manifest: BackupManifest, packageDir: Path) {
        val problem = ManifestPathGuard.firstProblem(
            manifest,
            packageBase = packageDir,
            mediaBase = dataRoot.mediaDir,
        ) ?: return
        throw RestoreException(
            "清单路径不安全，未改动任何现有数据：$problem；清单路径必须是目标目录之内的相对路径",
            rolledBack = false,
        )
    }

    /**
     * 清单表名守卫（D-A-425）：`tables[].name` 来自包内 `manifest.json`，此前被直接
     * 拼入 `SELECT COUNT(*) FROM <name>`，可注入任意 SQL。预检阶段先拒绝不安全表名，
     * **先于任何保护备份与解包**；是否存在用户表在恢复核对阶段另行确认。
     */
    private fun checkManifestTables(manifest: BackupManifest) {
        val problem = ManifestTableGuard.firstProblem(manifest.tables) ?: return
        throw RestoreException(
            "清单表名不安全，未改动任何现有数据：$problem；表名必须是普通 SQL 标识符",
            rolledBack = false,
        )
    }

    /**
     * 数据目录结构守卫（D-A-433）：切换阶段用 `Files.isDirectory` / `Files.list` / `Files.move`
     * 处理 `db/` 与 `media/originals/`，这些 API 默认跟随符号链接。数据根内目录若被替换成
     * 指向数据根之外的符号链接，恢复会把外部真实文件移入回滚目录（成功后删除），并把新文件
     * 写进数据根之外，违反数据根边界硬约束。预检阶段 fail-closed，先于保护备份与任何移动。
     */
    private fun checkDataDirectories() {
        val root = dataRoot.path.toAbsolutePath().normalize()
        val candidates = listOf(
            "db/" to dataRoot.dbDir,
            "media/" to dataRoot.mediaDir,
            "media/originals/" to dataRoot.mediaDir.resolve("originals"),
        )
        for ((label, path) in candidates) {
            val normalized = path.toAbsolutePath().normalize()
            if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) continue
            val link = Files.isSymbolicLink(normalized)
            val escaped = runCatching {
                !normalized.toRealPath().startsWith(root.toRealPath())
            }.getOrDefault(false)
            if (!link && !escaped) continue
            val reason = if (link) "是符号链接" else "的真实路径不在数据根之内"
            throw RestoreException(
                "数据目录结构不安全（$label $reason）；为避免改动数据根（OCH_DATA_DIR=$root）之外的文件，" +
                    "已停止恢复，未改动任何现有数据",
                rolledBack = false,
            )
        }
    }

    private fun deriveKey(manifest: BackupManifest, passphrase: String?): SecretKeySpec? =
        if (manifest.encryption.enabled) {
            val salt = manifest.encryption.salt_base64
                ?: throw RestoreException("加密备份缺少盐参数，无法恢复", rolledBack = false)
            if (passphrase.isNullOrEmpty()) {
                val recorded = manifest.encryption.key_env_name?.takeIf { it.isNotBlank() }
                    ?: "（清单未记录变量名——该包不由本版本保护备份流程产生）"
                throw RestoreException(
                    "加密备份须提供口令（清单记录的变量名 $recorded；本机由 CFG-58 OCH_BACKUP_KEY_ENV 指定）",
                    rolledBack = false,
                )
            }
            BackupCrypto.deriveKey(passphrase, salt)
        } else {
            null
        }

    /** 当前实例的库文件 + 媒体原文件字节数（保护备份的空间估算）。 */
    private fun currentInstanceBytes(): Long {
        var total = 0L
        val dbFile = dataRoot.dbFile
        if (Files.isRegularFile(dbFile)) total += Files.size(dbFile)
        val originals = dataRoot.mediaDir.resolve("originals")
        if (Files.isDirectory(originals)) {
            Files.walk(originals).use { stream ->
                for (path in stream.toList()) if (Files.isRegularFile(path)) total += Files.size(path)
            }
        }
        return total
    }

    private fun usableBytesOf(path: Path): Long =
        try {
            Files.getFileStore(path.toAbsolutePath().normalize()).usableSpace
        } catch (_: Exception) {
            -1L // 拿不到就不拿空间当判据，交给真实写盘失败去报（不假装充足也不假装不足）
        }

    /** CFG-55：备份目录下已有的保护副本份数（含 `manifest.json` 的目录各算一份）。 */
    private fun countProtectionCopies(backupOutputDir: Path): Int {
        if (!Files.isDirectory(backupOutputDir)) return 0
        var count = 0
        Files.walk(backupOutputDir, 2).use { stream ->
            for (path in stream.toList()) {
                if (Files.isDirectory(path) && Files.isRegularFile(path.resolve(BackupService.MANIFEST_FILE_NAME))) {
                    count++
                }
            }
        }
        return count
    }

    // ------------- 保护备份 -------------

    private fun createProtectionBackup(options: RestoreOptions, current: SqliteDatabase?): Path? {
        if (current == null) return null
        // 保护副本里是当前实例的全部明文数据，必须与正式备份同强度加密（规格 804 / CFG-54）：
        // 绝不能用写死的缺省口令，否则等于产出一个「谁都解得开」的明文等价物。
        val passphrase = options.passphrase
        if (passphrase.isNullOrEmpty()) {
            throw RestoreException(
                "无法创建恢复前保护备份：未提供备份口令（CFG-58 所指变量）。" +
                    "保护副本不得以缺省口令或明文形式落盘，拒绝继续恢复，未改动任何现有数据",
                rolledBack = false,
            )
        }
        // CFG-58：清单只记「变量名」不记口令，因此必须记**操作者实际配置的那个名字**。
        // 这里绝不填字典未登记的虚构名字——灾难恢复时按错误的变量名设口令会一直解不开。
        val keyEnvName = options.keyEnvName?.trim()
        if (keyEnvName.isNullOrEmpty()) {
            throw RestoreException(
                "无法创建恢复前保护备份：未提供 CFG-58（OCH_BACKUP_KEY_ENV）所指的环境变量名。" +
                    "保护副本必须加密、清单必须记录真实的变量名，拒绝用编造的名字落盘；未改动任何现有数据",
                rolledBack = false,
            )
        }
        // 每次保护备份用独立子目录，避免同一秒内两次恢复撞同名包目录
        val target = options.backupOutputDir.resolve("pre-restore-" + System.nanoTime())
        val result = BackupService(current).createBackup(
            BackupOptions(
                outputDir = target,
                encryptionEnabled = true,
                passphrase = passphrase,
                keyEnvName = keyEnvName,
                appVersion = options.appVersion,
                clock = options.clock,
            ),
        )
        return result.packageDir
    }

    // ------------- 解包 -------------

    private data class Staged(val databaseFile: Path, val mediaRoot: Path)

    /**
     * 把清单登记的数据库快照与媒体块解到暂存目录（数据根之外）。
     * 逐块复核明文 sha256：不符立即中止，此阶段现有数据零改动（规格 807）。
     */
    private fun stagePackage(
        options: RestoreOptions,
        manifest: BackupManifest,
        key: SecretKeySpec?,
        staging: Path,
    ): Staged {
        val dbTarget = staging.resolve("db").resolve(DataRoot.DB_FILE_NAME)
        Files.createDirectories(dbTarget.parent)
        val dbPlain = readAndVerify(options.packageDir, manifest.database, key)
        Files.write(dbTarget, dbPlain)

        val mediaRoot = Files.createDirectories(staging.resolve("media"))
        for (entry in manifest.media) {
            val target = resolveWithin(mediaRoot, entry.path, "媒体文件")
            Files.createDirectories(target.parent)
            Files.newOutputStream(target).use { output ->
                for (chunk in entry.chunks) {
                    output.write(readAndVerify(options.packageDir, chunk, key))
                }
            }
            val actual = BackupCrypto.sha256OfFile(target)
            if (actual != entry.sha256) {
                throw RestoreException(
                    "媒体拼回后摘要不符：${entry.path}（实际 ${actual.take(16)}… / 清单 ${entry.sha256.take(16)}…）",
                    rolledBack = false,
                )
            }
        }
        return Staged(databaseFile = dbTarget, mediaRoot = mediaRoot)
    }

    /**
     * 在 [base] 之内解析清单路径（纵深防御：预检已全检，这里再兜一层，
     * 保证任何调用顺序下都不会向基准目录之外读写）。
     */
    private fun resolveWithin(base: Path, raw: String, label: String): Path {
        val issue = ManifestPathGuard.problem(raw, base)
            ?: return base.toAbsolutePath().normalize().resolve(raw.replace('\\', '/')).normalize()
        throw RestoreException("$label 路径不安全：${raw}（$issue）", rolledBack = false)
    }

    private fun readAndVerify(packageDir: Path, entry: BackupFile, key: SecretKeySpec?): ByteArray {
        val path = resolveWithin(packageDir, entry.path, "备份文件")
        // D-A-432：包内文件可能被替换成指向包外的符号链接，真实路径必须仍在包目录内
        ManifestPathGuard.fsProblem(entry.path, packageDir)?.let {
            throw RestoreException("备份文件路径不安全：${entry.path}（$it）", rolledBack = false)
        }
        if (!Files.isRegularFile(path)) {
            throw RestoreException("备份包缺少文件：${entry.path}", rolledBack = false)
        }
        val sealedBytes = Files.readAllBytes(path)
        val plain = if (entry.encrypted) {
            val secret = key ?: throw RestoreException("清单标注加密但未提供口令：${entry.path}", rolledBack = false)
            BackupCrypto.open(secret, sealedBytes, entry.path)
        } else {
            sealedBytes
        }
        val actual = BackupCrypto.sha256(plain)
        if (actual != entry.sha256 || plain.size.toLong() != entry.plain_bytes) {
            throw RestoreException(
                "备份文件摘要或长度不符：${entry.path}（实际 ${plain.size}B / ${actual.take(16)}…，" +
                    "清单 ${entry.plain_bytes}B / ${entry.sha256.take(16)}…）",
                rolledBack = false,
            )
        }
        return plain
    }

    // ------------- 切换与回滚 -------------

    /** 把当前库与媒体原文件改名到回滚目录（改名而不是删除：回滚要能恢复）。 */
    private fun moveCurrentAside(rollback: Path) {
        val dbRollback = Files.createDirectories(rollback.resolve("db"))
        for (suffix in listOf("", "-wal", "-shm")) {
            val source = dataRoot.dbFile.resolveSibling(DataRoot.DB_FILE_NAME + suffix)
            if (Files.exists(source)) {
                Files.move(source, dbRollback.resolve(source.fileName), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        val originals = dataRoot.mediaDir.resolve("originals")
        if (Files.isDirectory(originals)) {
            val mediaRollback = Files.createDirectories(rollback.resolve("media/originals"))
            for (child in Files.list(originals).use { it.toList() }) {
                Files.move(child, mediaRollback.resolve(child.fileName), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    /** 把暂存内容移入正式位置。 */
    private fun installStaged(staged: Staged) {
        Files.createDirectories(dataRoot.dbDir)
        Files.move(staged.databaseFile, dataRoot.dbFile, StandardCopyOption.REPLACE_EXISTING)
        val originals = Files.createDirectories(dataRoot.mediaDir.resolve("originals"))
        val stagedOriginals = staged.mediaRoot.resolve("originals")
        if (Files.isDirectory(stagedOriginals)) {
            for (child in Files.list(stagedOriginals).use { it.toList() }) {
                Files.move(child, originals.resolve(child.fileName), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    /** 回滚：把回滚目录里的库与媒体原样移回（尽力而为，逐项执行不因单点失败中断）。 */
    private fun restoreFromRollback(rollback: Path) {
        val dbRollback = rollback.resolve("db")
        if (Files.isDirectory(dbRollback)) {
            for (child in Files.list(dbRollback).use { it.toList() }) {
                runCatching {
                    Files.createDirectories(dataRoot.dbDir)
                    Files.move(child, dataRoot.dbFile.resolveSibling(child.fileName), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
        val mediaRollback = rollback.resolve("media/originals")
        if (Files.isDirectory(mediaRollback)) {
            for (child in Files.list(mediaRollback).use { it.toList() }) {
                runCatching {
                    val originals = Files.createDirectories(dataRoot.mediaDir.resolve("originals"))
                    Files.move(child, originals.resolve(child.fileName), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private fun deleteTree(target: Path) {
        if (!Files.exists(target)) return
        val normalized = target.toAbsolutePath().normalize()
        // 安全边界：只删数据根之外（暂存）或数据根之内 tmp/ 下的回滚目录
        val insideTmp = normalized.startsWith(dataRoot.path.resolve("tmp").toAbsolutePath().normalize())
        val outsideRoot = !dataRoot.isInsideRoot(normalized)
        if (!insideTmp && !outsideRoot) return
        Files.walk(normalized).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    // ------------- 恢复后处理与核对 -------------

    /**
     * 规格 799 / AC-28：恢复后默认撤销全部活跃设备会话（要求设备重新登录）。
     *
     * 同事务内一并撤销活跃**推送令牌**（D-A-207）：设备会话与推送令牌都是「设备侧持有凭证」，
     * 恢复后必须重新登录 / 重新登记。只撤销一半等于留后门——备份恢复到另一实例后，
     * 旧设备的系统通知通道仍会继续收到通知。两处撤销同一事务提交，不留中间态。
     */
    private fun revokeAllDeviceSessions(database: SqliteDatabase, options: RestoreOptions): Int {
        val now = BackupClock.iso(options.clock())
        return database.transaction { connection ->
            val sessions = connection.prepareStatement(
                "UPDATE device_session SET revoked_at = ?, updated_at = ?, row_version = row_version + 1 " +
                    "WHERE revoked_at IS NULL",
            ).use { statement ->
                statement.setString(1, now)
                statement.setString(2, now)
                statement.executeUpdate()
            }
            // 推送令牌同口径撤销：保留行可追溯，不删除（M034 撤销语义）
            connection.prepareStatement(
                "UPDATE push_token SET revoked_at = ?, row_version = row_version + 1 " +
                    "WHERE revoked_at IS NULL",
            ).use { statement ->
                statement.setString(1, now)
                statement.executeUpdate()
            }
            sessions
        }
    }

    /** 规格 808：完整性检查、计数核对、媒体抽查。 */
    private fun verifyRestored(database: SqliteDatabase, manifest: BackupManifest): List<RestoreCheck> {
        val checks = mutableListOf<RestoreCheck>()
        val integrityOk = try {
            database.connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA integrity_check").use { rs -> rs.next() && rs.getString(1) == "ok" }
            }
        } catch (exc: Exception) {
            checks.add(RestoreCheck("database.integrity_check", false, "完整性检查无法执行：${exc.message}"))
            false
        }
        if (integrityOk) {
            checks.add(RestoreCheck("database.integrity_check", true, "integrity_check ok"))
        }

        val version = database.schemaVersion()
        checks.add(
            RestoreCheck(
                "database.schema_version",
                version == manifest.schema_version,
                "恢复后迁移版本 $version（清单 ${manifest.schema_version}；等值即恢复的是同一结构）",
            ),
        )

        val mismatches = mutableListOf<String>()
        // 纵深防御（D-A-425）：预检已拒绝不安全表名，这里只查询恢复库中真实存在的用户表，
        // 不把清单字符串直接拼进 SQL，也不允许把 `sqlite_` 内部表当作业务表核对。
        val knownTables = ManifestTableGuard.userTables(database.connection)
        for (table in manifest.tables) {
            if (ManifestTableGuard.problem(table.name) != null || table.name !in knownTables) {
                mismatches.add("${table.name}: 恢复库中不存在或表名不安全")
                continue
            }
            val actual = try {
                database.connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT COUNT(*) FROM ${table.name}").use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            } catch (_: Exception) {
                -1L
            }
            if (actual != table.rows) mismatches.add("${table.name}: 恢复后 $actual / 清单 ${table.rows}")
        }
        checks.add(
            RestoreCheck(
                "database.tables",
                mismatches.isEmpty(),
                if (mismatches.isEmpty()) {
                    "${manifest.tables.size} 张表行数与清单一致"
                } else {
                    "行数不一致：${mismatches.joinToString("；")}"
                },
            ),
        )

        val mediaMismatches = mutableListOf<String>()
        for (entry in manifest.media) {
            val target = resolveWithin(dataRoot.mediaDir, entry.path, "媒体文件")
            if (!Files.isRegularFile(target)) {
                mediaMismatches.add("${entry.path} 缺失")
                continue
            }
            if (Files.size(target) != entry.bytes) {
                mediaMismatches.add("${entry.path} 字节数 ${Files.size(target)} / 清单 ${entry.bytes}")
                continue
            }
            val digest = BackupCrypto.sha256OfFile(target)
            if (digest != entry.sha256) mediaMismatches.add("${entry.path} 摘要不符")
        }
        checks.add(
            RestoreCheck(
                "media.files",
                mediaMismatches.isEmpty(),
                if (mediaMismatches.isEmpty()) {
                    "${manifest.media.size} 个媒体文件逐字节复核通过（媒体抽查）"
                } else {
                    "媒体核对失败：${mediaMismatches.joinToString("；")}"
                },
            ),
        )
        return checks
    }
}
