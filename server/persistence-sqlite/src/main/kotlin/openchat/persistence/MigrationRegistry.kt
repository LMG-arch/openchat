package openchat.persistence

import openchat.contracts.error.OchErrorCode
import java.io.IOException
import java.security.MessageDigest

/**
 * 单个迁移：版本号单调递增，SQL 文本与其 sha256 校验值绑定（手册 R30：迁移不可变、可校验）。
 */
data class Migration(
    val version: Int,
    val name: String,
    val fileName: String,
    val sql: String,
    val checksum: String,
)

/**
 * 迁移注册表。内嵌注册表从 classpath 的 `migrations/MANIFEST.txt` 装载：
 * 每行 `M0xx_<name>.sql <sha256>`；资源内容哈希与登记值不一致即判定迁移被篡改，
 * 拒绝启动（R30 / R81：迁移哈希比对）。Android 与 JVM 共用同一套文件（计划书 5.1）。
 */
class MigrationRegistry private constructor(
    val migrations: List<Migration>,
) {
    companion object {
        const val RESOURCE_DIR = "/migrations"
        const val MANIFEST_FILE = "MANIFEST.txt"
        private val FILE_NAME_RE = Regex("""^M(\d{3})_([a-z0-9_]+)\.sql$""")

        fun embedded(): MigrationRegistry =
            fromManifestText(readResource("$RESOURCE_DIR/$MANIFEST_FILE")) { fileName ->
                readResource("$RESOURCE_DIR/$fileName")
            }
        /**
         * 从清单文本构建注册表：校验文件名格式、版本连续性（从 1 开始无缺口）、
         * SQL 内容 sha256 与登记值一致；任一不满足即迁移被篡改或登记缺失，拒绝启动。
         */
        fun fromManifestText(
            manifestText: String,
            loadSql: (String) -> String,
        ): MigrationRegistry {
            val migrations = mutableListOf<Migration>()
            for ((index, rawLine) in manifestText.lines().withIndex()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(Regex("\\s+"))
                if (parts.size != 2) {
                    throw migrationError("迁移清单第 ${index + 1} 行格式非法（应为 '<file> <sha256>'）：'$line'")
                }
                val (fileName, expectedChecksum) = parts[0] to parts[1]
                val match = FILE_NAME_RE.matchEntire(fileName)
                    ?: throw migrationError("迁移文件名不符合 M0xx_<name>.sql 约定：'$fileName'")
                if (!Regex("^[0-9a-f]{64}$").matches(expectedChecksum)) {
                    throw migrationError("迁移清单校验值不是 sha256 hex：'$fileName' -> '$expectedChecksum'")
                }
                val sql = try {
                    loadSql(fileName)
                } catch (exc: IOException) {
                    throw migrationError("迁移文件缺失：'$fileName'（清单已登记但资源不存在）", exc)
                }
                // 哈希与执行统一使用 LF 规范化文本：checkout 模式差异不得造成迁移校验值漂移。
                val normalized = sql.replace("\r\n", "\n")
                val actual = sha256Hex(normalized.toByteArray(Charsets.UTF_8))
                if (actual != expectedChecksum) {
                    throw migrationError(
                        "已发布迁移被修改（R30 迁移不可变）：'$fileName' 清单校验值 $expectedChecksum != 实际 $actual",
                    )
                }
                migrations.add(
                    Migration(
                        version = match.groupValues[1].toInt(),
                        name = "M${match.groupValues[1]}_${match.groupValues[2]}",
                        fileName = fileName,
                        sql = normalized,
                        checksum = expectedChecksum,
                    ),
                )
            }
            if (migrations.isEmpty()) {
                throw migrationError("迁移清单为空：至少需要 M001")
            }
            return ofMigrations(migrations.toList())
        }

        /** 显式注册表入口：校验版本连续性（从 1 开始无缺口）后构建；供测试注入使用。 */
        fun ofMigrations(migrations: List<Migration>): MigrationRegistry {
            if (migrations.isEmpty()) {
                throw migrationError("迁移注册表为空：至少需要 M001")
            }
            migrations.forEachIndexed { i, migration ->
                if (migration.version != i + 1) {
                    throw migrationError(
                        "迁移版本必须从 1 开始连续无缺口（计划书 5.1）：第 ${i + 1} 项是 M${migration.version}",
                    )
                }
            }
            return MigrationRegistry(migrations.toList())
        }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun readResource(path: String): String {
            val stream = MigrationRegistry::class.java.getResourceAsStream(path)
                ?: throw IOException("classpath 资源不存在：$path")
            return stream.use { it.readBytes().toString(Charsets.UTF_8) }
        }

        private fun migrationError(detail: String, cause: Throwable? = null): PersistenceException =
            PersistenceException(OchErrorCode.OCH_7002, "迁移失败（OCH-7002）：$detail", cause)
    }

    val latestVersion: Int get() = migrations.last().version
}
