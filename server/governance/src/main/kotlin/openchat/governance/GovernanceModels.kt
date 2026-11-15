package openchat.governance

/**
 * 治理域模型（T-P6-09 / M030 / M031 / M033）。全部字段与持久化列一一对应，
 * 不做第二套语义；对外的视图映射在路由层按契约 DTO 转换。
 */

/** 被举报资源类型（M030 `resource_type` 封闭枚举）。群内消息与一对一消息同为 [MESSAGE]。 */
enum class ReportResourceType(val wire: String) {
    MESSAGE("message"),
    MOMENT("moment"),
    ACCOUNT("account"),
    ;

    companion object {
        fun fromWire(value: String): ReportResourceType =
            entries.firstOrNull { it.wire == value }
                ?: throw GovernanceFieldException("未登记的举报资源类型: $value")
    }
}

/** 举报原因（M030 `reason_code` 封闭枚举）。 */
enum class ReportReasonCode(val wire: String) {
    SPAM("spam"),
    HARASSMENT("harassment"),
    ILLEGAL("illegal"),
    IMPERSONATION("impersonation"),
    OTHER("other"),
    ;

    companion object {
        fun fromWire(value: String): ReportReasonCode =
            entries.firstOrNull { it.wire == value }
                ?: throw GovernanceFieldException("未登记的举报原因: $value")
    }
}

/** 举报状态（M030 `status` 四态）：open 待处理 / resolved 已处置 / dismissed 判定不违规 / withdrawn 举报人撤回。 */
enum class ReportStatus(val wire: String) {
    OPEN("open"),
    RESOLVED("resolved"),
    DISMISSED("dismissed"),
    WITHDRAWN("withdrawn"),
    ;

    companion object {
        fun fromWire(value: String): ReportStatus =
            entries.firstOrNull { it.wire == value }
                ?: throw GovernanceFieldException("未登记的举报状态: $value")
    }
}

/** 处置动作（M031 `action` 封闭五态）。 */
enum class ModerationActionType(val wire: String) {
    WARN("warn"),
    REMOVE_CONTENT("remove_content"),
    MUTE("mute"),
    SUSPEND("suspend"),
    BAN("ban"),
    ;

    companion object {
        fun fromWire(value: String): ModerationActionType =
            entries.firstOrNull { it.wire == value }
                ?: throw GovernanceFieldException("未登记的处置动作: $value")
    }
}

/** 处置结论（管理面写面封闭两态）。 */
enum class ModerationDecision(val wire: String) {
    RESOLVED("resolved"),
    DISMISSED("dismissed"),
    ;

    companion object {
        fun fromWire(value: String): ModerationDecision =
            entries.firstOrNull { it.wire == value }
                ?: throw GovernanceFieldException("未登记的处置结论: $value")
    }
}

/** 举报行（M030）。 */
data class Report(
    val reportId: String,
    val reporterAccountId: String,
    val targetAccountId: String,
    val resourceType: ReportResourceType,
    val resourceId: String,
    val conversationId: String?,
    val reasonCode: ReportReasonCode,
    val reasonDetail: String?,
    val status: ReportStatus,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Int,
)

/** 处置流水行（M031）。只追加，不可改写。 */
data class ModerationAction(
    val actionId: String,
    val reportId: String,
    val action: ModerationActionType,
    val targetAccountId: String,
    val resourceType: String?,
    val resourceId: String?,
    val reason: String,
    val actedBy: String,
    val occurredAt: String,
)

/** 账号封禁状态（M033）。`liftedAt == null` 表示仍在封禁中。 */
data class AccountBan(
    val accountId: String,
    val reportId: String,
    val bannedAt: String,
    val liftedAt: String?,
    val banReason: String,
    val liftReason: String?,
    val actedBy: String,
    val liftedBy: String?,
    val rowVersion: Int,
) {
    val active: Boolean get() = liftedAt == null
}

/** 举报提交结果（含是否新建，供路由层区分幂等重放）。 */
data class ReportSubmission(val report: Report, val created: Boolean)
