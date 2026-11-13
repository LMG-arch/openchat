package openchat.persistence

import openchat.contracts.error.OchErrorCode

/**
 * 持久化层失败统一携带契约登记的 OCH- 错误码（手册 R03 / R09：禁止裸异常与未登记错误码）。
 * 错误码映射（本层只使用已登记码，不发明新码）：
 * - OCH-1007 输入错误：数据目录 / 派生路径配置非法（CFG-64 / CFG-08 / CFG-09），消息点名变量名。
 * - OCH-7002 迁移失败：迁移批次执行失败、已发布迁移校验值漂移、降级运行、数据库完整性校验失败；
 *   启动失败并保留原库不动，禁止半迁移状态继续服务。
 * - OCH-7001 数据库快照失败：一致性快照创建 / 校验失败，含备份输出目录落在数据根目录内（CFG-10）。
 */
class PersistenceException(
    val errorCode: OchErrorCode,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    companion object {
        const val DATA_DIR_VAR = "OCH_DATA_DIR"
        const val DB_PATH_VAR = "OCH_DB_SQLITE_PATH"
        const val MEDIA_DIR_VAR = "OCH_MEDIA_DIR"
        const val BACKUP_DIR_VAR = "OCH_BACKUP_DIR"
    }
}
