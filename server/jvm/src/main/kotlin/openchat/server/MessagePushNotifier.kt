package openchat.server

import openchat.adapters.push.PushDeliveryRequest
import openchat.adapters.push.PushDispatchOutcome
import openchat.adapters.push.PushNotificationDispatcher
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 新消息的系统通知触发器（T-P5-08 / 规格 C26、637 行、1937 行 / CFG-45、CFG-46）。
 *
 * 判据锚点：
 * - **未配置推送 = 核心聊天完全不受影响**：未配置时 [enabled] 为 false，[notifyNewMessage]
 *   直接返回且**不排队、不建线程、不查表**——消息写路径对推送的存在毫无感知；
 * - **推送失败不阻塞消息入库或事件投递**（规格 1937 行）：本类只在消息写事务已提交之后
 *   被调用，且分派经独立执行器与有界队列，队列满时按「尽力而为」丢弃并计数，绝不反压
 *   写路径；分派内的一切异常由 [PushNotificationDispatcher.dispatch] 收敛，不向调用方传播；
 * - **推送载荷不含消息正文**（规格 637 行「通知不保存业务主数据」/ SEC-010 脱敏口径）：
 *   通知只携带 message_id 与 conversation_id 作为取数线索，正文由客户端按同步游标获取；
 * - 诚实边界（D-A-088）：设备令牌登记面尚无契约登记路由，本任务不发明接口；
 *   适配器按接收账号自行解决投递目标，真实厂商通道随 T-P8-01 三态接入登记。
 */
class MessagePushNotifier(
    private val dispatcher: PushNotificationDispatcher,
    /** 分派执行器（默认单线程守护线程 + 有界队列；测试注入直跑执行器以获得确定性）。 */
    private val executor: Executor = defaultExecutor(),
    /**
     * 在线状态派生（T-P6-06 / FR-STS-002「离线 / 隐身只改变在线可见性与推送行为」）：
     * 为 null 时不做状态判定（既有调用点行为零变化）；装配后只有 `online` 的接收账号
     * 会收到系统通知。**只影响通知渠道，不影响消息入库、事件投递与任何授权判定**。
     */
    private val pushable: ((String) -> Boolean)? = null,
    /**
     * 令牌解析钩子（KI-011 / 规格 637 行）：返回该账号当前全部活跃推送令牌。
     * 为 null 时沿用既有行为（按接收账号整条投递一次，适配器自行解决目标）；
     * 装配后一条通知对每个活跃令牌各投递一次，通知 ID = `messageId + ":" + tokenId`
     * （同一条通知重发同 ID，接收端可去重）。
     *
     * **未配置推送时本钩子根本不调用**（[notifyNewMessage] 首行即按 `configured` 返回，
     * 零查表——D-A-088(c) 未配置代价为零的语义不变）。
     */
    private val tokensFor: ((String) -> List<String>)? = null,
    /**
     * 令牌失效自愈回调（KI-011）：适配器报**不可重试**失败时把该令牌标记撤销
     * （M034 `revoked_at`），保留行可追溯；可重试失败不动令牌。为 null 时不自愈。
     * 回调异常一律吞掉（自愈失败不得影响消息与事件投递）。
     */
    private val onTokenRejected: ((String, String) -> Unit)? = null,
) {

    /** CFG-45 是否已配置（未配置时代价为零，可安全在热路径上判定）。 */
    val enabled: Boolean get() = dispatcher.configured

    private val delivered = AtomicLong()
    private val suppressed = AtomicLong()
    private val failed = AtomicLong()
    private val dropped = AtomicLong()

    /** 已成功投递条数（诊断 / 验收观测；不含业务数据）。 */
    fun deliveredCount(): Long = delivered.get()

    /** 失败条数（含适配器异常；不影响核心聊天）。 */
    fun failedCount(): Long = failed.get()

    /** 队列饱和丢弃条数（尽力而为；不反压写路径）。 */
    fun droppedCount(): Long = dropped.get()

    /** 因接收账号离线 / 隐身而按 FR-STS-002 抑制的通知条数（只影响通知渠道）。 */
    fun suppressedCount(): Long = suppressed.get()

    /**
     * 一条消息写入事务提交后调用：把「有新消息」这一事实排入通知队列。
     * 未配置立即返回；任何异常都不向调用方传播（消息结果已经成功返回给客户端）。
     */
    fun notifyNewMessage(recipientAccountId: String, conversationId: String, messageId: String) {
        if (!dispatcher.configured) return
        // FR-STS-002：离线 / 隐身的账号不发系统通知（只影响通知渠道，不影响消息与事件投递）
        if (pushable?.invoke(recipientAccountId) == false) {
            suppressed.incrementAndGet()
            return
        }
        // 令牌解析：未装配钩子时沿用既有单条投递（适配器自行解决目标）；
        // 装配后对每个活跃令牌各投递一次（无活跃令牌 = 无通知目标，合法降级，不是失败）。
        val tokenIds = try {
            tokensFor?.invoke(recipientAccountId)
        } catch (exc: Throwable) {
            // 解析失败只影响通知渠道：记一次失败并返回，绝不向消息写路径抛
            failed.incrementAndGet()
            return
        }
        val targets: List<String?> = tokenIds?.takeIf { it.isNotEmpty() } ?: listOf(null)
        try {
            executor.execute {
                targets.forEach { tokenId ->
                    val request = PushDeliveryRequest(
                        notificationId = if (tokenId == null) messageId else "$messageId:$tokenId",
                        recipientAccountId = recipientAccountId,
                        title = "新消息",
                        body = "",
                        data = buildMap {
                            put("conversation_id", conversationId)
                            put("message_id", messageId)
                            if (tokenId != null) put("token_id", tokenId)
                        },
                    )
                    // 单次投递：结果只判定一次，绝不重复 dispatch（同一条通知不得投递两遍）
                    when (val outcome = dispatcher.dispatch(request)) {
                        is PushDispatchOutcome.Delivered -> delivered.incrementAndGet()
                        is PushDispatchOutcome.Failed -> {
                            failed.incrementAndGet()
                            // 令牌失效自愈：只有**不可重试**失败才撤销令牌（可重试不动，同 CFG-35 退避口径）
                            if (!outcome.retryable && tokenId != null) {
                                runCatching { onTokenRejected?.invoke(tokenId, outcome.reason) }
                            }
                        }
                        PushDispatchOutcome.NotConfigured -> Unit
                    }
                }
            }
        } catch (exc: Throwable) {
            // 队列饱和 / 执行器关闭：丢弃并计数，绝不阻塞消息写路径（尽力而为）
            dropped.incrementAndGet()
        }
    }

    override fun toString(): String =
        "MessagePushNotifier(state=${if (dispatcher.configured) "configured:${dispatcher.adapterId}" else "not-configured"}, " +
            "delivered=${delivered.get()}, failed=${failed.get()}, dropped=${dropped.get()})"

    companion object {
        /** 队列容量（通知是尽力而为通道，饱和即丢弃并计数；不反压写路径）。 */
        private const val QUEUE_CAPACITY = 1024

        private fun defaultExecutor(): Executor = ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(QUEUE_CAPACITY),
            { runnable ->
                Thread(runnable, "openchat-push-notifier").apply { isDaemon = true }
            },
            // 队列饱和即拒绝（AbortPolicy）→ [notifyNewMessage] 捕获后只计数，
            // 不反压消息写路径（推送是尽力而为通道；规格 1937 行）
            ThreadPoolExecutor.AbortPolicy(),
        )

        /** 未配置推送（合法降级：核心聊天照常，仅无系统通知）。 */
        fun unconfigured(): MessagePushNotifier = MessagePushNotifier(PushNotificationDispatcher.unconfigured())
    }
}
