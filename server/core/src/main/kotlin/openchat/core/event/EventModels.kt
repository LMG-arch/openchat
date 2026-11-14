package openchat.core.event

import openchat.contracts.model.Source

/** 事件行（event 表，附录 D 信封字段全集；不可变——修正历史只能写新事件）。 */
data class EventRow(
    val eventId: String,
    val eventType: String,
    val eventVersion: Int,
    val serverId: String,
    val occurredAt: String,
    val serverSeq: Long,
    val recipientAccountId: String,
    val actorAccountId: String,
    val source: Source,
    val resourceType: String,
    val resourceId: String,
    val signature: String,
    val traceId: String,
    val payload: String?,
)

/** 投递行（event_delivery，按事件 × 订阅一行：重复投递不产生新业务副作用）。 */
data class DeliveryRow(
    val eventId: String,
    val subscriptionId: String,
    val status: String,
    val attempts: Int,
    val nextRetryAt: String?,
    val error: String?,
    val createdAt: String,
    val updatedAt: String,
)

/** 订阅行（agent_subscription，附录 F：订阅绑定账号、接入方式、目标配置、事件类型、版本、状态）。 */
data class SubscriptionRow(
    val subscriptionId: String,
    val accountId: String,
    val channel: String,
    val targetConfig: String,
    val eventTypes: List<String>?,
    val version: Long,
    val status: String,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

/** 投递管理查询联查行（T-P2-09）：投递行 + 所属事件的类型与全局序号（分页排序键）。 */
data class AccountDeliveryRow(
    val serverSeq: Long,
    val eventType: String,
    val delivery: DeliveryRow,
)

/** 事件类型未登记（CK-04：只有 events.yaml 登记的类型才允许发射）。 */
class UnregisteredEventTypeException(typeId: String) :
    RuntimeException("事件类型未在 contracts/events.yaml 登记（CK-04），禁止发射: $typeId") {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_7002
}

/**
 * 订阅过滤清单含未登记事件 id（订阅管理输入面，T-P2-09 路由接线）：CK-04 封闭清单
 * 之外的值拒绝（OCH-1007 字段值类型不符）。发射面守卫（[UnregisteredEventTypeException]）
 * 是服务端平台错误，与本输入面异常分属两类语境，不共用错误码。
 */
class SubscriptionEventTypeInvalidException(typeId: String) :
    RuntimeException("event_types 含未登记事件 id（CK-04 封闭清单）: $typeId") {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_1007
}

/** 订阅不存在。 */
class SubscriptionNotFoundException(subscriptionId: String) :
    RuntimeException("订阅不存在: $subscriptionId") {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_3001
}

/** 订阅已 removed（终态），不得再变更状态。 */
class SubscriptionRemovedException(subscriptionId: String) :
    RuntimeException("订阅已移除（终态），不得变更状态: $subscriptionId") {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_1007
}

/** 投递记录不存在（手工补投按键查找落空；key 为订阅 ID 或调用账号，T-P2-09）。 */
class DeliveryNotFoundException(eventId: String, key: String) :
    RuntimeException("投递记录不存在: event=$eventId key=$key") {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_3001
}

/** 投递记录不在死信态，手工补投只对死信行适用（D-A-048）。 */
class DeliveryNotDeadException(eventId: String, subscriptionId: String, status: String) :
    RuntimeException("投递记录不在死信态，不得手工补投: event=$eventId subscription=$subscriptionId status=$status") {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_1007
}

/** webhook 订阅目标配置非法（D-A-050 创建侧校验，T-P2-09）：url 必填且必须 https。 */
class WebhookTargetInvalidException(message: String) :
    RuntimeException(message) {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_1007
}
