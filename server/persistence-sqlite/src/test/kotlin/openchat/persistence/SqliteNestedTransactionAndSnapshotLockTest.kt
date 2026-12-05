package openchat.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.equals.shouldBeEqual
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * D-A-532 SQLite 嵌套事务回滚原子性与在线快照锁互斥判据（P0-2 行为验证）。
 */
class SqliteNestedTransactionAndSnapshotLockTest {

    private val roots = mutableListOf<Path>()

    private fun newRoot(): DataRoot {
        val dir = TestDirs.newRoot("sqlite-nested-lock")
        roots.add(dir)
        val root = DataRoot.of(dir.resolve("data"), resolvedFrom = "test")
        SqliteDatabase.open(root).use { }
        return root
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { TestDirs.delete(it) }
        roots.clear()
    }

    @Test
    fun `nested transaction does not prematurely commit outer transaction when outer rolls back`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            shouldThrow<IllegalStateException> {
                db.transaction { outerConn ->
                    outerConn.createStatement().use { st ->
                        st.executeUpdate(validApiRequestInsert())
                    }
                    // 内层事务正常返回，绝不可提前 commit 共享 JDBC 连接
                    db.transaction { innerConn ->
                        innerConn.createStatement().use { st ->
                            st.executeUpdate(validThemeInsert())
                        }
                    }
                    throw IllegalStateException("outer rollback trigger")
                }
            }

            // 外层异常回滚后，外层和内层写入必须全部不可见
            db.connection.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM api_request").use { rs ->
                    rs.next()
                    rs.getInt(1) shouldBeEqual 0
                }
                st.executeQuery("SELECT COUNT(*) FROM theme_definition").use { rs ->
                    rs.next()
                    rs.getInt(1) shouldBeEqual 0
                }
            }
        }
    }

    @Test
    fun `concurrent consistent snapshot waits for open transaction lock instead of failing VACUUM INTO`() {
        val root = newRoot()
        SqliteDatabase.open(root).use { db ->
            val txEntered = CountDownLatch(1)
            val txProceed = CountDownLatch(1)
            val writerError = AtomicReference<Throwable?>(null)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val writerFuture = pool.submit {
                    try {
                        db.transaction { conn ->
                            conn.createStatement().use { st ->
                                st.executeUpdate(validApiRequestInsert())
                            }
                            txEntered.countDown()
                            txProceed.await(5, TimeUnit.SECONDS)
                        }
                    } catch (exc: Throwable) {
                        writerError.set(exc)
                    }
                }
                txEntered.await(5, TimeUnit.SECONDS) shouldBeEqual true

                val snapshotFuture = pool.submit<SnapshotResult> {
                    db.createConsistentSnapshot(root.backupDefaultDir)
                }
                // 保持外层事务开启一段时间，让快照线程尝试切入并发执行
                Thread.sleep(200)
                txProceed.countDown()

                writerFuture.get(10, TimeUnit.SECONDS)
                if (writerError.get() != null) {
                    throw AssertionError("writer failed", writerError.get())
                }
                val snapshot = snapshotFuture.get(10, TimeUnit.SECONDS)
                Files.exists(snapshot.file) shouldBeEqual true
            } finally {
                pool.shutdownNow()
            }
        }
    }

    private fun validApiRequestInsert(): String {
        val now = UtcClock.now()
        return """
            INSERT INTO api_request (
                request_id, account_id, credential_id, source, endpoint, result,
                idempotency_key, request_params_redacted, occurred_at, created_at, updated_at
            ) VALUES (
                '01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d91', null, null, 'admin', 'GET /healthz', 'ok',
                null, '{}', '$now', '$now', '$now'
            )
        """.trimIndent()
    }

    private fun validThemeInsert(): String {
        val now = UtcClock.now()
        return """
            INSERT INTO theme_definition (
                theme_id, theme_version, design_tokens, resource_manifest, compat_range,
                status, created_at, updated_at, source
            ) VALUES (
                '01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d92', 1, '{"color.accent":"#3355ff"}',
                '{"icons":["chat","contacts"]}', 'contract 0.1.x', 'active',
                '$now', '$now', 'admin'
            )
        """.trimIndent()
    }
}
