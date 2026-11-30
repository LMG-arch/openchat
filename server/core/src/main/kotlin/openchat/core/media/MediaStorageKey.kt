package openchat.core.media

import java.nio.file.Path

/**
 * 受控存储键（`media_asset.storage_key`）的形态与包含校验。
 *
 * 库内 storage_key 由服务端生成为 `originals/<media_id>`，但数据库内容并非天然可信：
 * 恢复功能接受外部备份包，攻击者或损坏包可重算清单哈希后携带任意 storage_key。
 * 任何把该值拼进 `mediaDir.resolve(...)` 的读写删动作都必须先经本守卫，
 * 与 D-A-424（清单路径）、D-A-426（库内 server_id 拼路径）的边界原则一致。
 */
object MediaStorageKey {

    private const val PREFIX = "originals/"
    private const val MAX_LENGTH = 512

    /** 返回不安全原因；安全键返回 null。消息不嵌入原值，避免日志注入。 */
    fun problem(raw: String?): String? {
        if (raw == null || raw.isBlank()) return "为空"
        if (raw.length > MAX_LENGTH) return "过长"
        if (raw.any { it == '\u0000' || it.code < 0x20 }) return "含控制字符"
        if (raw.contains('\\')) return "含反斜杠"
        if (raw.startsWith("/")) return "是绝对路径"
        if (raw.contains(':')) return "含盘符或流分隔符"
        if (!raw.startsWith(PREFIX)) return "不在 originals/ 目录之下"
        val segments = raw.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return "含空路径段或上级路径段"
        return null
    }

    /**
     * 把受控存储键解析为受控媒体目录内的绝对路径；不安全或越界即抛平台错误（OCH-7005）。
     * 合法键 `originals/<media_id>` 的解析结果与直接 `mediaDir.resolve(raw)` 逐字节一致。
     */
    fun resolveWithin(mediaDir: Path, raw: String): Path {
        val issue = problem(raw)
        if (issue != null) {
            throw IllegalStateException("受控存储键不安全（$issue），拒绝访问（OCH-7005）")
        }
        val base = mediaDir.toAbsolutePath().normalize()
        val target = base.resolve(raw).normalize()
        if (target == base || !target.startsWith(base)) {
            throw IllegalStateException("受控存储键越出受控媒体目录，拒绝访问（OCH-7005）")
        }
        return target
    }
}
