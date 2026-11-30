package openchat.backup

import java.sql.Connection

/**
 * 清单表名守卫（D-A-425）。
 *
 * 备份校验与恢复核对把清单 `tables[].name` 直接拼进 `SELECT COUNT(*) FROM <name>`。
 * 清单来自备份包内的 `manifest.json`，是外部输入：恶意或损坏清单可借表名注入任意 SQL
 * （例如读取 `sqlite_master`）。因此表名必须先满足 SQL 普通标识符形态，并且必须是目标
 * 数据库里**实际存在的用户表**；不满足时不得执行任何拼接查询。
 */
object ManifestTableGuard {

    private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /**
     * 校验一个原始表名。
     *
     * @return null 表示安全；否则为不含歧义的拒绝原因
     */
    fun problem(raw: String): String? {
        if (raw.isBlank()) return "表名为空"
        if (raw.length > 128) return "表名过长（${raw.length} 字符）"
        if (!IDENTIFIER.matches(raw)) return "表名不是安全标识符：$raw"
        return null
    }

    /** 逐项检查清单表名，返回带字段名的首个问题；null 表示全部安全。 */
    fun firstProblem(tables: List<BackupTableCount>): String? {
        for ((index, table) in tables.withIndex()) {
            problem(table.name)?.let { return "tables[$index].name=${table.name}：$it" }
        }
        return null
    }

    /** 读取连接内真实用户表名（`type='table'` 且排除 `sqlite_` 内部表）。 */
    fun userTables(connection: Connection): Set<String> {
        val names = mutableSetOf<String>()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
                while (rs.next()) {
                    val name = rs.getString(1) ?: continue
                    if (!name.startsWith("sqlite_")) names.add(name)
                }
            }
        }
        return names
    }
}
