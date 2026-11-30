package openchat.backup

import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * 恢复清单路径守卫（D-A-424）。
 *
 * 清单是恢复侧唯一入口，其中的 `path` 字段全部由包内 `manifest.json` 提供。恢复流程
 * 之前直接把这些字符串交给 `Path.resolve`：含 `..` 或绝对路径时解析结果会越出包目录
 * / 暂存目录，可读取包外任意文件，并在解包阶段向暂存目录之外写任意文件。
 *
 * 因此所有清单路径必须先通过本守卫：只接受**位于给定基准目录之内**的相对路径。
 * 守卫是纯函数，便于逐例判据；生产流程在预检阶段调用，越界即拒绝且不改动任何数据。
 */
object ManifestPathGuard {

    /**
     * 校验一个清单路径。
     *
     * @param raw 清单里的原始字符串（允许 `\`，按 `/` 归一）
     * @param base 该路径必须落在其内的基准目录（包目录或目标媒体目录）
     * @return null 表示安全；否则为不含歧义的拒绝原因
     */
    fun problem(raw: String, base: Path): String? {
        if (raw.isBlank()) return "路径为空"
        val portable = raw.replace('\\', '/')
        val relative = try {
            Path.of(portable)
        } catch (exc: InvalidPathException) {
            return "路径无法解析（${exc.message}）"
        }
        if (relative.isAbsolute) return "必须是相对路径，不得是绝对路径"
        val boundary = base.toAbsolutePath().normalize()
        val resolved = boundary.resolve(relative).normalize()
        if (resolved == boundary) return "不得指向基准目录本身"
        if (!resolved.startsWith(boundary)) {
            return "解析后越出基准目录（解析为 $resolved，基准 $boundary）"
        }
        return null
    }

    /**
     * 逐项检查清单的全部路径字段，返回带字段名的首个问题；null 表示全部安全。
     *
     * `database.path` 与 `media[].chunks[].path` 是**包内**相对路径，基准为包目录；
     * `media[].path` 是**媒体目录内**相对路径，基准为恢复后的媒体目录。
     */
    fun firstProblem(manifest: BackupManifest, packageBase: Path, mediaBase: Path): String? {
        problem(manifest.database.path, packageBase)?.let {
            return "database.path=${manifest.database.path}：$it"
        }
        for ((index, entry) in manifest.media.withIndex()) {
            problem(entry.path, mediaBase)?.let {
                return "media[$index].path=${entry.path}：$it"
            }
            for ((chunkIndex, chunk) in entry.chunks.withIndex()) {
                problem(chunk.path, packageBase)?.let {
                    return "media[$index].chunks[$chunkIndex].path=${chunk.path}：$it"
                }
            }
        }
        return null
    }
}
