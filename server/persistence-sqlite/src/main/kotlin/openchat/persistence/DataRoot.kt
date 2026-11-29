package openchat.persistence

import openchat.contracts.error.OchErrorCode
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * 统一数据根目录（规格 10.16 / CFG-64）：一个实例 = 一个数据根目录，全部运行期持久化数据
 * 只落在其中的固定子目录；根目录内禁止出现 `secrets/` 与 `backups/`，备份输出目录在根目录之外。
 * CFG-08（数据库路径）与 CFG-09（媒体目录）是由根目录派生的只读值，不得单独配置。
 */
class DataRoot private constructor(
    val path: Path,
    /** 解析来源说明，用于首次启动在日志中显示实际路径（CFG-64）。 */
    val resolvedFrom: String,
) {
    val dbDir: Path get() = path.resolve("db")
    val dbFile: Path get() = dbDir.resolve(DB_FILE_NAME)
    val mediaDir: Path get() = path.resolve("media")
    val backupDefaultDir: Path get() = path.parent.resolve("openchat-backups")

    /** 固定子目录清单（规格 10.16.3），顺序即创建顺序。media/originals 为媒体原文件区
     *  （10.16.3「media/ 内再分原文件与可重建缩略图」；T-P3-01 M024 storage_key 锚定）。 */
    val requiredSubdirs: List<String> = listOf(
        "db", "media", "media/originals", "media/thumbs", "events", "audit",
        "logs", "cache", "tmp", "settings", "manifests",
    )

    /**
     * 建立并校验固定子目录结构。`tmp/` 按规格 10.16.3 在启动时清空，
     * 不得把未完成上传当正式数据；发现 `secrets/` 或 `backups/` 时显式报错。
     */
    fun ensureStructure() {
        for (forbidden in FORBIDDEN_SUBDIRS) {
            val candidate = path.resolve(forbidden)
            if (Files.exists(candidate)) {
                throw PersistenceException(
                    OchErrorCode.OCH_1007,
                    "$DATA_DIR_VAR 数据根目录内不允许存在 '$forbidden/'（规格 10.16.1）：$candidate",
                )
            }
        }
        for (subdir in requiredSubdirs) {
            Files.createDirectories(path.resolve(subdir))
        }
        clearTmp()
    }

    /** 判断目标目录是否位于数据根目录内部（备份输出目录必须在根目录之外，CFG-10）。 */
    fun isInsideRoot(candidate: Path): Boolean {
        val root = path.toAbsolutePath().normalize()
        val target = candidate.toAbsolutePath().normalize()
        return target == root || target.startsWith(root)
    }

    private fun clearTmp() {
        val tmp = path.resolve("tmp")
        if (!Files.isDirectory(tmp, LinkOption.NOFOLLOW_LINKS)) return
        Files.list(tmp).use { stream ->
            for (entry in stream.toList()) {
                deleteRecursively(entry, tmp)
            }
        }
    }

    /**
     * Delete [target] without ever following symbolic links (D-A-421).
     *
     * `tmp/` is cleared on every startup (spec 10.16.3), but a link placed there must not
     * turn that cleanup into a recursive delete outside the data root. Links are removed as
     * links; only real directories are descended into, and the [boundary] guard rejects any
     * path that is not lexically inside `tmp/`.
     */
    private fun deleteRecursively(target: Path, boundary: Path) {
        val normalized = target.toAbsolutePath().normalize()
        if (!normalized.startsWith(boundary.toAbsolutePath().normalize())) return
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            Files.list(target).use { stream ->
                for (child in stream.toList()) deleteRecursively(child, boundary)
            }
        }
        Files.deleteIfExists(target)
    }

    companion object {
        const val DATA_DIR_VAR = PersistenceException.DATA_DIR_VAR
        const val DB_FILE_NAME = "openchat.sqlite3" // CFG-08：<OCH_DATA_DIR>/db/openchat.sqlite3
        private val FORBIDDEN_SUBDIRS = listOf("secrets", "backups")

        /** 由环境变量解析数据根目录；缺失时按规格 10.16.2 的三端默认路径初始化。 */
        fun fromEnvironment(
            env: Map<String, String> = System.getenv(),
            platform: Platform = Platform.detect(),
            androidPrivateBaseDir: Path? = null,
        ): DataRoot {
            for (derivedVar in listOf(PersistenceException.DB_PATH_VAR, PersistenceException.MEDIA_DIR_VAR)) {
                // 只拒绝**非空**派生值：config/*.example 会生成 `OCH_DB_SQLITE_PATH=` /
                // `OCH_MEDIA_DIR=` 空行，systemd EnvironmentFile 会把它设成空环境变量；
                // 空值等于未设置，不应被误判为「试图单独配置」（D-A-389）。
                if (!env[derivedVar].isNullOrBlank()) {
                    throw PersistenceException(
                        OchErrorCode.OCH_1007,
                        "$derivedVar 是由 $DATA_DIR_VAR 派生的只读值，不得单独设置（CFG-08 / CFG-09）",
                    )
                }
            }
            val raw = env[DATA_DIR_VAR]
            return if (!raw.isNullOrBlank()) {
                of(Path.of(raw), resolvedFrom = "$DATA_DIR_VAR=$raw")
            } else {
                val default = defaultPath(platform, env, androidPrivateBaseDir)
                    ?: throw PersistenceException(
                        OchErrorCode.OCH_1007,
                        "$DATA_DIR_VAR 未设置且无法确定平台默认数据目录（CFG-64，规格 10.16.2），请显式配置",
                    )
                of(default, resolvedFrom = "$DATA_DIR_VAR 未设置，使用平台默认（CFG-64）：$default")
            }
        }

        private fun defaultPath(platform: Platform, env: Map<String, String>, androidBase: Path?): Path? =
            when (platform) {
                // 空 / 空白值等同未设置（D-A-422）：XDG 规范与 systemd EnvironmentFile 都允许
                // `XDG_DATA_HOME=` 这类空值；直接 Path.of("") 会得到相对路径并被误报为配置错误。
                Platform.WINDOWS -> env["LOCALAPPDATA"]?.takeIf { it.isNotBlank() }
                    ?.let { Path.of(it, "openchat", "data") }
                Platform.LINUX -> {
                    val base = env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() }
                        ?: env["HOME"]?.takeIf { it.isNotBlank() }
                            ?.let { Path.of(it, ".local", "share").toString() }
                    base?.let { Path.of(it, "openchat", "data") }
                }
                Platform.ANDROID -> androidBase?.resolve("openchat/data")
            }

        /** 绝对路径校验：三端都只接受绝对路径，相对路径按输入错误拒绝（CFG-64）。 */
        fun of(path: Path, resolvedFrom: String): DataRoot {
            if (!path.isAbsolute) {
                throw PersistenceException(
                    OchErrorCode.OCH_1007,
                    "$DATA_DIR_VAR 必须是绝对路径，收到相对路径：$path",
                )
            }
            val normalized = path.toAbsolutePath().normalize()
            // 文件系统根不是可用数据根（D-A-423）：它没有父目录，CFG-10 / 规格 10.16.5 要求
            // 备份输出目录位于数据根之外，这在根目录上不可能满足；并且 ensureStructure() 会在
            // 系统根上创建 db/ media/ logs/ settings/ 等固定子目录，污染系统盘。此前
            // backupDefaultDir = path.parent.resolve(...) 还会在运行时抛 NPE。按输入错误明确拒绝。
            if (normalized.parent == null) {
                throw PersistenceException(
                    OchErrorCode.OCH_1007,
                    "$DATA_DIR_VAR 不能是文件系统根目录（CFG-64 / CFG-10）：$normalized；" +
                        "数据根必须位于某个父目录之下，备份输出目录需落在数据根之外",
                )
            }
            return DataRoot(normalized, resolvedFrom)
        }
    }
}

/** 运行平台（规格 10.16.2 三端默认路径表）。 */
enum class Platform {
    WINDOWS,
    LINUX,
    ANDROID;

    companion object {
        fun detect(): Platform {
            val os = System.getProperty("os.name").lowercase()
            return when {
                os.contains("windows") -> WINDOWS
                os.contains("linux") || os.contains("android") -> LINUX
                else -> LINUX
            }
        }
    }
}
