package openchat.core.conversation

import openchat.persistence.SqliteDatabase

/**
 * 会话领域模型（FR-MSG-020 / 012 / 计划书 5.2 会话与消息批次 / T-P2-01）。
 *
 * 判据锚点：
 * - FR-MSG-020：一对一会话、AI↔AI 会话与混合群会话三种形态共用同一消息领域服务与同一规则；
 *   本模型不含任何主体类型字段（FR-CON-006 / H02 同口径），真人↔真人、真人↔AI、AI↔AI
 *   走完全相同的服务方法；
 * - FR-MSG-012：发起会话要求双方已建立关系且互不屏蔽（唯一事实源 relation / relation_block，
 *   本表不复制关系状态）；
 * - 附录 F：会话行记录创建时间、更新时间、并发控制字段；同一双方唯一（无序对规范化）。
 */

/** conversation 行的可查询视图（direct：无序对 accountA < accountB；无主体类型字段）。 */
data class Conversation(
    val conversationId: String,
    val type: String,
    val accountAId: String,
    val accountBId: String,
    val createdBy: String,
    val lastSeq: Long?,
    val lastMessageAt: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
) {
    /** direct 会话的另一参与者；[accountId] 必须是参与者（调用方先经成员判定）。 */
    fun otherParticipant(accountId: String): String =
        when (accountId) {
            accountAId -> accountBId
            accountBId -> accountAId
            else -> throw ConversationNotMemberException("账号不是会话参与者: $accountId")
        }
}

/** 会话操作输入非法（OCH-1007 语义：自己对自己建立会话等）。 */
class ConversationFieldException(message: String) : RuntimeException(message)

/**
 * 账号不存在或不在可交互状态（注销中 / 已注销不得建立会话，FR-STS-004）。
 * 映射 OCH-3004（关系与成员资格类拒绝）：既有 31 个登记码无「账号不可交互」专项码，
 * 不发明新码；不区分「不存在 / 注销中 / 已注销」，避免账号状态枚举探测。
 */
class ConversationAccountUnavailableException(message: String) : RuntimeException(message) {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_3004
}

/**
 * 双方尚无已建立关系，不得发起会话或发送消息（FR-MSG-012）。
 * 映射 OCH-3004（无关系或群成员资格，T-P1-05 登记行「无关系或屏蔽致交互拒绝，
 * 消息 / 动态 / 事件域鉴权复用本表状态」）。
 */
class ConversationNotEstablishedException(message: String) : RuntimeException(message) {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_3004
}

/**
 * 双方存在任一方向屏蔽，不得建立会话或发送消息（FR-GOV-004 阻断全部新交互，
 * 与 [openchat.core.relation.PairState.BLOCKED] 判定同口径）。映射 OCH-3004（同上）。
 */
class ConversationBlockedException(message: String) : RuntimeException(message) {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_3004
}

/** 会话不存在（按 ID 建立成员关系 / 查询时）。映射 OCH-3001：不存在与非成员不可见对外同一语义，不泄露会话存在性。 */
class ConversationNotFoundException(conversationId: String) :
    RuntimeException("会话不存在: $conversationId") {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_3001
}

/** 非参与者读写会话资源（OCH-3001 语义：消息读取 / 发送成员校验底线）。 */
class ConversationNotMemberException(message: String) : RuntimeException(message) {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_3001
}

/** 会话领域服务共享的账号可交互守卫（FR-STS-004：注销中 / 已注销不得收发）。 */
internal object ConversationAccounts {
    /** 双账号必须均存在且 active；缺失 / 注销中 / 已注销统一拒绝。 */
    fun requireBothActive(db: SqliteDatabase, accountIdA: String, accountIdB: String) {
        val accounts = openchat.core.account.AccountService(db)
        for (accountId in setOf(accountIdA, accountIdB)) {
            val account = accounts.byId(accountId)
            if (account.status != openchat.core.account.AccountStatus.ACTIVE) {
                throw ConversationAccountUnavailableException(
                    "账号不在可交互状态（${account.status.wire}）: $accountId",
                )
            }
        }
    }
}
