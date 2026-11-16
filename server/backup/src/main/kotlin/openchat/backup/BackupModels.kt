package openchat.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * 备份包模型（规格 10.11「备份格式与安全」，行 801）。
 *
 * 清单是**唯一入口**：恢复侧只读 `manifest.json`，不猜包内结构。所有校验值都在清单里，
 * 因此「包是否完整」是纯数据判据，不需要恢复失败后才发现。
 */
@Serializable
data class BackupManifest(
    /** 包格式版本（本模块自有的清单结构版本，不是契约版本）。 */
    val format_version: Int = FORMAT_VERSION,
    /** 备份 ID（UUID v7，与 `backup_manifest.backup_id` 同源，手册 2.9）。 */
    val backup_id: String,
    /** 应用版本（服务端 jar 的版本字符串）。 */
    val app_version: String,
    /** 数据库迁移版本（规格 801「数据库迁移版本」；恢复侧据此判断兼容性）。 */
    val schema_version: Int,
    /** 稳定服务器 ID（UUID v7；规格 801 / 10.6）。 */
    val server_id: String,
    /** 创建时刻（RFC 3339 UTC 毫秒精度，手册 2.9 / R28）。 */
    val created_at: String,
    val encryption: BackupEncryption,
    val database: BackupFile,
    val media: List<BackupMediaEntry> = emptyList(),
    /** 备份范围取证：规格 10.11 七条「必须包含」逐条对应到表与行数。 */
    val scope: List<BackupScopeEntry> = emptyList(),
    /** 未随包备份的实体与理由（规格 796「不属于必须恢复的数据」）。 */
    val excluded: List<BackupExclusion> = emptyList(),
    /** 每张实际存在的表与行数（附录 F `checksums` 的人可读形态）。 */
    val tables: List<BackupTableCount> = emptyList(),
    /** 配置快照（只含变量名与非敏感值；密钥类变量只记名字，D-A-142）。 */
    val config: List<BackupConfigEntry> = emptyList(),
    /** 风险与注意事项（未加密时必有条目，规格 804）。 */
    val warnings: List<String> = emptyList(),
) {
    companion object {
        const val FORMAT_VERSION: Int = 1
        val json: Json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    }
}

/**
 * 加密信息（CFG-54 / CFG-58）。
 *
 * 刻意**不含密钥或口令**：`key_env_name` 只是变量名（CFG-58「变量名进备份、密钥值不进备份」），
 * `salt_base64` / 迭代次数是公开参数，不构成秘密。`enabled=false` 时其余字段为 null。
 */
@Serializable
data class BackupEncryption(
    val enabled: Boolean,
    val algorithm: String? = null,
    val kdf: String? = null,
    val kdf_iterations: Int? = null,
    val salt_base64: String? = null,
    /** CFG-58 所指环境变量的**名字**（不是值）。 */
    val key_env_name: String? = null,
    /** 未加密时的显式风险声明（规格 804「显著风险警告」）。 */
    val risk_warning: String? = null,
)

/**
 * 单个文件条目（数据库快照或分块媒体块）。
 *
 * 加密文件的落盘形态是自描述体 `IV(12) || ciphertext+tag`：单个文件即可解密，
 * 不依赖清单顺序，也不留 `.iv` 副产物。
 */
@Serializable
data class BackupFile(
    /** 包内相对路径（`/` 分隔，跨平台可移植）。 */
    val path: String,
    /** **落盘字节数**（加密时为密文长度）。 */
    val bytes: Long,
    /** **明文** sha256：恢复后逐字节复核用，与是否加密无关。 */
    val sha256: String,
    /** 明文长度（未加密时等于 [bytes]）。 */
    val plain_bytes: Long,
    val encrypted: Boolean = false,
)

/** 一个媒体文件的分块登记（规格 803「大型媒体支持分块、断点续传和完整性验证」）。 */
@Serializable
data class BackupMediaEntry(
    /** 相对数据根 `media/` 的路径（`originals/<media_id>`），恢复侧据此落盘。 */
    val path: String,
    /** 明文总字节数。 */
    val bytes: Long,
    /** 明文整体 sha256。 */
    val sha256: String,
    val chunks: List<BackupFile>,
    /** 媒体类型（取自 `media_asset`，缺失时 null）；用于恢复后抽查。 */
    val content_type: String? = null,
)

/** 规格 10.11「备份范围」的一条：条款 → 必须存在的表 → 实际行数。 */
@Serializable
data class BackupScopeEntry(
    /** 规格条款锚点（如 `10.11-范围-1`）。 */
    val clause: String,
    /** 该条款要求包含的内容（照抄规格语义，便于核对）。 */
    val requirement: String,
    /** 承载该内容、且在本包中确有数据的表。 */
    val tables: List<String>,
    /** 上述表行数合计。 */
    val rows: Long,
)

/** 刻意排除的实体与理由（规格 796：临时缓存、可重建缩略图、活跃设备会话）。 */
@Serializable
data class BackupExclusion(val item: String, val reason: String)

@Serializable
data class BackupTableCount(val name: String, val rows: Long)

@Serializable
data class BackupConfigEntry(val name: String, val value: String?, val sensitive: Boolean)

/**
 * 备份选项（构造即校验；配置变量名解析留在装配层，模块只接值 —— D-A-145）。
 *
 * @property outputDir 备份输出根目录（CFG-10，必须在数据根目录之外）
 * @property encryptionEnabled CFG-54；默认 true（规格 801「默认开启」）
 * @property passphrase 备份口令；`encryptionEnabled=true` 时必填，来源是 CFG-58 所指变量
 * @property keyEnvName CFG-58 的变量**名**（只写进清单，不写值）
 * @property chunkBytes 媒体分块大小（默认 4 MiB，规格 803）
 * @property appVersion 应用版本（写入清单 `app_version`）
 * @property resumePackage 断点续传目标包目录（已存在的中断包；null 表示新建）
 */
data class BackupOptions(
    val outputDir: Path,
    val encryptionEnabled: Boolean = true,
    val passphrase: String? = null,
    val keyEnvName: String? = null,
    val chunkBytes: Int = DEFAULT_CHUNK_BYTES,
    val appVersion: String = "0.1.0",
    val resumePackage: Path? = null,
    val clock: () -> Instant = { Instant.now() },
) {
    init {
        require(chunkBytes > 0) { "chunkBytes 必须为正：$chunkBytes" }
        if (encryptionEnabled) {
            require(!passphrase.isNullOrEmpty()) {
                "备份加密已开启但未提供口令（CFG-58 所指环境变量缺失）；禁止降级为不加密（规格 804）"
            }
            require(!keyEnvName.isNullOrEmpty()) {
                "备份加密已开启但未提供密钥变量名：CFG-58（OCH_BACKUP_KEY_ENV）必填"
            }
        }
    }

    companion object {
        /** 4 MiB：流式处理的块大小，单块可整体驻留内存而不必读入整个媒体文件（规格 803）。 */
        const val DEFAULT_CHUNK_BYTES: Int = 4 * 1024 * 1024
    }
}

/** 一次备份的结果（调用方据此展示风险警告与包路径）。 */
data class BackupResult(
    val packageDir: Path,
    val manifestPath: Path,
    val manifest: BackupManifest,
    val warnings: List<String>,
    /** 本次实际写入的媒体块数（续传跳过的块不计）。 */
    val mediaChunksWritten: Int,
    /** 本次续传跳过的块数。 */
    val mediaChunksSkipped: Int,
)

/** 备份失败（统一 `OCH-7001`：运维面失败不伪装成业务错误，避免新增错误码）。 */
class BackupException(
    val code: String,
    override val message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

internal object BackupClock {
    private val FILE_STAMP: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    /** 与 `UtcClock.now()` 同格式的 RFC 3339 毫秒时间。 */
    private val ISO_MILLIS: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    fun stamp(at: Instant): String = FILE_STAMP.format(at)

    fun iso(at: Instant): String = ISO_MILLIS.format(at)
}
