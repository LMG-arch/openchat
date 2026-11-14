package openchat.core.message

import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source

/**
 * 已读位置领域模型（FR-MSG-019 / 计划书 7.3 T-P2-02）。
 *
 * 判据锚点：
 * - FR-MSG-019：多设备必须同步已读位置，服务端为唯一事实源——按（会话, 账号）一行，
 *   同一账号的全部设备共享同一游标，任一设备推进对所有设备立即生效；
 * - 单调不回退：回退值被服务端忽略并返回当前状态（FG-08：不得用客户端时间覆盖服务端序号）；
 * - [serverSeq] 为本行最后一次推进时分配的全局写入序号（M018，与业务写同事务），
 *   用作多设备同步补拉的游标锚点；
 * - 未读数不入库：由 [ReadPositionService.unreadCount] 推导（已读位置之后、非本人发送的
 *   消息数，FR-MSG-010），避免计数与消息行漂移。
 */

/** message_read_position 行的可查询视图。 */
data class ReadPosition(
    val conversationId: String,
    val accountId: String,
    val lastReadSeq: Long,
    /** 本行最后一次推进时的全局写入序号（多设备同步游标锚点）。 */
    val serverSeq: Long,
    val source: Source,
    val credentialId: String?,
    val updatedAt: String,
    val rowVersion: Long,
)

/** 已读位置输入非法（OCH-1007：序号非正、超过会话最新消息序号等）。 */
class ReadPositionFieldException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1007
}
