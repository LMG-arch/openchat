package openchat.backup

import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.spec.SecretKeySpec

/**
 * 全量可移植备份（规格 10.11；计划书 T-P7-06）。
 *
 * 五步，每一步都是可机械验证的产物，不是声明：
 * 1. **一致性快照**：`SqliteDatabase.createConsistentSnapshot`（`VACUUM INTO`）。规格 790
 *    明确禁止「在服务写入过程中简单复制 SQLite 文件」——复制会拿到撕裂的页；
 * 2. **媒体分块**：逐块流式读（默认 4 MiB，规格 803），每块独立明文摘要，可断点续传；
 * 3. **清单**：版本化 `manifest.json`——应用版本 / 迁移版本 / 服务器 ID / 时间 /
 *    数据校验值 / 媒体校验值（规格 801），外加逐条对应规格「备份范围」的 `scope` 取证；
 * 4. **加密**：CFG-54 开启时 AES-256-GCM 逐文件加密，口令来自 CFG-58 所指变量；
 * 5. **风险审计**：CFG-54 关闭时「显著风险警告（清单元数据 + 返回值）+ 强审计事件
 *    + 清单明确标注未加密」三处同时成立（规格 804 / CFG-54）。
 *
 * **不阻塞全部消息服务**：快照是 SQLite 一致性读（`VACUUM INTO` 不持有全局写锁），
 * 媒体逐块处理、单块常驻内存，整个过程没有「停机」或「全表锁」环节。
 */
class BackupService(
    private val database: SqliteDatabase,
    private val dataRoot: DataRoot = database.dataRoot,
) {
    /**
     * 规格 10.11「备份范围」六条可数据化条款 → 承载它们的表（第 7 条「私钥与第三方凭证」
     * 由配置快照 + 「不进包」约束承担，见 [exclusions]）。
     */
    private val scopeClauses: List<Triple<String, String, List<String>>> = listOf(
        Triple(
            "10.11-范围-1",
            "服务器身份信息、全部账号与资料、账号类型标识、Agent 凭证绑定关系与账号状态",
            listOf(
                "server_identity", "account", "account_profile", "password_credential",
                "agent_credential", "account_presence", "account_remark", "push_token",
                // 设备会话是账号绑定的「设备侧持有凭证」，与 agent_credential / push_token 同类：
                // 必须在取证条款内声明已备份（恢复默认撤销是另一件事，见 exclusions，D-A-209）
                "device_session",
            ),
        ),
        Triple(
            "10.11-范围-2",
            "好友申请、任意主体关系、一对一会话、群会话与群成员角色",
            listOf(
                "relation", "relation_request", "relation_block",
                "conversation", "group_conversation", "group_member",
            ),
        ),
        Triple(
            "10.11-范围-3",
            "消息、引用与撤回状态、删除标记、已读位置、媒体、语音转写和来源 source 标注",
            listOf(
                "message", "message_recall", "message_tombstone", "message_read_position",
                "message_media_ref", "media_asset", "media_transcription",
            ),
        ),
        Triple(
            "10.11-范围-4",
            "动态、受众快照、评论、点赞、举报和必要内容处置记录",
            listOf(
                "moment", "moment_audience", "moment_comment", "moment_like",
                "moment_media", "moment_draft", "report", "moderation_action",
                "governance_account_ban",
            ),
        ),
        Triple(
            "10.11-范围-5",
            "开放接口配置、Webhook 订阅、WebSocket 配置、自助注册配置、未投递事件和待投递队列",
            listOf(
                "agent_subscription", "event", "event_delivery", "self_registration",
                "registration_invite", "registration_source_ban", "write_idempotency",
                "api_request", "server_sequence",
            ),
        ),
        Triple(
            "10.11-范围-6",
            "用户设置、主题、服务器配置、审计和用量数据",
            listOf(
                "theme_definition", "backup_manifest",
                "account_deletion", "account_deletion_confirmation",
            ),
        ),
    )

    /** 规格 796：这些内容不随包备份，或随快照保存但恢复流程默认撤销。 */
    private val exclusions: List<BackupExclusion> = listOf(
        BackupExclusion("media/thumbs/", "可重建缩略图，不属于必须恢复的数据（规格 796），恢复后按需重建"),
        BackupExclusion("tmp/", "临时缓存；数据根启动时会清空（规格 10.16.3），不得当作正式数据备份"),
        BackupExclusion("cache/", "临时缓存，不属于必须恢复的数据（规格 796）"),
        BackupExclusion("logs/", "运行日志，不属于备份范围；隐私数据保留按 CFG-57 单独治理"),
        BackupExclusion(
            "secrets/ 与身份私钥、第三方服务凭证值",
            "数据根内禁止存在 secrets/（规格 10.16.1）；备份包不含任何私钥或凭证值，" +
                "配置快照只记录变量名（CFG-58），未加密包也因此不含隐私文件",
        ),
        BackupExclusion(
            "活跃设备会话（device_session）",
            "随一致性快照保存以保持库完整，但恢复流程默认撤销并要求重新登录（规格 796 / 799）",
        ),
        BackupExclusion(
            "活跃推送令牌（push_token）",
            "随一致性快照保存以保持库完整，但恢复流程与设备会话同口径默认撤销——" +
                "否则备份恢复到另一实例后，旧设备的系统通知通道仍然活跃（D-A-207）",
        ),
    )

    fun createBackup(options: BackupOptions): BackupResult {
        val createdAt = options.clock()
        val packageDir = options.resumePackage ?: options.outputDir.resolve(
            "openchat-backup-" + BackupClock.stamp(createdAt),
        )
        // CFG-10：备份输出目录必须在数据根目录之外（否则备份会把自己套进去，且可能写满源分区）
        if (dataRoot.isInsideRoot(packageDir)) {
            throw BackupException(
                "OCH-7001",
                "备份输出目录必须位于数据根目录之外（CFG-10 / 规格 10.16.5）：$packageDir 在 " +
                    "OCH_DATA_DIR=${dataRoot.path} 之内；请把备份输出目录指到数据根之外的空目录",
            )
        }
        val resume = options.resumePackage != null
        if (resume && !Files.isDirectory(packageDir)) {
            throw BackupException("OCH-7001", "断点续传目标包不存在：$packageDir")
        }
        // 续传：沿用中断包的备份 ID 与加密盐，否则新旧块用不同密钥派生，已写块全部判为不可复用
        // （规格 803 断点续传会退化成整包重写）。清单缺失（真正的「写到一半」）时按新包处理。
        val previous: BackupManifest? = if (resume) {
            try {
                readManifestOf(packageDir)
            } catch (_: BackupException) {
                null
            }
        } else {
            null
        }
        val serverId = readServerId()
        if (serverId.isEmpty()) {
            // 规格 801：清单必须带服务器 ID；没有身份就没有「可移植备份」这件事。
            // 在任何写盘动作之前拒绝，避免留下无意义的半成品包。
            throw BackupException(
                "OCH-7001",
                "备份失败：数据库内没有稳定服务器身份（server_identity 为空），无法生成可移植备份清单",
            )
        }
        Files.createDirectories(packageDir)
        val dataDir = Files.createDirectories(packageDir.resolve("data"))
        // 包内媒体根是 `media/`；`mediaSources()` 的相对路径已含 `originals/` 前缀，
        // 这里不能再指向 `media/originals`，否则包内会多一层 `originals/originals/`，
        // 清单路径与实际落盘路径分离（读块时 NoSuchFile）。
        val mediaDir = Files.createDirectories(packageDir.resolve("media/originals")).parent
        val configDir = Files.createDirectories(packageDir.resolve("config"))
        val auditDir = Files.createDirectories(packageDir.resolve("audit"))

        // 续传时上一包残留的快照文件会触发持久层的「拒绝覆盖」守卫（H22），
        // 它只针对同一文件名重复写；先清掉本包自己的旧快照，再生成新的。
        if (resume) clearPreviousSnapshots(dataDir)

        val warnings = mutableListOf<String>()
        val salt = when {
            !options.encryptionEnabled -> null
            previous?.encryption?.enabled == true -> previous.encryption.salt_base64 ?: BackupCrypto.newSalt()
            else -> BackupCrypto.newSalt()
        }
        val key: SecretKeySpec? =
            if (options.encryptionEnabled) BackupCrypto.deriveKey(options.passphrase!!, salt!!) else null

        // ---- 1) 一致性快照（不是文件复制）----
        val snapshot = database.createConsistentSnapshot(dataDir)
        val databaseEntry = sealSnapshot(snapshot.file, "data/" + snapshot.file.fileName, key)

        // ---- 2) 媒体分块（逐块流式 + 断点续传）----
        val contentTypeByKey = mediaContentTypes()
        val mediaEntries = mutableListOf<BackupMediaEntry>()
        var written = 0
        var skipped = 0
        for ((relative, source) in mediaSources()) {
            val outcome = chunkMedia(
                source = source,
                packageMediaDir = mediaDir,
                relative = relative,
                key = key,
                chunkBytes = options.chunkBytes,
            )
            written += outcome.second.count { !it.reused }
            skipped += outcome.second.count { it.reused }
            mediaEntries.add(outcome.first.copy(content_type = contentTypeByKey[relative]))
        }

        // ---- 3) 配置快照（只含变量名与非敏感值）----
        val configEntries = configSnapshot()
        Files.writeString(
            configDir.resolve("settings.json"),
            BackupManifest.json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(BackupConfigEntry.serializer()),
                configEntries,
            ),
        )

        // ---- 4) 未加密风险：显著警告 + 强审计 + 清单标注（规格 804 / CFG-54）----
        val encryption = if (options.encryptionEnabled) {
            BackupEncryption(
                enabled = true,
                algorithm = BackupCrypto.ALGORITHM,
                kdf = BackupCrypto.KDF,
                kdf_iterations = BackupCrypto.KDF_ITERATIONS,
                salt_base64 = salt,
                key_env_name = options.keyEnvName,
            )
        } else {
            val warning = "本备份未加密：包含账号、消息、媒体、审计等全部明文数据，" +
                "任何取得该目录的人都能读取；不得通过任何渠道分发或上传。"
            warnings.add(warning)
            writeUnencryptedAudit(auditDir, createdAt)
            BackupEncryption(enabled = false, risk_warning = warning)
        }

        val tableCounts = tableCounts()
        val manifest = BackupManifest(
            backup_id = UuidV7.generate(),
            app_version = options.appVersion,
            schema_version = snapshot.schemaVersion,
            server_id = serverId,
            created_at = BackupClock.iso(createdAt),
            encryption = encryption,
            database = databaseEntry,
            media = mediaEntries,
            scope = scopeEvidence(tableCounts),
            excluded = exclusions,
            tables = tableCounts,
            config = configEntries,
            warnings = warnings.toList(),
        )
        val manifestPath = packageDir.resolve("manifest.json")
        Files.writeString(manifestPath, BackupManifest.json.encodeToString(BackupManifest.serializer(), manifest))

        // ---- 5) 备份历史落库（M002 backup_manifest：清单、范围、校验值、加密信息）----
        recordManifestRow(manifest)

        return BackupResult(
            packageDir = packageDir,
            manifestPath = manifestPath,
            manifest = manifest,
            warnings = warnings.toList(),
            mediaChunksWritten = written,
            mediaChunksSkipped = skipped,
        )
    }

    /** 读回清单（恢复侧与验证器的入口；不猜包内结构）。 */
    fun readManifest(packageDir: Path): BackupManifest = readManifestOf(packageDir)

    /**
     * 续传前清掉本包内上一轮的数据库快照文件。
     *
     * `createConsistentSnapshot` 的「拒绝覆盖已存在文件」（H22）守的是**同一文件名**重复写，
     * 而快照文件名含时间戳，续传时并不冲突——但它会一份份堆积。续传语义是「同一个包只保留
     * 一份当前快照」，因此显式清掉同类文件（只删本包 `data/` 下的 `openchat-snapshot-*`）。
     */
    private fun clearPreviousSnapshots(dataDir: Path) {
        if (!Files.isDirectory(dataDir)) return
        Files.list(dataDir).use { stream ->
            stream.toList()
                .filter { Files.isRegularFile(it) }
                .filter { it.fileName.toString().startsWith("openchat-snapshot-") }
                .forEach { Files.deleteIfExists(it) }
        }
    }

    // ------------- 快照 -------------

    private fun sealSnapshot(file: Path, relativePath: String, key: SecretKeySpec?): BackupFile {
        val plainBytes = Files.readAllBytes(file)
        val plainSha = BackupCrypto.sha256(plainBytes)
        return if (key == null) {
            BackupFile(
                path = relativePath,
                bytes = Files.size(file),
                sha256 = plainSha,
                plain_bytes = plainBytes.size.toLong(),
            )
        } else {
            val sealed = BackupCrypto.seal(key, plainBytes)
            Files.write(file, sealed, StandardOpenOption.TRUNCATE_EXISTING)
            BackupFile(
                path = relativePath,
                bytes = Files.size(file),
                sha256 = plainSha,
                plain_bytes = plainBytes.size.toLong(),
                encrypted = true,
            )
        }
    }

    // ------------- 媒体 -------------

    /** 待备份媒体：`media/originals/` 下的全部普通文件（storage_key = `originals/<media_id>`）。 */
    private fun mediaSources(): List<Pair<String, Path>> {
        val originals = dataRoot.mediaDir.resolve("originals")
        // D-A-434：`Files.isDirectory` / `Files.walk` / `Files.isRegularFile` / 读取默认跟随符号链接。
        // 若 originals 或其中任一条目是指向数据根之外的符号链接，备份会把数据根外文件读入包中，
        // 破坏「备份包只含本实例媒体」的不变式。fail-closed：中止备份，不产出缺媒体的「看似成功」包。
        if (Files.isSymbolicLink(originals)) {
            throw BackupException(
                "OCH-7001",
                "数据根媒体目录为符号链接，已停止备份以避免读取数据根之外的文件：$originals",
            )
        }
        if (!Files.isDirectory(originals)) return emptyList()
        val result = mutableListOf<Pair<String, Path>>()
        Files.walk(originals).use { stream ->
            for (file in stream.toList()) {
                if (Files.isSymbolicLink(file)) {
                    throw BackupException(
                        "OCH-7001",
                        "媒体目录包含符号链接，已停止备份以避免读取数据根之外的文件：$file",
                    )
                }
                if (!Files.isRegularFile(file)) continue
                val relative = "originals/" + originals.relativize(file).toString().replace('\\', '/')
                result.add(Pair(relative, file))
            }
        }
        return result.sortedBy { it.first }
    }

    private fun mediaContentTypes(): Map<String, String> {
        val result = mutableMapOf<String, String>()
        try {
            database.connection.createStatement().use { statement ->
                statement.executeQuery("SELECT storage_key, media_type, format FROM media_asset").use { rs ->
                    while (rs.next()) {
                        val key = rs.getString(1).removePrefix("media/")
                        result[key] = "${rs.getString(2)}/${rs.getString(3)}"
                    }
                }
            }
        } catch (_: Exception) {
            // 媒体表缺失或查询失败不阻断备份：content_type 只是恢复后抽查的辅助信息
        }
        return result
    }

    private data class ChunkOutcome(val entry: BackupMediaEntry, val chunks: List<ChunkState>)
    private data class ChunkState(val file: BackupFile, val reused: Boolean)

    /**
     * 分块 + 断点续传（规格 803）。
     *
     * 续传判定用**明文摘要**：已存在的块能被解开（或不加密时直接读）且 sha256 与本次从源
     * 文件重新算出的块摘要一致 → 跳过写入。这样「上次中断留下的块」与「本次应生成的块」
     * 用同一判据比较，不依赖文件时间戳、顺序或包内位置。
     */
    private fun chunkMedia(
        source: Path,
        packageMediaDir: Path,
        relative: String,
        key: SecretKeySpec?,
        chunkBytes: Int,
    ): Pair<BackupMediaEntry, List<ChunkState>> {
        val fileDigest = MessageDigest.getInstance("SHA-256")
        var fileBytes = 0L
        val states = mutableListOf<ChunkState>()
        // 保留相对结构：包内 `media/originals/<media_id>.chunkNNNN`
        val parent = Files.createDirectories(packageMediaDir.resolve(relative).parent)
        Files.newInputStream(source).use { input ->
            val buffer = ByteArray(chunkBytes)
            var index = 1
            while (true) {
                val read = input.readNBytes(buffer, 0, chunkBytes)
                if (read <= 0) break
                val chunk = buffer.copyOf(read)
                fileDigest.update(chunk, 0, read)
                fileBytes += read
                val chunkName = source.fileName.toString() + ".chunk%04d".format(index)
                val target = parent.resolve(chunkName)
                val plainSha = BackupCrypto.sha256(chunk)
                val relativePath = "media/" + packageMediaDir.relativize(target).toString().replace('\\', '/')
                val reused = existingChunkMatches(target, chunk, plainSha, key, relativePath)
                if (!reused) {
                    if (key == null) {
                        Files.write(target, chunk)
                    } else {
                        Files.write(target, BackupCrypto.seal(key, chunk))
                    }
                }
                states.add(
                    ChunkState(
                        file = BackupFile(
                            path = relativePath,
                            bytes = Files.size(target),
                            sha256 = plainSha,
                            plain_bytes = chunk.size.toLong(),
                            encrypted = key != null,
                        ),
                        reused = reused,
                    ),
                )
                index++
            }
        }
        return BackupMediaEntry(
            path = relative,
            bytes = fileBytes,
            sha256 = fileDigest.digest().joinToString("") { "%02x".format(it) },
            chunks = states.map { it.file },
        ) to states
    }

    private fun existingChunkMatches(
        target: Path,
        plainChunk: ByteArray,
        plainSha: String,
        key: SecretKeySpec?,
        relativePath: String,
    ): Boolean {
        if (!Files.isRegularFile(target)) return false
        return if (key == null) {
            BackupCrypto.sha256OfFile(target) == plainSha
        } else {
            // 加密块：解开后与本次明文块逐字节比较（GCM 认证失败即视为不可复用，重写）
            val opened = try {
                BackupCrypto.open(key, Files.readAllBytes(target), relativePath)
            } catch (_: BackupException) {
                return false
            }
            opened.contentEquals(plainChunk)
        }
    }

    // ------------- 清单辅助 -------------

    private fun configSnapshot(): List<BackupConfigEntry> {
        val sensitiveTokens = listOf("KEY", "SECRET", "PASSWORD", "TOKEN", "CREDENTIAL")
        return System.getenv().entries
            .filter { it.key.startsWith("OCH_") }
            .sortedBy { it.key }
            .map { (name, value) ->
                val sensitive = sensitiveTokens.any { name.uppercase().contains(it) }
                BackupConfigEntry(name = name, value = if (sensitive) null else value, sensitive = sensitive)
            }
    }

    private fun readServerId(): String =
        try {
            database.connection.createStatement().use { statement ->
                statement.executeQuery("SELECT server_id FROM server_identity WHERE id = 1").use { rs ->
                    if (rs.next()) rs.getString(1) else ""
                }
            }
        } catch (_: Exception) {
            ""
        }

    private fun existingTables(): Set<String> {
        val existing = mutableSetOf<String>()
        database.connection.createStatement().use { statement ->
            statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rs ->
                while (rs.next()) existing.add(rs.getString(1))
            }
        }
        return existing
    }

    private fun tableCounts(): List<BackupTableCount> {
        val existing = existingTables()
        return scopeClauses.flatMap { it.third }.distinct().sorted()
            .filter { it in existing }
            .map { table ->
                database.connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT COUNT(*) FROM $table").use { rs ->
                        rs.next()
                        BackupTableCount(name = table, rows = rs.getLong(1))
                    }
                }
            }
    }

    /** 规格 10.11 六条数据条款的取证：每条列出承载表与行数合计（空表也如实登记）。 */
    private fun scopeEvidence(counts: List<BackupTableCount>): List<BackupScopeEntry> {
        val byName = counts.associateBy { it.name }
        return scopeClauses.map { (clause, requirement, tables) ->
            val present = tables.filter { byName.containsKey(it) }
            BackupScopeEntry(
                clause = clause,
                requirement = requirement,
                tables = present,
                rows = present.sumOf { byName.getValue(it).rows },
            )
        }
    }

    /** 写 `backup_manifest` 一行：备份历史可追溯（M002；`source='admin'` 是运维动作）。 */
    private fun recordManifestRow(manifest: BackupManifest) {
        val scopeJson = BackupManifest.json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(BackupScopeEntry.serializer()),
            manifest.scope,
        )
        val checksumsJson = BackupManifest.json.encodeToString(
            ktx(BackupTableCount.serializer()),
            manifest.tables,
        )
        val encryptionJson = BackupManifest.json.encodeToString(BackupEncryption.serializer(), manifest.encryption)
        val now = manifest.created_at
        database.transaction { connection ->
            connection.prepareStatement(
                "INSERT INTO backup_manifest (backup_id, format_version, server_id, migration_version, " +
                    "scope, checksums, encryption_info, created_at, updated_at, row_version, source, " +
                    "credential_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 'admin', NULL)",
            ).use { statement ->
                statement.setString(1, manifest.backup_id)
                statement.setInt(2, manifest.format_version)
                statement.setString(3, manifest.server_id)
                statement.setInt(4, manifest.schema_version)
                statement.setString(5, scopeJson)
                statement.setString(6, checksumsJson)
                statement.setString(7, encryptionJson)
                statement.setString(8, now)
                statement.setString(9, now)
                statement.executeUpdate()
            }
        }
    }

    private fun <T> ktx(serializer: kotlinx.serialization.KSerializer<T>) =
        kotlinx.serialization.builtins.ListSerializer(serializer)

    /** 未加密备份的强审计（CFG-54「关闭时必须记录一次强审计事件」）：包内 + 数据根各一份。 */
    private fun writeUnencryptedAudit(packageAuditDir: Path, at: Instant) {
        val line = """{"event":"backup.unencrypted","at":"${BackupClock.iso(at)}",""" +
            """"severity":"high","source":"admin",""" +
            """"detail":"备份加密已关闭（CFG-54），备份包内含账号、消息、媒体与审计的全部明文数据"}""" + "\n"
        Files.writeString(
            packageAuditDir.resolve("backup-audit.jsonl"),
            line,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
        )
        val rootAudit = dataRoot.path.resolve("audit")
        if (Files.isDirectory(rootAudit)) {
            Files.writeString(
                rootAudit.resolve("backup-audit.jsonl"),
                line,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )
        }
    }

    companion object {
        /** 清单文件名的唯一常量：创建与读取共用，避免两侧写死字符串后漂移。 */
        const val MANIFEST_FILE_NAME: String = "manifest.json"

        /** 只读清单（无实例依赖，验证器与恢复流程可直接用）。 */
        fun readManifestOf(packageDir: Path): BackupManifest {
            val path = packageDir.resolve(MANIFEST_FILE_NAME)
            if (!Files.isRegularFile(path)) {
                throw BackupException("OCH-7001", "备份包缺少 $MANIFEST_FILE_NAME：$packageDir")
            }
            return try {
                BackupManifest.json.decodeFromString(BackupManifest.serializer(), Files.readString(path))
            } catch (exc: Exception) {
                throw BackupException("OCH-7001", "备份清单无法解析：$path", exc)
            }
        }
    }
}
