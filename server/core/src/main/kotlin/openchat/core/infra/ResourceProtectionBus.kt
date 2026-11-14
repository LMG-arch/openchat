package openchat.core.infra

import openchat.contracts.model.Source
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 资源保护事实总线（手册 2.10：触发限流必须写入资源保护事件，不静默丢弃）。
 *
 * 领域层只产出「资源保护已触发」这一事实（error.resource_protection_triggered，
 * contracts/events.yaml 已登记），不依赖事件投递实现：[ResourceProtectionEventWriter]
 * 订阅本总线写入不可变事件行（T-P5-03 五类触发源全部接线：请求速率 / 媒体大小 /
 * 存储上限 / WS 连接数 / 事件补拉）。
 * 设计与 [openchat.core.auth.CredentialInvalidationBus] 同一口径：同步广播、
 * 逐监听器隔离故障，返回失败清单供调用方显式暴露（R13）。
 */
class ResourceProtectionBus {

    /**
     * 资源保护触发事实（手册 2.10 五类触发源，kind 取 snake_case 触发类别）。
     * [limit] 为该类资源的登记限额（未知时 null，如媒体大小异常未携带结构化限额）；
     * [retryAfterSeconds] 仅可重试类触发提供（CFG-35），不可重试类（OCH-5002 / 5004）为 null。
     */
    data class ProtectionTriggered(
        val accountId: String,
        val kind: String,
        val endpoint: String?,
        val limit: Long?,
        val retryAfterSeconds: Long?,
        val source: Source,
        val occurredAt: String,
    )

    fun interface Listener {
        fun onProtectionTriggered(triggered: ProtectionTriggered)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun subscribe(listener: Listener): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    fun subscriberCount(): Int = listeners.size

    /** 同步广播：逐监听器隔离故障，部分失败汇总返回，不阻塞限流判定主路径。 */
    fun publish(triggered: ProtectionTriggered): List<Throwable> {
        val failures = mutableListOf<Throwable>()
        for (listener in listeners) {
            try {
                listener.onProtectionTriggered(triggered)
            } catch (exc: Exception) {
                failures.add(exc)
            }
        }
        return failures
    }
}
