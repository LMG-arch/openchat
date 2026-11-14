package openchat.core.message

import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source

/**
 * 消息领域模型（FR-MSG-004 / 005 / 025 / 计划书 5.2 会话与消息批次 / T-P2-01）。
 *
 * 判据锚点：
 * - FR-MSG-004：消息具备唯一 ID、会话 ID、发送方主体、类型、内容、创建时间和状态；
 * - FR-MSG-020：三种会话形态共用同一消息表与同一领域服务（无第二套消息逻辑）；
 * - FR-MSG-025：来源标注与凭证留痕由服务端推导（不采信客户端自报）；冲突判定按服务端序号；
 * - 附录 F：撤回 / 删除标记 / 已读位置独立存储（随 T-P2-02 / 03 新增迁移），不覆盖原记录。
 */

/** message 行的可查询视图（status=sent：服务端受理状态；撤回 / 删除为独立表）。 */
data class Message(
    val messageId: String,
    val conversationId: String,
    val senderAccountId: String,
    val type: String,
    val content: String,
    val serverSeq: Long,
    val status: String,
    val source: Source,
    val credentialId: String?,
    val quotedMessageId: String?,
    val quoteSummary: String?,
    val forwardFromMessageId: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

/** 消息读取视角行：撤回 / 仅自己删除标记与引用降级文案已按读者合成（T-P2-03）。 */
data class MessageRead(
    val message: Message,
    /** 原消息已被发送者撤回（message_recall 在场，FR-MSG-013）：content 恒为「已撤回」。 */
    val recalled: Boolean,
    /** 引用预览（FR-MSG-016）：发送时快照或按读者降级后的文案（原消息撤回→「已撤回」、被当前读者删除→「已删除」）；非引用消息为 null。 */
    val quoteSummaryForReader: String?,
    /** 媒体引用段（FR-MED-004 / T-P3-05）：仅媒体消息在场，接收方按引用派生授权受控读取。 */
    val media: openchat.core.media.MessageMediaRef? = null,
)

/** 撤回标记行（message_recall，FR-MSG-013：独立存储不覆盖原记录，附录 F）。 */
data class RecallRecord(
    val messageId: String,
    val conversationId: String,
    val recalledBy: String,
    val serverSeq: Long,
    val source: Source,
    val credentialId: String?,
    val recalledAt: String,
)

/** 仅自己删除标记行（message_tombstone / MessageTombstone，FR-MSG-014）。 */
data class TombstoneRecord(
    val messageId: String,
    val conversationId: String,
    val accountId: String,
    val deleteType: String,
    val serverSeq: Long,
    val source: Source,
    val credentialId: String?,
    val deletedAt: String,
)

/** 消息操作输入非法（OCH-1007 语义：空白正文、非法序号等）。 */
class MessageFieldException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1007
}

/**
 * 撤回窗口已过（OCH-4007，FR-MSG-013）：发送后 CFG-38 窗口内方可撤回；窗口判定只用
 * 服务端时间与消息行服务端记录（R28），超窗明确拒绝不假装撤回成功。
 */
class RecallWindowExpiredException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4007
}

/** 非成员发送 / 读写他人会话消息（OCH-3001：成员资格是消息访问的授权底线，附录 F）。 */
class MessageNotMemberException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/**
 * 消息不存在（按 ID 查询时）。映射 OCH-3001（不泄露存在性：不存在与非成员不可见
 * 对外同一语义，避免逐条探测他人会话消息 ID；手册 2.5 唯一映射点在错误码层）。
 */
class MessageNotFoundException(messageId: String) : RuntimeException("消息不存在: $messageId") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/** 会话形态不支持该操作（如对尚未登记的群会话行发送；direct 之外的类型随对应任务接线）。 */
class MessageConversationTypeException(message: String) : RuntimeException(message)
