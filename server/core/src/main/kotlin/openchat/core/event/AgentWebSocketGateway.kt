package openchat.core.event

import openchat.contracts.error.OchErrorCode
import openchat.core.auth.CredentialInvalidation
import openchat.core.auth.CredentialInvalidationBus
import java.util.concurrent.ConcurrentHashMap

/** 单账号 WebSocket 连接数超过 OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT（CFG-33，OCH-5003）。 */
class WsConnectionLimitException(val accountId: String, val limit: Int) :
    RuntimeException("WebSocket 连接数超限（CFG-33）: account=$accountId limit=$limit") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_5003
}

/** 补拉显式 limit 超过 OCH_EVENT_PULL_MAX_COUNT（CFG-19，OCH-5005，retryable）。 */
class WsPullLimitException(val requested: Int, val max: Int) :
    RuntimeException("事件补拉 limit 超限（CFG-19）: requested=$requested max=$max") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_5005
}

/**
 * Agent WebSocket 连接登记（T-P2-07 / 手册 FG-16 / 规格 7.8）。
 *
 * 判据锚点：
 * - 连接数限制（CFG-33）：单账号同时连接数上限在注册时检查——超限拒绝新连接并抛
 *   [WsConnectionLimitException]（OCH-5003，retryable + 建议退避），不踢已有连接；
 * - 凭证吊销 / 停用 / 轮换立即断开（H07 / FR-ACC-014）：订阅 [CredentialInvalidationBus]，
 *   按凭证精确匹配已登记连接并立即触发调用方注册的关闭回调（关闭码 4403）；注册回调
 *   而非直接持有会话——本类不依赖任何 WebSocket 实现（与失效总线同口径，core 不 import 连接层）；
 * - 连接只代表通道状态，不代表对方已理解（手册 2.11）：本类不做任何「已理解」推断。
 */
class WsConnectionRegistry(
    /** CFG-33 单账号连接数上限（部署必填，正整数）。 */
    private val maxPerAccount: Int,
    private val invalidationBus: CredentialInvalidationBus,
) : AutoCloseable {

    data class Registration(val connectionId: String, val accountId: String, val credentialId: String)

    private val connections = ConcurrentHashMap<String, Registration>()
    private val closers = ConcurrentHashMap<String, (CredentialInvalidation) -> Unit>()
    private val busSubscription: AutoCloseable = invalidationBus.subscribe(::onInvalidated)

    init {
        require(maxPerAccount > 0) { "WebSocket 连接数上限（CFG-33）必须为正整数: $maxPerAccount" }
    }

    /**
     * 登记一条已认证连接：超过 CFG-33 上限抛 [WsConnectionLimitException]。
     * [closer] 在凭证失效时由失效总线线程调用（吊销 / 停用 / 轮换，H07）。
     */
    fun register(
        accountId: String,
        credentialId: String,
        connectionId: String,
        closer: (CredentialInvalidation) -> Unit,
    ): Registration {
        val current = connections.values.count { it.accountId == accountId }
        if (current >= maxPerAccount) throw WsConnectionLimitException(accountId, maxPerAccount)
        val registration = Registration(connectionId, accountId, credentialId)
        connections[connectionId] = registration
        closers[connectionId] = closer
        return registration
    }

    fun unregister(connectionId: String) {
        connections.remove(connectionId)
        closers.remove(connectionId)
    }

    /** 账号当前活跃连接快照（诊断与测试用）。 */
    fun connectionsForAccount(accountId: String): List<Registration> =
        connections.values.filter { it.accountId == accountId }.sortedBy { it.connectionId }

    /** 全部活跃连接数（诊断与测试用）。 */
    fun size(): Int = connections.size

    private fun onInvalidated(invalidation: CredentialInvalidation) {
        connections.values
            .filter { it.credentialId == invalidation.credentialId }
            .forEach { registration ->
                val closer = closers.remove(registration.connectionId) ?: return@forEach
                connections.remove(registration.connectionId)
                closer(invalidation)
            }
    }

    /** 解除失效总线订阅（测试与停机用，不残留监听器）。 */
    override fun close() {
        busSubscription.close()
        connections.clear()
        closers.clear()
    }
}

/**
 * Agent 事件补拉服务（T-P2-07 / FG-16 断线游标恢复 / 规格 19.2 CFG-19）。
 *
 * 判据锚点：
 * - 断线恢复不丢事件：客户端重连后携带自己的游标（最后收到的 server_cursor），
 *   服务端从游标之后按升序补齐（事件流 = 全局全序，D-A-044），同一游标重复补拉
 *   返回同一结果（补拉按游标幂等，手册 FG-16）；
 * - 单次补拉上限（CFG-19，冻结值 200）：limit 缺省取上限；显式 limit 超过上限抛
 *   [WsPullLimitException]（OCH-5005），不静默截断（规格 I.6）；
 * - 事件保留缺口（CFG-17 / 18 清理后）由事件清理任务在补拉响应中明确告知，
 *   本服务不做伪装完整历史的处理（清理归口见 D-A-050）。
 */
class AgentEventPullService(
    private val events: EventService,
    /** CFG-19 OCH_EVENT_PULL_MAX_COUNT（部署必填，正整数）。 */
    private val pullMaxCount: Int,
) {
    init {
        require(pullMaxCount > 0) { "事件补拉上限（CFG-19）必须为正整数: $pullMaxCount" }
    }

    data class PullPage(val events: List<EventRow>, val nextCursor: Long)

    /**
     * 从 [afterServerSeq] 之后补拉（升序）。[limit] 为 null 时取 CFG-19 上限；
     * 显式 [limit] 超过上限抛 [WsPullLimitException]（连接不断开，可改小重试）。
     */
    fun pull(accountId: String, afterServerSeq: Long, limit: Int? = null): PullPage {
        val effective = limit ?: pullMaxCount
        if (limit != null && limit > pullMaxCount) throw WsPullLimitException(limit, pullMaxCount)
        val rows = events.eventsAfter(accountId, afterServerSeq, effective)
        return PullPage(rows, rows.lastOrNull()?.serverSeq ?: afterServerSeq)
    }

    /** CFG-19 上限值（连接层实时推送单轮读取上限与补拉缺省共用同一口径）。 */
    fun maxCount(): Int = pullMaxCount
}
