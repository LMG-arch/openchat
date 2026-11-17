package openchat.backup

import java.nio.file.Path
import java.time.Instant

/**
 * 恢复选项（规格 10.11「恢复与迁移」/ 10.16.4）。
 *
 * 构造即校验：`preRestoreCopies` 是 CFG-55 的值（**至少 1 份，禁止设 0**，D-A-153），
 * 变量名解析留在装配层，模块只接值（D-A-096 / D-A-145 同口径）。
 *
 * @property packageDir 待恢复的备份包目录（必须含 `manifest.json`）
 * @property passphrase 包为加密包时的口令（CFG-58 所指变量的值）
 * @property keyEnvName CFG-58（`OCH_BACKUP_KEY_ENV`）的**值**，即口令来自哪个环境变量名；
 *   恢复前保护备份把它原样写进清单（规格 I.12「变量名进备份、密钥值不进备份」）。
 *   绝不在这里填一个字典未登记的名字：清单里记错变量名等于灾难恢复时指错方向。
 * @property preRestoreCopies CFG-55：恢复前必须已有的保护副本最少份数
 * @property backupOutputDir 保护副本与回滚目录的输出根（CFG-10，必须在数据根之外）
 * @property revokeDeviceSessions 恢复后是否撤销全部活跃设备会话（规格 799，默认 true）
 */
data class RestoreOptions(
    val packageDir: Path,
    val passphrase: String? = null,
    val keyEnvName: String? = null,
    val preRestoreCopies: Int = 1,
    val backupOutputDir: Path,
    val appVersion: String = "0.1.0",
    val revokeDeviceSessions: Boolean = true,
    val clock: () -> Instant = { Instant.now() },
) {
    init {
        // CFG-55：缺失、非正整数或小于 1 时启动失败；禁止设成 0（规格 807）
        require(preRestoreCopies >= 1) {
            "恢复前保护副本最少份数必须 ≥ 1（CFG-55 / 规格 807），当前为 $preRestoreCopies；禁止设为 0"
        }
    }
}

/** 预检项（只看清单与目标环境，不改动任何数据）。 */
data class RestorePreflight(
    /** 清单：格式版本、应用版本、迁移版本、服务器 ID、创建时刻。 */
    val manifest: BackupManifest,
    /** 包内全部载荷字节数（数据库 + 全部媒体块）。 */
    val packageBytes: Long,
    /** 目标数据根所在文件系统的可用字节数。 */
    val usableBytes: Long,
    /** 本次恢复估算需要的字节数（解包 + 切换临时副本 + 保护副本）。 */
    val requiredBytes: Long,
    /** 目标数据根当前已有的保护副本份数。 */
    val existingProtectionCopies: Int,
)

/** 一项恢复后核对结果（规格 808「恢复完成后执行完整性检查、媒体抽查、计数核对」）。 */
data class RestoreCheck(val name: String, val passed: Boolean, val detail: String)

/** 恢复结果。 */
data class RestoreResult(
    val packageDir: Path,
    val dataRoot: Path,
    val preflight: RestorePreflight,
    /** 恢复前自动创建的保护副本目录（`null` 表示没有可用实例可备份，例如空库首装）。 */
    val protectionBackupDir: Path?,
    /** 回滚目录（成功后已清理并置 null；失败时保留路径便于人工取证）。 */
    val rollbackDir: Path?,
    /** 全部核对项（含逐表行数、媒体抽查）。 */
    val checks: List<RestoreCheck>,
    /** 恢复后撤销的设备会话行数。 */
    val revokedDeviceSessions: Int,
    /** 恢复后数据库迁移版本。 */
    val schemaVersion: Int,
) {
    val passed: Boolean get() = checks.isNotEmpty() && checks.all { it.passed }
    val failures: List<RestoreCheck> get() = checks.filter { !it.passed }
}

/** 恢复失败：统一 `OCH-7001`（运维面失败不伪装成业务错误，避免新增错误码，D-A-152）。 */
class RestoreException(
    override val message: String,
    /** 已回滚为 true 表示现有数据未被破坏（规格 807「失败不得覆盖现有数据」）。 */
    val rolledBack: Boolean,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
