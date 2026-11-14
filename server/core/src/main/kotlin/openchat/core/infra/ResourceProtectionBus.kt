package openchat.core.infra

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 资源保护事实总线（手册 2.10：触发限流必须写入资源保护事件，不静默丢弃）。
 *
 * 领域层只产出「资源保护已触发」这一事实（error.resource_protection_triggered，
 * contracts/events.yaml 已登记），不依赖事件投递实现：EventDelivery 层（T-P2-05）
 * 落地时订阅本总线即可写入不可变事件，无需改动限流实现。
 * 设计与 [openchat.core.auth.CredentialInvalidationBus] 同一口径：同步广播、
 * 逐监听器隔离故障，返回失败清单供调用方显式暴露（R13）。
 */
class ResourceProtectionBus {

    /** 资源保护触发事实（限流骨架阶段唯一触发源是请求速率，CFG-31）。 */
    data class ProtectionTriggered(
        val accountId: String,
        val kind: String, // 契约登记触发类型；限流骨架固定 "rate_limit"
        val endpoint: String,
        val limit: Long,
        val retryAfterSeconds: Long,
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
