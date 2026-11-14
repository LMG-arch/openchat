package openchat.core.auth

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 凭证失效传播总线（H07：吊销 / 停用后立即断 WebSocket、停 Webhook）。
 *
 * 领域层只负责「凭证状态已变」这一事实，不依赖 WebSocket / Webhook 实现：
 * 连接层与投递层各自订阅，后续 T-P2-06 / T-P2-07 落地时接上即可，无需改动凭据服务。
 * 订阅返回 [AutoCloseable]，便于测试与热重启时解除订阅，不残留监听器。
 */
class CredentialInvalidationBus {

    private val listeners = CopyOnWriteArrayList<CredentialInvalidationListener>()

    fun subscribe(listener: CredentialInvalidationListener): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    /** 当前订阅者数量（诊断与测试用）。 */
    fun subscriberCount(): Int = listeners.size

    /**
     * 同步广播失效事件：依次调用每个监听器，逐个隔离故障后汇总返回，
     * 保证一个监听器抛异常不会让其余通道漏收（双通道一致性，H20）。
     */
    fun publish(invalidation: CredentialInvalidation): List<Throwable> {
        val failures = mutableListOf<Throwable>()
        for (listener in listeners) {
            try {
                listener.onCredentialInvalidated(invalidation)
            } catch (exc: Exception) {
                failures.add(exc)
            }
        }
        return failures
    }
}
