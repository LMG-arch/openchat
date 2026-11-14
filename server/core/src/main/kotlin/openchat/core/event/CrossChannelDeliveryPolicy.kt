package openchat.core.event

import openchat.contracts.event.EventType

/**
 * 跨通道投递与去重策略（T-P2-08 去重模块 / H20 / 规格 7.8）。
 *
 * 判据锚点：
 * - 双通道同一事件语义（H20 / 附录 D）：Webhook 与 WebSocket 消费同一 event 表行——
 *   同一事件 ID、类型、版本、去重语义；同时启用 = 两通道全量投递，服务端不择一
 *   投递，接收方按 event_id 去重（同一事件不得触发重复业务副作用由接收方判据兜底，
 *   契约口径登记于 asyncapi 双通道 description）；
 * - 通道消费机制（D-A-054）：Webhook = 订阅驱动（event_delivery 行 + 附录 E 六态状态机）；
 *   WebSocket = 连接驱动（认证连接直接消费 event 表：在线期游标轮询推送 + 断线 pull
 *   补拉，T-P2-07），不写 event_delivery 行——订阅对象对 WS 通道仅作登记，event_types
 *   过滤清单只作用于 Webhook 投递面（WS 推送 / 补拉按账号全量，过滤会造成「在线期
 *   丢事件、补拉又回来」的撕裂，违反断线恢复不丢事件判据）；
 * - 同源豁免（D-A-051 / 054，最保守防自指）：关于某通道自身投递状态的事件（Agent 组
 *   状态类）不经该通道投递——Webhook 状态事件不 fanout 到 Webhook 订阅（否则死信 →
 *   状态事件 → 新投递行 → 死信无界循环）；该事件仍落 event 表，WS 通道（连接驱动）
 *   与断线补拉可达。
 */
object CrossChannelDeliveryPolicy {

    /**
     * Webhook 同源豁免事件：关于 Webhook 通道自身投递状态的事件类型（CK-04 登记清单内），
     * 不 fanout 到 Webhook 订阅（不写 event_delivery 行）。
     */
    val WEBHOOK_SAME_ORIGIN_EXEMPT: Set<EventType> = setOf(
        EventType.AGENT_WEBHOOK_STATUS_CHANGED,
    )

    /** 事件类型是否允许经 Webhook 通道投递（同源豁免返回 false）。 */
    fun webhookDeliveryAllowed(type: EventType): Boolean = type !in WEBHOOK_SAME_ORIGIN_EXEMPT
}
