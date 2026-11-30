package openchat.backup

import java.nio.file.Files
import java.nio.file.Path
import javax.crypto.spec.SecretKeySpec

/** 单项校验结果。 */
data class BackupCheck(val name: String, val passed: Boolean, val detail: String)

/**
 * 备份包完整性验证（规格 801 / 803 / 805「验证空间、版本、清单和校验值」）。
 *
 * 判据全部来自清单本身，不猜包内结构；任何一项失败即返回 `passed=false` 并列出全部失败项
 * （不是遇到第一个错误就中断，运维需要一次看全）。
 */
data class BackupVerification(
    val packageDir: Path,
    val manifest: BackupManifest?,
    val checks: List<BackupCheck>,
) {
    val passed: Boolean get() = checks.isNotEmpty() && checks.all { it.passed }
    val failures: List<BackupCheck> get() = checks.filter { !it.passed }
}

/**
 * 备份校验器。与 [BackupService] 分开，是因为恢复前预检、跨平台搬迁后的抽查、
 * 以及「未加密包不得含隐私文件」的取证都要复用它，而不是复用创建流程。
 */
class BackupVerifier(private val manifestReader: (Path) -> BackupManifest = { dir ->
    BackupService.readManifestOf(dir)
}) {

    /**
     * 校验整包。
     *
     * @param passphrase 包为加密包时必填（由 CFG-58 所指变量提供）；未提供则显式失败，
     *   不得把「解不开」当成「没损坏」。
     */
    fun verify(packageDir: Path, passphrase: String? = null): BackupVerification {
        val checks = mutableListOf<BackupCheck>()
        val manifest = try {
            manifestReader(packageDir)
        } catch (exc: BackupException) {
            return BackupVerification(
                packageDir,
                null,
                listOf(BackupCheck("manifest", false, exc.message)),
            )
        }

        checks.add(
            BackupCheck(
                "manifest.format_version",
                manifest.format_version == BackupManifest.FORMAT_VERSION,
                "清单格式版本 ${manifest.format_version}（期望 ${BackupManifest.FORMAT_VERSION}）",
            ),
        )
        checks.add(
            BackupCheck(
                "manifest.server_id",
                manifest.server_id.isNotEmpty(),
                if (manifest.server_id.isEmpty()) "清单缺少服务器 ID（规格 801）" else "服务器 ID ${manifest.server_id}",
            ),
        )
        checks.add(
            BackupCheck(
                "manifest.created_at",
                Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z""").matches(manifest.created_at),
                "创建时刻 ${manifest.created_at}（RFC 3339 UTC 毫秒）",
            ),
        )
        checks.add(
            BackupCheck(
                "encryption.declared",
                if (manifest.encryption.enabled) {
                    manifest.encryption.algorithm == BackupCrypto.ALGORITHM &&
                        manifest.encryption.salt_base64 != null &&
                        manifest.encryption.key_env_name != null
                } else {
                    // 未加密包必须有风险声明 + 清单明确标注（规格 804 / CFG-54）
                    manifest.encryption.risk_warning != null && manifest.warnings.isNotEmpty()
                },
                if (manifest.encryption.enabled) {
                    "加密 ${manifest.encryption.algorithm} / KDF 迭代 ${manifest.encryption.kdf_iterations}"
                } else {
                    "未加密：风险警告 ${manifest.warnings.size} 条，标注属实"
                },
            ),
        )

        // 密钥：加密包按口令派生（salt 来自清单），未加密包不需要
        val key: SecretKeySpec? = if (manifest.encryption.enabled) {
            val salt = manifest.encryption.salt_base64
            if (passphrase.isNullOrEmpty() || salt == null) {
                checks.add(
                    BackupCheck(
                        "encryption.key",
                        false,
                        "加密包须提供口令（CFG-58 所指变量 ${manifest.encryption.key_env_name}）",
                    ),
                )
                null
            } else {
                BackupCrypto.deriveKey(passphrase, salt)
            }
        } else {
            null
        }

        if (key != null || !manifest.encryption.enabled) {
            checks.add(checkFile(packageDir, manifest.database, key, "database"))

            var mediaOk = true
            var chunkCount = 0
            for (entry in manifest.media) {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                var bytes = 0L
                for ((index, chunk) in entry.chunks.withIndex()) {
                    chunkCount++
                    val fileCheck = checkFile(packageDir, chunk, key, "media ${entry.path}#${index + 1}")
                    if (!fileCheck.passed) {
                        mediaOk = false
                        checks.add(fileCheck)
                        continue
                    }
                    val plain = readPlain(packageDir.resolve(chunk.path), key)
                    digest.update(plain)
                    bytes += plain.size
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                val ok = mediaOk && actual == entry.sha256 && bytes == entry.bytes
                checks.add(
                    BackupCheck(
                        "media ${entry.path}",
                        ok,
                        "明文 ${bytes}B / ${actual.take(16)}…（清单 ${entry.bytes}B / ${entry.sha256.take(16)}…）",
                    ),
                )
            }
            checks.add(
                BackupCheck("media.chunks", true, "共 ${manifest.media.size} 个媒体、$chunkCount 个块"),
            )

            // 数据库快照：解开后核对行数与清单一致（附录 F「各实体计数」）
            val snapshotCheck = checkSnapshotTables(packageDir, manifest, key)
            checks.add(snapshotCheck)
        }

        // 未加密包不得含隐私文件（规格 804 / AC-28）：包内不得出现 secrets/ 或私钥文件
        checks.add(checkNoPrivacyFiles(packageDir))

        return BackupVerification(packageDir, manifest, checks)
    }

    private fun checkFile(packageDir: Path, entry: BackupFile, key: SecretKeySpec?, label: String): BackupCheck {
        // 清单路径不可信（D-A-430）：越界即判该项失败，不把包外文件读进来做哈希 / 解密
        // D-A-432：词法通过后还要确认真实路径未经符号链接越出包目录
        ManifestPathGuard.fsProblem(entry.path, packageDir)?.let {
            return BackupCheck(label, false, "清单路径越界（${it}）：${entry.path}")
        }
        val path = packageDir.resolve(entry.path)
        if (!Files.isRegularFile(path)) {
            return BackupCheck(label, false, "缺少文件：${entry.path}")
        }
        val sealedBytes = Files.readAllBytes(path)
        if (sealedBytes.size.toLong() != entry.bytes) {
            return BackupCheck(label, false, "大小不符：实际 ${sealedBytes.size}B，清单 ${entry.bytes}B（${entry.path}）")
        }
        val plain = if (entry.encrypted) {
            if (key == null) return BackupCheck(label, false, "清单标注加密但未提供口令：${entry.path}")
            try {
                BackupCrypto.open(key, sealedBytes, entry.path)
            } catch (exc: BackupException) {
                return BackupCheck(label, false, exc.message)
            }
        } else {
            sealedBytes
        }
        val actual = BackupCrypto.sha256(plain)
        return BackupCheck(
            label,
            actual == entry.sha256 && plain.size.toLong() == entry.plain_bytes,
            "明文 ${plain.size}B / ${actual.take(16)}…（清单 ${entry.plain_bytes}B / ${entry.sha256.take(16)}…）",
        )
    }

    private fun readPlain(path: Path, key: SecretKeySpec?): ByteArray {
        val bytes = Files.readAllBytes(path)
        return if (key == null) bytes else BackupCrypto.open(key, bytes, path.toString())
    }

    /** 快照内每张登记表的行数与清单一致（规格 801「数据校验值」；恢复后计数核对的基础）。 */
    private fun checkSnapshotTables(
        packageDir: Path,
        manifest: BackupManifest,
        key: SecretKeySpec?,
    ): BackupCheck {
        // 清单路径不可信（D-A-431）：database 项已判失败也仍会走到这里，必须在读取前再守一次
        // D-A-432：同上，真实路径必须仍在包目录内（拒绝经符号链接越界）
        ManifestPathGuard.fsProblem(manifest.database.path, packageDir)?.let {
            return BackupCheck("database.tables", false, "清单路径越界（${it}），未打开快照：${manifest.database.path}")
        }
        val snapshotFile = packageDir.resolve(manifest.database.path)
        val temp = Files.createTempFile("och-backup-verify-", ".sqlite3")
        return try {
            Files.write(temp, readPlain(snapshotFile, key))
            java.sql.DriverManager.getConnection("jdbc:sqlite:${temp.toAbsolutePath()}").use { connection ->
                val integrityOk = connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA integrity_check").use { rs ->
                        rs.next() && rs.getString(1) == "ok"
                    }
                }
                if (!integrityOk) {
                    return BackupCheck("database.integrity", false, "快照 integrity_check 未通过")
                }
                val snapshotVersion = connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_migrations").use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
                if (snapshotVersion != manifest.schema_version) {
                    return BackupCheck(
                        "database.schema_version",
                        false,
                        "快照迁移版本 $snapshotVersion 与清单 ${manifest.schema_version} 不一致",
                    )
                }
                ManifestTableGuard.firstProblem(manifest.tables)?.let {
                    return BackupCheck("database.tables", false, "清单表名不安全，未执行查询：$it")
                }
                val knownTables = ManifestTableGuard.userTables(connection)
                val mismatches = mutableListOf<String>()
                for (table in manifest.tables) {
                    if (table.name !in knownTables) {
                        mismatches.add("${table.name}: 快照中不存在")
                        continue
                    }
                    val actual = connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT COUNT(*) FROM ${table.name}").use { rs ->
                            rs.next()
                            rs.getLong(1)
                        }
                    }
                    if (actual != table.rows) {
                        mismatches.add("${table.name}: 快照 $actual / 清单 ${table.rows}")
                    }
                }
                if (mismatches.isEmpty()) {
                    BackupCheck(
                        "database.tables",
                        true,
                        "integrity_check ok；迁移版本 $snapshotVersion；${manifest.tables.size} 张表行数与清单一致",
                    )
                } else {
                    BackupCheck("database.tables", false, "行数不一致：${mismatches.joinToString("；")}")
                }
            }
        } catch (exc: Exception) {
            BackupCheck("database.tables", false, "快照无法读取：${exc.message}")
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** 未加密包不得含隐私文件（规格 804 / 10.16.5）：包内不得出现 secrets/ 或私钥后缀。 */
    private fun checkNoPrivacyFiles(packageDir: Path): BackupCheck {
        val forbiddenDirNames = setOf("secrets")
        val forbiddenSuffixes = listOf(".pem", ".p12", ".pfx", ".jks", ".keystore", "id_rsa", "id_ed25519")
        val hits = mutableListOf<String>()
        Files.walk(packageDir).use { stream ->
            for (path in stream.toList()) {
                val name = path.fileName.toString()
                if (name in forbiddenDirNames) hits.add(path.toString())
                if (forbiddenSuffixes.any { name.lowercase().endsWith(it) || name.lowercase() == it }) {
                    hits.add(path.toString())
                }
            }
        }
        return BackupCheck(
            "privacy.no_secrets",
            hits.isEmpty(),
            if (hits.isEmpty()) "包内无 secrets/ 与私钥文件" else "包内含隐私文件：${hits.joinToString("；")}",
        )
    }
}
