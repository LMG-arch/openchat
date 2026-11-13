package openchat.persistence

import java.nio.file.Files
import java.nio.file.Path

/** 测试支撑：在 `build/test-data`（构建输出，不进 Git）内创建隔离的临时数据目录。 */
object TestDirs {
    private val base: Path = Path.of("build", "test-data").toAbsolutePath()

    fun newRoot(label: String): Path {
        val dir = base.resolve("${label}-${System.nanoTime()}")
        Files.createDirectories(dir)
        return dir
    }

    /** 删除某个测试目录（仅限 build/test-data 之下）。 */
    fun delete(dir: Path) {
        val normalized = dir.toAbsolutePath().normalize()
        require(normalized.startsWith(base.toAbsolutePath().normalize())) {
            "refusing to delete outside build/test-data: $normalized"
        }
        if (!Files.exists(normalized)) return
        // Windows 下 WAL 句柄释放可能有短暂延迟，删除失败时短暂重试
        for (attempt in 1..5) {
            try {
                Files.walk(normalized).use { stream ->
                    stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
                return
            } catch (exc: java.nio.file.FileSystemException) {
                if (attempt == 5) throw exc
                Thread.sleep(100)
            }
        }
    }
}
