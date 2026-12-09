package openchat.core.infra

import java.util.concurrent.ConcurrentHashMap

/**
 * 资源保护限流骨架（手册 2.10 / CFG-31 / CFG-35 / H11 / T-P1-08）。
 *
 * - 只保护资源，不评判聊天内容或社交行为；阈值对所有账号完全一致（H11），禁止分档；
 * - 语义取 CFG-31 口径「次 / 分钟」：按调用方固定 60 秒窗口计数，窗口随时间推进自动重置；
 * - 时钟由调用方注入（[nowMillis]），测试与未来多实例部署可替换时间源；
 * - 触发不静默丢弃：调用方收到 OCH-5001（retryable=true）与建议退避（CFG-35），
 *   并经 [ResourceProtectionBus] 产出资源保护事实（事件信封随 T-P2-05 接线）；
 * - 存储上限 / 连接数 / 媒体大小 / 补拉上限四类资源保护随 T-P5-03 完整实现，
 *   届时复用同一触发语义与退避口径（计划书 WBS T-P5-03）。
 */
class RateLimiter(private val limitPerMinute: Int) {

    init {
        require(limitPerMinute > 0) { "OCH_LIMIT_REQUESTS_PER_MINUTE（CFG-31）必须为正整数，缺失或非法时启动失败" }
    }

    /** 单次速率判定结果。 */
    data class Decision(
        val allowed: Boolean,
        val limit: Long,
        val remaining: Long,
        /** 距窗口重置剩余秒数；仅拒绝时必填，允许时省略（手册 2.4：缺失省略不填假值）。 */
        val resetAfterSeconds: Long?,
    )

    private data class Window(val startMillis: Long, var count: Int)

    private val windows = ConcurrentHashMap<String, Window>()

    /** 消耗一个配额；超限拒绝并返回重置剩余时间。**允许的请求也计入窗口**（消耗即计数）。 */
    fun consume(callerKey: String, nowMillis: Long, windowMillis: Long = 60_000L): Decision {
        val start = nowMillis - (nowMillis % windowMillis)
        if (windows.size > EVICT_THRESHOLD) {
            windows.entries.removeIf { it.value.startMillis < start }
        }
        var decision: Decision? = null
        windows.compute(callerKey) { _, current ->
            val window = if (current == null || current.startMillis != start) Window(start, 0) else current
            window.count += 1
            decision = if (window.count > limitPerMinute) {
                Decision(
                    allowed = false,
                    limit = limitPerMinute.toLong(),
                    remaining = 0,
                    resetAfterSeconds = (window.startMillis + windowMillis - nowMillis + 999) / 1000,
                )
            } else {
                Decision(
                    allowed = true,
                    limit = limitPerMinute.toLong(),
                    remaining = (limitPerMinute - window.count).toLong(),
                    resetAfterSeconds = null,
                )
            }
            window
        }
        return decision!!
    }

    /** 读取当前窗口余量，不消耗配额（响应 meta.rate_limit 回填用）。 */
    fun peek(callerKey: String, nowMillis: Long, windowMillis: Long = 60_000L): Decision {
        val start = nowMillis - (nowMillis % windowMillis)
        val current = windows[callerKey]
        val used = if (current != null && current.startMillis == start) current.count else 0
        return Decision(
            allowed = used < limitPerMinute,
            limit = limitPerMinute.toLong(),
            remaining = (limitPerMinute - used).coerceAtLeast(0).toLong(),
            resetAfterSeconds = null,
        )
    }

    companion object {
        private const val EVICT_THRESHOLD = 1024
    }
}
