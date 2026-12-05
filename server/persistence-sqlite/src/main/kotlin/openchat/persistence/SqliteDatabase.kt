package openchat.persistence

import openchat.contracts.error.OchErrorCode
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** 已应用的迁移记录（schema_migrations 表行）。 */
data class AppliedMigration(
    val version: Int,
    val name: String,
    val checksum: String,
    val appliedAt: String,
)

/** 一致性快照结果：文件、大小、sha256、快照时刻的迁移版本。 */
data class SnapshotResult(
    val file: java.nio.file.Path,
    val sizeBytes: Long,
    val sha256: String,
    val schemaVersion: Int,
    val createdAt: String,
)

/**
 * SQLite 主库引导（计划书 T-P0-04）：
 * - 打开 `<OCH_DATA_DIR>/db/openchat.sqlite3`（CFG-08 派生路径）；
 * - 启用 WAL 与校验和校验，每次启动执行 integrity_check（手册 R81），不一致拒绝启动；
 * - 在事务内执行全部已登记迁移批次（当前 M001—M010），登记进迁移版本表 `schema_migrations`，
 *   并核对已应用迁移的校验值（R30 迁移不可变），失败保留原库不动（OCH-7002）；
 * - 提供备份一致性快照接口：`VACUUM INTO` 产生事务一致快照（规格 10.11：
 *   禁止在服务写入过程中直接复制可能损坏的 SQLite 文件）。
 */
class SqliteDatabase private constructor(
    val dataRoot: DataRoot,
    val migrations: List<Migration>,
    val connection: Connection,
) : AutoCloseable {

    /**
     * 进程内写临界区锁（T-P2-04 / H06「并发按序号生效」）：服务端全部请求共享同一
     * JDBC 连接，autoCommit 切换与事务边界是连接级状态——并发请求不加锁会让事务
     * 交错、破坏原子性（计划书 4.2 第 6 步），也会让认证 / 幂等查询读到未提交行。
     * 公平可重入锁把并发写请求按到达序排队，各事务内经 [ServerSequenceAllocator]
     * 分配全局单调序号，依次生效、互不覆盖（规格 13.8 / 20.3：冲突以服务端序号为准，
     * 后写入覆盖展示状态但每条请求都保留审计）。SQLite 本就是单写者模型，锁只是把
     * 这一事实在进程内显式化，不引入第二套序号或锁机制。
     */
    val writeLock: java.util.concurrent.locks.ReentrantLock =
        java.util.concurrent.locks.ReentrantLock(true)

    private var transactionDepth: Int = 0

    /**
     * 在共享 JDBC 连接锁 [writeLock] 保护下执行同步读写，防止在并发写事务
     * 开启（`autoCommit = false`）期间交错执行语句或触发 `VACUUM INTO` 冲突。
     */
    fun <T> withConnectionLock(block: (Connection) -> T): T {
        writeLock.lock()
        try {
            return block(connection)
        } finally {
            writeLock.unlock()
        }
    }

    /**
     * 单连接事务作用域（计划书 4.2 第 6 步：业务表、source、序号与审计同事务写入）。
     * 最外层关闭自动提交，正常返回提交、异常回滚并原样上抛，退出恢复原自动提交状态；
     * 若在同一线程内发生嵌套调用，则基于 SQLite `SAVEPOINT` 隔离内层回滚而不提前提交外层事务。
     */
    fun <T> transaction(block: (Connection) -> T): T {
        writeLock.lock()
        try {
            if (transactionDepth == 0) {
                val previousAutoCommit = connection.autoCommit
                connection.autoCommit = false
                transactionDepth = 1
                try {
                    val result = block(connection)
                    connection.commit()
                    return result
                } catch (exc: Throwable) {
                    try {
                        connection.rollback()
                    } catch (rollbackExc: SQLException) {
                        exc.addSuppressed(rollbackExc)
                    }
                    throw exc
                } finally {
                    transactionDepth = 0
                    connection.autoCommit = previousAutoCommit
                }
            }
            val savepointName = "och_sp_$transactionDepth"
            connection.createStatement().use { st -> st.execute("SAVEPOINT $savepointName") }
            transactionDepth += 1
            try {
                val result = block(connection)
                connection.createStatement().use { st -> st.execute("RELEASE SAVEPOINT $savepointName") }
                return result
            } catch (exc: Throwable) {
                try {
                    connection.createStatement().use { st ->
                        st.execute("ROLLBACK TO SAVEPOINT $savepointName")
                        st.execute("RELEASE SAVEPOINT $savepointName")
                    }
                } catch (rollbackExc: SQLException) {
                    exc.addSuppressed(rollbackExc)
                }
                throw exc
            } finally {
                transactionDepth -= 1
            }
        } finally {
            writeLock.unlock()
        }
    }

    fun schemaVersion(): Int {
        ensureSchemaMigrationsTable()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_migrations").use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }

    fun appliedMigrations(): List<AppliedMigration> {
        ensureSchemaMigrationsTable()
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT version, name, checksum, applied_at FROM schema_migrations ORDER BY version",
            ).use { rs ->
                val result = mutableListOf<AppliedMigration>()
                while (rs.next()) {
                    result.add(AppliedMigration(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4)))
                }
                return result
            }
        }
    }

    fun pragma(name: String): String {
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA $name").use { rs ->
                rs.next()
                return rs.getString(1)
            }
        }
    }

    /**
     * 备份一致性快照接口（规格 10.11）：`VACUUM INTO` 输出事务一致的库快照，
     * 输出目录必须在数据根目录之外（CFG-10），文件已存在时拒绝覆盖。
     */
    fun createConsistentSnapshot(targetDir: java.nio.file.Path): SnapshotResult =
        createConsistentSnapshot(targetDir, "openchat-snapshot-${UtcClock.nowFileStamp()}.sqlite3")

    /** 指定文件名的快照入口：公开入口自动生成文件戳；测试用它验证覆盖拒绝。 */
    internal fun createConsistentSnapshot(targetDir: java.nio.file.Path, fileName: String): SnapshotResult {
        val root = dataRoot.path
        if (dataRoot.isInsideRoot(targetDir)) {
            throw PersistenceException(
                OchErrorCode.OCH_7001,
                "备份输出目录必须位于数据根目录之外（CFG-10 / 规格 10.16.5）：'$targetDir' 在 $root 内",
            )
        }
        java.nio.file.Files.createDirectories(targetDir)
        val snapshotFile = targetDir.resolve(fileName)
        if (java.nio.file.Files.exists(snapshotFile)) {
            throw PersistenceException(
                OchErrorCode.OCH_7001,
                "快照目标文件已存在，拒绝覆盖（H22）：$snapshotFile",
            )
        }
        val escaped = snapshotFile.toString().replace("'", "''")
        try {
            withConnectionLock { conn ->
                conn.createStatement().use { statement ->
                    statement.execute("VACUUM INTO '$escaped'")
                }
            }
        } catch (exc: SQLException) {
            throw PersistenceException(
                OchErrorCode.OCH_7001,
                "数据库快照失败（OCH-7001）：$snapshotFile",
                exc,
            )
        }
        return verifySnapshot(snapshotFile)
    }

    /** 快照校验：integrity_check 通过、迁移版本与源库一致、大小与 sha256 可复现。 */
    private fun verifySnapshot(snapshotFile: java.nio.file.Path): SnapshotResult {
        val version = withConnectionLock { schemaVersion() }
        try {
            DriverManager.getConnection("jdbc:sqlite:${snapshotFile.toAbsolutePath()}").use { snapshot ->
                snapshot.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA integrity_check").use { rs ->
                        rs.next()
                        if (rs.getString(1) != "ok") {
                            throw PersistenceException(
                                OchErrorCode.OCH_7001,
                                "数据库快照失败（OCH-7001）：快照完整性校验未通过：${snapshotFile}",
                            )
                        }
                    }
                    statement.executeQuery(
                        "SELECT COALESCE(MAX(version), 0) FROM schema_migrations",
                    ).use { rs ->
                        rs.next()
                        if (rs.getInt(1) != version) {
                            throw PersistenceException(
                                OchErrorCode.OCH_7001,
                                "数据库快照失败（OCH-7001）：快照迁移版本与源库不一致：${snapshotFile}",
                            )
                        }
                    }
                }
            }
        } catch (exc: SQLException) {
            throw PersistenceException(
                OchErrorCode.OCH_7001,
                "数据库快照失败（OCH-7001）：快照不可读：${snapshotFile}",
                exc,
            )
        }
        val bytes = java.nio.file.Files.readAllBytes(snapshotFile)
        return SnapshotResult(
            file = snapshotFile,
            sizeBytes = bytes.size.toLong(),
            sha256 = MigrationRegistry.sha256Hex(bytes),
            schemaVersion = version,
            createdAt = UtcClock.now(),
        )
    }

    override fun close() {
        connection.close()
    }

    private fun ensureSchemaMigrationsTable() {
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS schema_migrations (
                    version    INTEGER PRIMARY KEY CHECK (version >= 1),
                    name       TEXT    NOT NULL,
                    checksum   TEXT    NOT NULL,
                    applied_at TEXT    NOT NULL CHECK (applied_at GLOB
                        '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z')
                )
                """.trimIndent(),
            )
        }
    }

    companion object {
        /**
         * 打开（必要时创建）数据库并执行引导：
         * 数据目录结构 -> WAL/foreign_keys/integrity -> 迁移事务 -> 迁移校验值核对。
         */
        fun open(dataRoot: DataRoot, registry: MigrationRegistry = MigrationRegistry.embedded()): SqliteDatabase {
            dataRoot.ensureStructure()
            java.nio.file.Files.createDirectories(dataRoot.dbDir)
            val connection = try {
                DriverManager.getConnection("jdbc:sqlite:${dataRoot.dbFile.toAbsolutePath()}")
            } catch (exc: SQLException) {
                throw PersistenceException(
                    OchErrorCode.OCH_7002,
                    "迁移失败（OCH-7002）：数据库文件不可用：${dataRoot.dbFile}（CFG-08，规格 10.16.3）",
                    exc,
                )
            }
            // 引导任一步失败都关闭连接，避免半迁移状态下遗留持锁连接（OCH-7002：保留原库不动）。
            try {
                configurePragmas(connection, dataRoot.dbFile)
                verifyIntegrity(connection, dataRoot.dbFile)
                val db = SqliteDatabase(dataRoot, registry.migrations, connection)
                db.runMigrations(registry)
                return db
            } catch (exc: Throwable) {
                runCatching { connection.close() }
                throw exc
            }
        }

        private fun withMigrationFailureContext(dbFile: java.nio.file.Path, block: () -> Unit) {
            try {
                block()
            } catch (exc: SQLException) {
                throw PersistenceException(
                    OchErrorCode.OCH_7002,
                    "迁移失败（OCH-7002）：数据库打开 / 完整性校验失败（R81）：$dbFile",
                    exc,
                )
            }
        }

        private fun configurePragmas(connection: Connection, dbFile: java.nio.file.Path) =
            withMigrationFailureContext(dbFile) {
                connection.createStatement().use { statement ->
                    // WAL（规格 3.1 / R81）：查询结果必须是 wal，文件系统不支持时拒绝启动而非静默降级。
                    statement.executeQuery("PRAGMA journal_mode=WAL").use { rs ->
                        rs.next()
                        if (rs.getString(1) != "wal") {
                            throw PersistenceException(
                                OchErrorCode.OCH_7002,
                                "迁移失败（OCH-7002）：无法启用 WAL，实际 journal_mode='${rs.getString(1)}'：$dbFile",
                            )
                        }
                    }
                    statement.execute("PRAGMA foreign_keys=ON")
                    statement.execute("PRAGMA synchronous=FULL")
                    statement.execute("PRAGMA busy_timeout=5000")
                }
            }

        private fun verifyIntegrity(connection: Connection, dbFile: java.nio.file.Path) =
            withMigrationFailureContext(dbFile) {
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA integrity_check").use { rs ->
                        rs.next()
                        val verdict = rs.getString(1)
                        if (verdict != "ok") {
                            throw PersistenceException(
                                OchErrorCode.OCH_7002,
                                "迁移失败（OCH-7002）：数据库完整性校验未通过（R81）：$dbFile -> $verdict",
                            )
                        }
                    }
                }
            }
    }

    /** 迁移执行：先核对已应用迁移校验值与降级保护，再逐个事务应用未应用迁移。 */
    private fun runMigrations(registry: MigrationRegistry) {
        try {
            ensureSchemaMigrationsTable()
            val applied = appliedMigrations().associateBy { it.version }
            for (record in applied.values) {
                val registered = registry.migrations.firstOrNull { it.version == record.version }
                    ?: throw PersistenceException(
                        OchErrorCode.OCH_7002,
                        "迁移失败（OCH-7002）：数据库包含高于本程序迁移版本的记录，禁止降级运行" +
                            "（数据库 M${record.version}，本程序最高 M${registry.latestVersion}）",
                    )
                if (registered.checksum != record.checksum || registered.name != record.name) {
                    throw PersistenceException(
                        OchErrorCode.OCH_7002,
                        "迁移失败（OCH-7002）：已应用迁移被修改（R30 迁移不可变）：" +
                            "M${record.version} 库内(${record.name}, ${record.checksum}) != " +
                            "注册表(${registered.name}, ${registered.checksum})",
                    )
                }
            }
            for (migration in registry.migrations) {
                if (applied.containsKey(migration.version)) continue
                applyOne(migration)
            }
        } finally {
            connection.autoCommit = true
        }
    }

    /**
     * 单个迁移在一个事务内应用（R30：失败整体回滚）。SQLite 官方表重建流程
     * （lang_altertable「Making Other Kinds Of Table Schema Changes」）：迁移事务内
     * foreign_keys=OFF（事务内设置是 no-op，必须在事务外切换），执行后、提交前以
     * `PRAGMA foreign_key_check` 全库悬空引用复核——比常开 FK 更严：重建迁移
     * （M026 message 表类型扩展）在 DROP 父表时不会被子表 FK 卡住，任何迁移若产出
     * 悬空引用则在提交前失败。事务提交后恢复 foreign_keys=ON（运行期 FK 全程常开）。
     */
    private fun applyOne(migration: Migration) {
        try {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA foreign_keys=OFF")
            }
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.executeUpdate(migration.sql)
                statement.executeUpdate(
                    "INSERT INTO schema_migrations (version, name, checksum, applied_at) " +
                        "VALUES (${migration.version}, '${migration.name}', '${migration.checksum}', " +
                        "'${UtcClock.now()}')",
                )
                statement.executeQuery("PRAGMA foreign_key_check").use { rs ->
                    if (rs.next()) {
                        throw java.sql.SQLException(
                            "迁移 ${migration.name} 产出悬空外键引用（${rs.getString(1)}），拒绝提交",
                        )
                    }
                }
            }
            connection.commit()
        } catch (exc: SQLException) {
            runCatching { connection.rollback() }
            throw PersistenceException(
                OchErrorCode.OCH_7002,
                "迁移失败（OCH-7002）：${migration.name} 执行失败，已整体回滚，原库保持迁移前状态",
                exc,
            )
        } finally {
            connection.autoCommit = true
            runCatching {
                connection.createStatement().use { statement ->
                    statement.execute("PRAGMA foreign_keys=ON")
                    // D-A-227：`legacy_alter_table` 也必须在**每个**迁移之后归位。
                    // 迁移脚本里为表重建临时置 ON（不改写子表 REFERENCES 子句），
                    // 但 M037 末尾未自恢复，PRAGMA 是**连接级**状态——若不在此统一复位，
                    // 迁移完成后这条长连接上任何后续 ALTER TABLE ... RENAME 都会沿用旧语义，
                    // 把子表外键指向已改名 / 已删除的表（静默缺陷，仅在未来重构时爆发）。
                    statement.execute("PRAGMA legacy_alter_table=OFF")
                }
            }
        }
    }
}

/** RFC 3339 UTC 毫秒精度时间（手册 2.9 / R28）；全部以服务端时钟为准。 */
object UtcClock {
    private val FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    fun now(): String = FORMAT.format(Instant.now())

    fun nowFileStamp(): String = FORMAT.format(Instant.now()).replace(":", "").replace("-", "").replace(".", "")

    /** RFC 3339 毫秒时间戳算术（会话 / 凭证 / 邀请码等到期时间统一入口）。 */
    fun plusSeconds(rfc3339Millis: String, seconds: Long): String =
        FORMAT.format(Instant.parse(rfc3339Millis).plusSeconds(seconds))
}
