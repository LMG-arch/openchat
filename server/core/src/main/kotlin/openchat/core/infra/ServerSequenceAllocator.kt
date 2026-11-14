package openchat.core.infra

import java.sql.Connection
import java.sql.SQLException

/**
 * 服务端全局单调序号分配器（计划书 4.1 / M018 server_sequence）。
 *
 * 在调用方事务连接内「UPDATE 抢占 + SELECT 回读」分配：SQLite 单写者模型下，
 * 同事务内先 UPDATE 后 SELECT 天然串行，序号无缺口递增；用于消息顺序、
 * 并发写入冲突判定与事件游标（事件批次落库后复用同一事实源）。
 */
object ServerSequenceAllocator {

    /** 分配下一个全局序号；必须在写事务内调用（与业务写入同事务，计划书 4.2 第 6 步）。 */
    fun next(connection: Connection, now: String): Long {
        connection.prepareStatement(
            "INSERT INTO server_sequence (seq_name, current_value, updated_at) " +
                "VALUES ('global', 0, ?) ON CONFLICT(seq_name) DO NOTHING",
        ).use { statement ->
            statement.setString(1, now)
            statement.executeUpdate()
        }
        connection.prepareStatement(
            "UPDATE server_sequence SET current_value = current_value + 1, " +
                "updated_at = ?, row_version = row_version + 1 WHERE seq_name = 'global'",
        ).use { statement ->
            statement.setString(1, now)
            val updated = statement.executeUpdate()
            if (updated != 1) throw SQLException("server_sequence 全局行缺失，无法分配序号")
        }
        connection.prepareStatement(
            "SELECT current_value FROM server_sequence WHERE seq_name = 'global'",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw SQLException("server_sequence 全局行缺失，无法分配序号")
                return rs.getLong(1)
            }
        }
    }
}
