package openchat.persistence

import openchat.contracts.error.OchErrorCode
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * 单实例占用锁（规格 10.6 单实例边界 / AC-29「同一服务器 ID 双实例冲突必须被阻止」/ D-A-156）。
 *
 * 一个服务器实例 = 一个数据根目录 = 一份独占占用。同一数据根被两个进程同时打开时，
 * 后到者**必须**在启动阶段被拒绝（`OCH-4006` 服务器 ID 冲突 / 409，D-A-216），
 * 不得出现「两个进程写同一个 SQLite 库 + 同一份媒体目录」的分裂状态（规格 10.16.4）。
 *
 * 实现选择：`FileChannel.tryLock` 的**操作系统级独占锁**，而不是「写一个 pid 文件再读」
 * ——后者在进程被强杀时会留下假占用，需要靠心跳与超时猜测，属于猜测式拼接。
 * 操作系统锁在进程退出（含被杀死）时由内核释放，判据是确定的。
 */
class InstanceLease private constructor(
    val dataRoot: DataRoot,
    val lockFile: Path,
    private val channel: FileChannel,
    private val lock: FileLock,
) : AutoCloseable {

    /** 占用来源说明（启动日志用；不含任何机密）。 */
    val describe: String get() = "data_root=${dataRoot.path} lock=${lockFile.fileName} pid=${ProcessHandle.current().pid()}"

    override fun close() {
        runCatching { lock.release() }
        runCatching { channel.close() }
    }

    companion object {
        /** 锁文件名放在数据根内（规格 10.16.3 固定子目录之外的唯一例外；内容为空，不写机密）。 */
        const val LOCK_FILE_NAME = "openchat.instance.lock"

        fun lockFileOf(dataRoot: DataRoot): Path = dataRoot.path.resolve(LOCK_FILE_NAME)

        /**
         * 取得数据根独占占用。
         *
         * @throws PersistenceException `OCH-4006`：数据根已被另一个实例占用（冲突 / 409）
         */
        fun acquire(dataRoot: DataRoot): InstanceLease {
            Files.createDirectories(dataRoot.path)
            val file = lockFileOf(dataRoot)
            val channel = FileChannel.open(
                file,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
            )
            val lock = try {
                channel.tryLock()
            } catch (exc: OverlappingFileLockException) {
                // 同一 JVM 内第二次打开同一数据根：同样属于双实例，必须拒绝
                null
            } catch (exc: Exception) {
                runCatching { channel.close() }
                throw PersistenceException(
                    OchErrorCode.OCH_7005,
                    "无法为数据根取得单实例占用锁：${file}（$exc）",
                    exc,
                )
            }
            if (lock == null) {
                runCatching { channel.close() }
                // 冲突语义用 OCH-4006（conflict / 409，字典规则「恢复或迁移时检测到同一稳定服务器 ID
                // 的另一实例在运行」），与「身份未初始化 / 已退役」的平台码 OCH-7005（503）区分开：
                // 前者是运行冲突（停掉原实例即可），后者是平台状态异常（需运维介入）。D-A-216
                throw PersistenceException(
                    OchErrorCode.OCH_4006,
                    "数据根已被另一个服务器实例占用（同一实例只能有一个进程对外服务，" +
                        "规格 10.6 / AC-29）：${dataRoot.path}",
                )
            }
            // 锁文件内容是诊断信息，不含机密；写失败不影响占用判据
            runCatching {
                channel.truncate(0)
                channel.write(
                    java.nio.ByteBuffer.wrap(
                        "pid=${ProcessHandle.current().pid()} data_root=${dataRoot.path}".toByteArray(Charsets.UTF_8),
                    ),
                )
                channel.force(false)
            }
            return InstanceLease(dataRoot, file, channel, lock)
        }
    }
}
