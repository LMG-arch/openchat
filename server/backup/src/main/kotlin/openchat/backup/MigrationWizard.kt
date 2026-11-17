package openchat.backup

import openchat.persistence.DataRoot
import openchat.persistence.IdentityClaimRegistry
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * 保留服务器身份的迁移向导（计划书 7.8 T-P7-08 / 规格 10.11「恢复与迁移」/ AC-29 / D-A-155）。
 *
 * 向导只做三件事，且顺序固定：
 * 1. **预检**（只读）：包内 `server_id` 与目标身份是否相容 → 原实例是否仍活跃 → 包内迁移版本
 *    与目标程序是否相容 → 原实例是否已退役；
 * 2. **恢复**（复用 [RestoreService] 七步：预检 / 保护备份 / 暂存 / 切换 / 撤销设备会话 / 核对 / 回滚）；
 * 3. **收尾**：按三选处理 Agent 凭证（规格 799）→ 退役原实例（规格 807「原实例必须永久停用」）。
 *
 * 首版边界（规格 808）：只支持保留原服务器身份；不生成新身份、不做跨服合并。
 */
class MigrationWizard {

    /**
     * 预检（只读，不改动任何数据）。预检结论一次列全，调用方可据此决定是否继续。
     *
     * @param targetRoot 目标数据根
     * @param options 迁移选项
     */
    fun plan(options: MigrationOptions, targetRoot: DataRoot): MigrationPlan {
        val manifest = BackupService.readManifestOf(options.packageDir)
        val checks = mutableListOf<MigrationCheck>()

        // ① 目标根是否已有身份；有则必须与包内 server_id 相同（不换身份、不合并，规格 808 / 10.6）
        val targetIdentity = readIdentity(targetRoot)
        checks += if (targetIdentity == null) {
            MigrationCheck(
                "target_identity",
                true,
                "目标数据根尚无服务器身份，恢复后将承接包内身份 ${manifest.server_id}",
            )
        } else {
            MigrationCheck(
                "target_identity",
                targetIdentity == manifest.server_id,
                if (targetIdentity == manifest.server_id) {
                    "目标数据根已是同一身份 ${targetIdentity}（保身份搬迁）"
                } else {
                    "目标数据根身份为 $targetIdentity，与包内 ${manifest.server_id} 不同：" +
                        "首版只支持保留原服务器身份的搬迁，禁止换成新身份克隆（规格 808）"
                },
            )
        }

        // ② 包不得位于目标数据根之内（同一根上「恢复自己」等于把包挪进被替换的区域）
        val packageInsideTarget = targetRoot.isInsideRoot(options.packageDir)
        checks += MigrationCheck(
            "package_outside_target_root",
            !packageInsideTarget,
            if (packageInsideTarget) {
                "备份包目录位于目标数据根之内：${options.packageDir}；请把包放在数据根之外再迁移"
            } else {
                "备份包在目标数据根之外：${options.packageDir}"
            },
        )

        // ③ 原实例是否仍活跃（同机以认领锁判定；跨机由「原实例必须先停用」的运维约束承担）
        val sourceActive = options.sourceDataRoot?.let { sourceRoot ->
            val identity = readIdentity(DataRoot.of(sourceRoot, resolvedFrom = "migration.source"))
            if (identity == null) {
                false
            } else {
                claimHeld(options, identity)
            }
        } ?: false
        checks += MigrationCheck(
            "source_instance_stopped",
            !sourceActive,
            if (sourceActive) {
                "原实例仍在运行（服务器 ID 认领锁被占用）：保留身份的迁移必须先停用原实例（规格 807）"
            } else {
                "原实例未在运行或未提供原数据根，可安全迁移"
            },
        )

        // ④ 版本相容（与恢复同一判据，D-A-150：包高于程序拒绝，低于程序允许自动前进）
        val latest = openLatestSchemaVersion()
        checks += MigrationCheck(
            "schema_version",
            manifest.schema_version <= latest,
            if (manifest.schema_version <= latest) {
                "包内迁移版本 ${manifest.schema_version}，当前程序支持至 $latest"
            } else {
                "包内迁移版本 ${manifest.schema_version} 高于当前程序支持的 $latest：请先升级程序（旧程序写新库会破坏数据）"
            },
        )

        // ⑤ 目标数据根之外落保护副本（CFG-10）
        val inside = targetRoot.isInsideRoot(options.backupOutputDir)
        checks += MigrationCheck(
            "protection_backup_outside_root",
            !inside,
            if (inside) {
                "保护副本目录位于目标数据根之内：${options.backupOutputDir}（CFG-10 要求根目录之外）"
            } else {
                "保护副本目录在目标数据根之外：${options.backupOutputDir}"
            },
        )

        // ⑥ CFG-55 副本份数（构造已挡 0，这里再挡一次供向导如实展示）
        checks += MigrationCheck(
            "pre_restore_copies",
            options.preRestoreCopies >= 1,
            "恢复前保护副本最少份数 = ${options.preRestoreCopies}（CFG-55，禁止 0）",
        )

        return MigrationPlan(
            packageServerId = manifest.server_id,
            packageSchemaVersion = manifest.schema_version,
            targetServerId = targetIdentity,
            existingTargetIdentity = targetIdentity != null,
            sourceInstanceActive = sourceActive,
            checks = checks,
        )
    }

    /**
     * 执行迁移：预检 → 恢复（复用 [RestoreService] 七步）→ 凭证三选 → 退役原实例。
     *
     * @param current 目标数据根当前实例的连接（可为 null，首装迁移时无既有实例）
     */
    fun migrate(options: MigrationOptions, current: SqliteDatabase? = null): MigrationResult {
        val targetRoot = DataRoot.of(options.targetDataRoot, resolvedFrom = "migration.target")
        val plan = plan(options, targetRoot)
        if (!plan.passed) {
            throw MigrationException(
                "迁移预检未通过，未改动任何数据：" + plan.blockers.joinToString("；"),
                rolledBack = false,
            )
        }

        // 原数据根若仍被本进程持有连接，必须先关闭（保留身份的迁移要求原实例停用，规格 798 / 807）
        if (options.sourceDataRoot != null && current != null) {
            throw MigrationException(
                "目标数据根已有打开中的实例连接：保留身份的迁移必须由独立的新实例执行（规格 807）",
                rolledBack = false,
            )
        }

        val restore = RestoreService(targetRoot).restore(
            RestoreOptions(
                packageDir = options.packageDir,
                passphrase = options.passphrase,
                keyEnvName = options.keyEnvName,
                preRestoreCopies = options.preRestoreCopies,
                backupOutputDir = options.backupOutputDir,
                appVersion = options.appVersion,
                // 规格 799：设备会话默认撤销在恢复步骤内完成（AC-28 已由 T-P7-07 承担）
                revokeDeviceSessions = true,
            ),
            current = current,
        )

        // ---- 凭证三选 + 退役：两件事都在恢复成功之后，且各自开事务 ----
        val credentialOutcome = applyCredentialPolicy(targetRoot, options.agentCredentialPolicy)
        val marker = if (options.retireSource && options.sourceDataRoot != null) {
            retire(DataRoot.of(options.sourceDataRoot, resolvedFrom = "migration.source"), plan.packageServerId)
        } else {
            null
        }
        return MigrationResult(
            plan = plan,
            restore = restore,
            rotatedCredentials = credentialOutcome.rotated,
            frozenCredentials = credentialOutcome.frozen,
            rotatedCredentialTokens = credentialOutcome.tokens,
            retirementMarker = marker,
        )
    }

    // ---------------- 内部实现 ----------------

    private data class CredentialOutcome(
        val rotated: Int,
        val frozen: Int,
        val tokens: List<String>,
    )

    private fun applyCredentialPolicy(root: DataRoot, policy: AgentCredentialPolicy): CredentialOutcome {
        SqliteDatabase.open(root).use { db ->
            return db.transaction { conn ->
                val now = UtcClock.now()
                when (policy) {
                    AgentCredentialPolicy.RETAIN -> CredentialOutcome(0, 0, emptyList())
                    AgentCredentialPolicy.FREEZE -> {
                        val frozen = conn.prepareStatement(
                            "UPDATE agent_credential SET disabled_at = ?, updated_at = ?, " +
                                "row_version = row_version + 1 " +
                                "WHERE revoked_at IS NULL AND disabled_at IS NULL",
                        ).use { statement ->
                            statement.setString(1, now)
                            statement.setString(2, now)
                            statement.executeUpdate()
                        }
                        CredentialOutcome(0, frozen, emptyList())
                    }
                    AgentCredentialPolicy.ROTATE -> {
                        val ids = conn.prepareStatement(
                            "SELECT credential_id FROM agent_credential " +
                                "WHERE revoked_at IS NULL AND disabled_at IS NULL " +
                                "ORDER BY credential_id",
                        ).use { statement ->
                            statement.executeQuery().use { rs ->
                                buildList { while (rs.next()) add(rs.getString(1)) }
                            }
                        }
                        val tokens = mutableListOf<String>()
                        for (id in ids) {
                            val token = newToken()
                            conn.prepareStatement(
                                "UPDATE agent_credential SET token_hash = ?, previous_token_hash = token_hash, " +
                                    "updated_at = ?, row_version = row_version + 1 WHERE credential_id = ?",
                            ).use { statement ->
                                statement.setString(1, sha256Hex(token))
                                statement.setString(2, now)
                                statement.setString(3, id)
                                statement.executeUpdate()
                            }
                            tokens += token
                        }
                        CredentialOutcome(tokens.size, 0, tokens)
                    }
                }
            }
        }
    }

    /**
     * 原实例永久停用（规格 807 / 规格 1337「全量迁移保留原稳定服务器 ID 并要求原实例永久停用」）。
     *
     * 两条痕迹：① `server_identity.status = 'retired'`（重启时 [openchat.server.ServerIdentityBootstrap]
     * 的退役守卫会拒绝启动）；② `<原根>/manifests/identity-retired.json` 墓碑文件（人可读取证）。
     */
    private fun retire(sourceRoot: DataRoot, serverId: String): Path {
        SqliteDatabase.open(sourceRoot).use { db ->
            db.transaction { conn ->
                conn.prepareStatement(
                    "UPDATE server_identity SET status = 'retired', updated_at = ?, " +
                        "row_version = row_version + 1 WHERE id = 1 AND status = 'active'",
                ).use { statement ->
                    statement.setString(1, UtcClock.now())
                    statement.executeUpdate()
                }
            }
        }
        val marker = sourceRoot.path.resolve("manifests").resolve("identity-retired.json")
        Files.createDirectories(marker.parent)
        Files.writeString(
            marker,
            """{"server_id":"$serverId","retired_at":"${UtcClock.now()}",""" +
                """"reason":"保留服务器身份的迁移：原实例必须永久停用（规格 807 / AC-29）"}""",
            Charsets.UTF_8,
        )
        return marker
    }

    private fun claimHeld(options: MigrationOptions, serverId: String): Boolean {
        val registry = options.claimsDir?.let { IdentityClaimRegistry(it) }
            ?: IdentityClaimRegistry.claimRegistry()
        return runCatching {
            registry.claim(serverId, DataRoot.of(options.sourceDataRoot!!, resolvedFrom = "migration.source"))
                .use { false }
        }.getOrElse { true }
    }

    private fun readIdentity(root: DataRoot): String? {
        if (!Files.isRegularFile(root.dbFile)) return null
        return runCatching {
            SqliteDatabase.open(root).use { db ->
                db.connection.prepareStatement(
                    "SELECT server_id FROM server_identity WHERE id = 1",
                ).use { statement ->
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                }
            }
        }.getOrNull()
    }

    private fun openLatestSchemaVersion(): Int =
        openchat.persistence.MigrationRegistry.embedded().latestVersion

    private fun newToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return "och_agent_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
