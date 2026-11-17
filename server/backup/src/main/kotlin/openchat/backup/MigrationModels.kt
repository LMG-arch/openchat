package openchat.backup

import java.nio.file.Path

/**
 * 保留服务器身份的跨平台迁移（计划书 7.8 T-P7-08 / 规格 10.11「恢复与迁移」/ AC-29）。
 *
 * 首版的口径来自规格 808：**只支持保留原服务器身份的搬迁**，不支持生成新身份克隆、
 * 不支持跨服合并（10.6 单实例边界）。因此向导的全部自由度只有三处：
 * ① 恢复到哪个数据根；② Agent 凭证怎么处理；③ 原实例何时退役。
 */

/**
 * 恢复后 Agent 凭证的处理方式（规格 799「Agent 凭证是否保留、轮换或全部冻结由恢复向导明确选择」）。
 *
 * 没有隐式缺省：调用方必须显式给出，避免「忘了选」被当成「保留」而静默留下可用凭证。
 */
enum class AgentCredentialPolicy {
    /** 保留：完全不改动（`revoked_at` / `disabled_at` / `token_hash` 均不变）。 */
    RETAIN,

    /** 轮换：每条未吊销且未停用的凭证换新值，旧值立即失效（`OCH-2004` 语义），新明文只在本次结果里出现一次。 */
    ROTATE,

    /** 全部冻结：未吊销凭证置 `disabled_at`，可再启用（与吊销 `revoked_at` 区分，吊销不可逆）。 */
    FREEZE,
}

data class MigrationOptions(
    /** 保留服务器身份的备份包目录。 */
    val packageDir: Path,
    /** 包为加密包时的口令（CFG-58 所指变量的值）。 */
    val passphrase: String? = null,
    /** CFG-58（`OCH_BACKUP_KEY_ENV`）的值：口令来自哪个环境变量名，原样写进保护备份清单。 */
    val keyEnvName: String? = null,
    /** 目标实例的数据根（搬迁落地位置）。 */
    val targetDataRoot: Path,
    /** 原实例的数据根（用于退役与「原实例是否仍活跃」判定；纯新机器上迁移时为 null）。 */
    val sourceDataRoot: Path? = null,
    /** 保护副本输出目录（CFG-10，必须在目标数据根之外）。 */
    val backupOutputDir: Path,
    /** CFG-55 恢复前保护副本最少份数（禁止 0）。 */
    val preRestoreCopies: Int = 1,
    /** Agent 凭证三选（规格 799，必须显式给出）。 */
    val agentCredentialPolicy: AgentCredentialPolicy,
    /** 服务器身份认领目录（同机多实例共享；默认系统临时目录，见 `IdentityClaimRegistry`）。 */
    val claimsDir: Path? = null,
    /** 是否在恢复成功后立刻把原实例标记退役（规格 807「原实例必须永久停用」）。 */
    val retireSource: Boolean = true,
    val appVersion: String = "0.1.0",
) {
    init {
        require(preRestoreCopies >= 1) {
            "恢复前保护副本最少份数必须 ≥ 1（CFG-55 / 规格 807），当前为 $preRestoreCopies；禁止设为 0"
        }
    }
}

/** 一项迁移预检结果。 */
data class MigrationCheck(val name: String, val passed: Boolean, val detail: String)

/** 预检计划（只读结论；不通过时 [blockers] 列出全部原因，一次列全不挤牙膏）。 */
data class MigrationPlan(
    val packageServerId: String,
    val packageSchemaVersion: Int,
    val targetServerId: String?,
    val existingTargetIdentity: Boolean,
    val sourceInstanceActive: Boolean,
    val checks: List<MigrationCheck>,
) {
    val passed: Boolean get() = checks.all { it.passed }
    val blockers: List<String> get() = checks.filter { !it.passed }.map { "${it.name}：${it.detail}" }
}

/** 迁移结果。 */
data class MigrationResult(
    val plan: MigrationPlan,
    val restore: RestoreResult,
    /** 按三选处理后的 Agent 凭证计数：轮换条数 / 冻结条数（`RETAIN` 时两者均为 0）。 */
    val rotatedCredentials: Int,
    val frozenCredentials: Int,
    /** 轮换产生的新凭证明文（**只在本次返回中出现一次**，不落盘、不写日志，规格 799 / H23）。 */
    val rotatedCredentialTokens: List<String>,
    /** 原实例退役墓碑文件（未退役时为 null）。 */
    val retirementMarker: Path?,
)

/**
 * 保留身份迁移的失败。与恢复同用平台码 `OCH-7005`（服务器身份不可用 / 冲突）或 `OCH-7001`，
 * 消息点明具体环节（D-A-152：不靠错误码区分环节）。
 */
class MigrationException(
    message: String,
    /** 失败发生在破坏性动作之后并为复原而回滚时 true。 */
    val rolledBack: Boolean = false,
    /** 原实例是否已被退役（退役后不可再服务，属不可撤销动作）。 */
    val sourceRetired: Boolean = false,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
