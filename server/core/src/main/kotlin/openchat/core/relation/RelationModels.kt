package openchat.core.relation

import openchat.contracts.error.OchErrorCode
import openchat.persistence.SqliteDatabase

/**
 * 关系领域模型（规格 11 Relation / RelationRequest / 计划书 5.2 Relation 批次 / T-P1-05）。
 *
 * 判据锚点：
 * - FR-CON-003：未建立（无行）、申请中（relation_request pending）、已建立（relation
 *   established）、已屏蔽（relation_block 任一方向）、已解除（relation dissolved）全部可判定，
 *   [RelationService.statusBetween] 是唯一判定入口；
 * - FR-CON-006 / C40：关系模型不含任何主体类型字段（表结构无 actor_type 列），
 *   真人↔真人、真人↔AI、AI↔AI 走完全相同的服务方法（H02 同口径，测试真实断言）；
 * - FR-CON-014 / 10.6：关系与申请限定本实例；账号全局标识 = 本地账号 ID + 稳定服务器 ID，
 *   携带其他服务器标识的表示统一拒绝（OCH-3003），不降级为本地模糊匹配。
 */

/** 双账号关系状态（FR-CON-003 可判定状态；屏蔽为方向性，双向屏蔽给出两个方向）。 */
enum class PairState(val wire: String) {
    NONE("none"),
    PENDING("pending"),
    ESTABLISHED("established"),
    BLOCKED("blocked"),
    DISSOLVED("dissolved"),
}

/** relation_request 状态（规格 11：接受、拒绝、取消、过期互斥且可审计）。 */
enum class RelationRequestStatus(val wire: String) {
    PENDING("pending"),
    ACCEPTED("accepted"),
    REJECTED("rejected"),
    CANCELLED("cancelled"),
    EXPIRED("expired"),
    ;

    companion object {
        fun fromWire(value: String): RelationRequestStatus? = entries.firstOrNull { it.wire == value }
    }
}

/** relation 行的可查询视图（无序对 accountA < accountB；无主体类型字段）。 */
data class Relation(
    val relationId: String,
    val accountAId: String,
    val accountBId: String,
    val status: String,
    val establishedAt: String,
    val dissolvedAt: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

/** relation_request 行的可查询视图。 */
data class RelationRequest(
    val requestId: String,
    val requesterAccountId: String,
    val recipientAccountId: String,
    val status: RelationRequestStatus,
    val message: String?,
    val idempotencyKey: String,
    val resolvedAt: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

/** [RelationService.statusBetween] 的判定结果：关系行与两个方向的屏蔽行。 */
data class PairStatus(
    val state: PairState,
    val relation: Relation?,
    val pendingRequest: RelationRequest?,
    /** blocker -> blocked 的生效屏蔽（任一方向存在即 BLOCKED）。 */
    val blocks: List<BlockRow>,
)

/** relation_block 行的可查询视图（方向：blocker 阻止 blocked）。 */
data class BlockRow(
    val blockerAccountId: String,
    val blockedAccountId: String,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

/** 重复关系申请（OCH-4005：同一双方存在未完结申请或已建立关系；申请状态互斥）。 */
class DuplicateRelationRequestException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4005
}

/** 幂等键重用但参数不同（OCH-4001：不执行第二次写入）。 */
class RelationIdempotencyConflictException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4001
}

/**
 * 双方存在屏蔽，申请不可发起（FR-GOV-004：屏蔽阻止被屏蔽方主动行为）。
 * 已登记错误码中无「屏蔽致申请拒绝」专项码（OCH-4005 判据是未完结申请或已建立关系），
 * 按 T-P1-02 / T-P1-04 同口径：域层只抛冲突语义，API 层错误码映射随 T-P2-09 契约登记确定。
 */
class RelationBlockedException(message: String) : RuntimeException(message)

/** 跨服标识解析（OCH-3003 / FR-CON-014：首版不提供联邦，统一明确拒绝）。 */
class CrossServerNotSupportedException(representation: String) :
    RuntimeException("跨服标识不支持（OCH-3003）：首版不提供联邦，账号表示必须属于本实例: $representation") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3003
}

/** 非参与者操作申请、或对非本人备注资源读写（OCH-3001）。 */
class RelationPermissionException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/** 申请不存在（按 ID 查询 / 处理时；OCH-3001 同形语义）。 */
class RelationRequestNotFoundException(requestId: String) : RuntimeException("好友申请不存在: $requestId") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/** 申请状态不允许该操作（如对已完结申请接受 / 拒绝 / 取消；状态互斥判定的守卫，OCH-4002）。 */
class RelationRequestStateException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4002
}

/** 关系操作输入非法（OCH-1007 语义：字段为空、双方为同一账号等）。 */
class RelationFieldException(message: String) : RuntimeException(message)

/** 账号不存在或不在可交互状态（注销中 / 已注销不得建立新关系）。 */
class RelationAccountUnavailableException(message: String) : RuntimeException(message)

/** 账号全局标识解析（10.6：本地账号 ID + 稳定服务器 ID 组合）。 */
object AccountRef {

    /**
     * 解析账号表示为本实例账号 ID：
     * - 裸 UUID v7 = 本地账号 ID；
     * - `<uuid>@<serverId>` 组合：serverId 必须等于本实例稳定服务器 ID，否则拒绝
     *   （OCH-3003，FR-CON-014；不降级为本地模糊匹配）；
     * - 格式非法 / 本地不存在由调用方结合账号表判定（[RelationAccountUnavailableException]）。
     */
    fun resolveLocal(input: String, localServerId: String, representation: String = input): String {
        require(input.isNotBlank()) { "账号表示不能为空（OCH-1007）" }
        val atIndex = input.lastIndexOf('@')
        if (atIndex <= 0) return input
        val serverPart = input.substring(atIndex + 1)
        if (serverPart != localServerId) {
            throw CrossServerNotSupportedException(representation)
        }
        return input.substring(0, atIndex)
    }

    /** 本实例稳定服务器 ID（M001 server_identity 单行）。 */
    fun localServerId(db: SqliteDatabase): String {
        db.connection.prepareStatement(
            "SELECT server_id FROM server_identity WHERE id = 1",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw IllegalStateException("服务器身份未初始化（M001 server_identity 无行）")
                return rs.getString(1)
            }
        }
    }
}
