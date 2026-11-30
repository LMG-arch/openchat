package openchat.persistence

import openchat.contracts.error.OchErrorCode
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * 稳定服务器 ID 的占用认领（AC-29「保留服务器身份的备份同时启动两个实例必须被阻止」/ D-A-156）。
 *
 * 判据边界（不假装能做到做不到的事）：进程只能机械证明「本机上同一 `server_id` 只被一个
 * 数据根占用」。跨机器的双实例由规格 807「保留服务器身份的迁移必须要求原实例停止或下线」
 * 与向导的退役流程承担——原实例一旦 `retired` 即拒绝启动（[ServerIdentityBootstrap] 守卫）。
 *
 * 认领目录默认在系统临时目录下的 `openchat-identity-claims/`，可由调用方注入以便测试与部署
 * （多实例共享同一机器时必须是同一目录才能生效）。每个 `server_id` 两个文件：
 * - `<server_id>.claim.lock`：只用来取独占锁；
 * - `<server_id>.claim`：人可读的 `{pid, data_root, claimed_at}` 诊断信息（**不含任何机密**）。
 *
 * 内容与锁分开的理由（D-A-159）：Windows 的字节区间锁是**强制锁**，锁住文件后本进程的第二个
 * 句柄也读不到内容；把诊断信息放在无锁文件里，第二个进程才能读到占用者。
 */
class IdentityClaimRegistry(private val claimsDir: Path) {

    init {
        Files.createDirectories(claimsDir)
    }

    /** 一次成功认领；[closed] 前该 `server_id` 在本机被本数据根独占。 */
    class Claim internal constructor(
        val serverId: String,
        val dataRoot: DataRoot,
        /** 人可读的诊断文件（非加锁文件）。 */
        val claimFile: Path,
        /** 接管时读到的上一个认领内容（进程已退出的陈旧认领）；首次认领为 null。 */
        val previous: String?,
        private val channel: FileChannel,
        private val lock: FileLock,
    ) : AutoCloseable {
        override fun close() {
            runCatching { lock.release() }
            runCatching { channel.close() }
        }
    }

    fun claimFileOf(serverId: String): Path = claimsDir.resolve("${checkedName(serverId)}.claim")

    /** 加锁文件（与诊断内容分开，理由见类注释）。 */
    fun lockFileOf(serverId: String): Path = claimsDir.resolve("${checkedName(serverId)}.claim.lock")

    /**
     * `server_id` 必须是单一文件名片段（D-A-426）：路径分隔符、`..`、空白、NUL 或超长值会让
     * 认领 / 锁文件写到认领目录之外（源库 / 迁移包不是受信输入）。合法 UUID v7 不受影响。
     */
    private fun checkedName(serverId: String): String {
        val reason = when {
            serverId.isBlank() -> "为空"
            serverId.length > 128 -> "长度超过 128"
            serverId == "." || serverId == ".." -> "为相对路径片段"
            serverId.any { it == '\u0000' || it.isWhitespace() } -> "含空白或 NUL"
            !serverId.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' } ->
                "含目录分隔符或非法字符"
            else -> null
        }
        if (reason != null) {
            throw PersistenceException(
                OchErrorCode.OCH_7005,
                "服务器 ID 不可用作认领文件名（$reason）：认领目录=$claimsDir",
            )
        }
        return serverId
    }

    /**
     * 认领 `serverId`。
     *
     * @throws PersistenceException `OCH-4006`：该 `server_id` 已被本机上另一个数据根 / 进程占用（冲突 / 409）
     */
    fun claim(serverId: String, dataRoot: DataRoot, now: String = UtcClock.now()): Claim {
        Files.createDirectories(claimsDir)
        val infoFile = claimFileOf(serverId)
        val lockFile = lockFileOf(serverId)
        val channel = FileChannel.open(
            lockFile,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
        )
        val lock = try {
            channel.tryLock()
        } catch (exc: OverlappingFileLockException) {
            // 同进程内的第二次认领：Java 在 tryLock 直接抛这个异常，与跨进程的「返回 null」同码处理
            null
        } catch (exc: Exception) {
            runCatching { channel.close() }
            throw PersistenceException(
                OchErrorCode.OCH_7005,
                "无法为服务器 ID 取得占用认领锁：$lockFile（$exc）",
                exc,
            )
        }
        if (lock == null) {
            val holder = readQuietly(infoFile)
            runCatching { channel.close() }
            // 同一 server_id 已被另一实例认领 = 冲突语义，用 OCH-4006（409，D-A-216）；
            // 「身份缺失 / 已退役」才是平台码 OCH-7005（503）。
            throw PersistenceException(
                OchErrorCode.OCH_4006,
                "服务器 ID 已被本机上另一个实例占用（AC-29：同一服务器 ID 不得双实例同时对外服务）" +
                    "：server_id=$serverId 认领文件=$infoFile" +
                    (holder?.let { " 占用者=$it" } ?: ""),
            )
        }
        val previous = readQuietly(infoFile)
        runCatching {
            Files.writeString(
                infoFile,
                """{"pid":${ProcessHandle.current().pid()},"data_root":"${dataRoot.path}","claimed_at":"$now"}""",
                Charsets.UTF_8,
            )
        }
        return Claim(serverId, dataRoot, infoFile, previous, channel, lock)
    }

    private fun readQuietly(file: Path): String? = runCatching {
        if (Files.isRegularFile(file)) Files.readString(file).trim().ifEmpty { null } else null
    }.getOrNull()

    companion object {
        /** 认领目录名（系统临时目录下；零新增 `OCH_*` 变量，D-A-156）。 */
        const val CLAIMS_DIR_NAME = "openchat-identity-claims"

        /**
         * 默认认领目录：系统临时目录（部署方可通过构造参数把多实例指向共享目录）。
         * 目录内只有锁文件与 `pid/data_root/claimed_at` 诊断信息，不含机密。
         */
        fun defaultClaimsDir(): Path =
            Path.of(System.getProperty("java.io.tmpdir")).resolve(CLAIMS_DIR_NAME)

        fun claimRegistry(): IdentityClaimRegistry = IdentityClaimRegistry(defaultClaimsDir())
    }
}
