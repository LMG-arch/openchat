package openchat.group

import openchat.core.conversation.GroupMembershipQuery

/**
 * 群领域模型（FR-GRP-001 / 002 / 003 / T-P6-01 / 计划书 5.2 M028—M031）。
 *
 * 判据锚点：
 * - FR-GRP-001：任何账号可建群并邀请**本实例**内其他账号，成员可同时含真人与 AI
 *   （本模型无任何主体类型字段，FR-CON-006 / H02 同口径）；
 * - FR-GRP-002：成员上限与每账号群数上限**由构造参数注入**（[GroupLimits]，
 *   19.2 基线 100 人 / 50 群），超限显式 [GroupLimitExceededException] 不静默截断；
 * - FR-GRP-003：记录创建者、成员角色、加入 / 退出 / 移除记录、群名称、群状态与服务端
 *   最后消息序号（M028 `group_conversation` + M029 `group_member`）。
 */

/**
 * 群限制（CFG-23 单群成员上限 / CFG-24 每账号群数上限，19.2 冻结基线 100 人 / 50 群）。
 *
 * 两个上限**只由装配层按附录 I 配置注入**（`OchRuntimeConfig.groupMaxMembers` /
 * `groupMaxPerAccount`，缺失或非正整数即启动失败），核心服务不读配置、**不写死兜底**，
 * 也不自带基线常量——`KI-018 / D-A-228` 之前这里曾以 `BASELINE_*` 常量写死 100 / 50，
 * 导致运维按附录 I 调整 `OCH_GROUP_MAX_MEMBERS` 后静默无效（既不生效也不报错），
 * 该常量已随接线删除，避免「配置与常量并存、以常量悄悄取胜」的二义性。
 */
data class GroupLimits(
    val maxMembersPerGroup: Int,
    val maxGroupsPerAccount: Int,
) {
    init {
        require(maxMembersPerGroup > 0) { "群成员上限必须为正: $maxMembersPerGroup" }
        require(maxGroupsPerAccount > 0) { "每账号群数上限必须为正: $maxGroupsPerAccount" }
    }
}

/** 成员角色（FR-GRP-003；M029 role 枚举的领域映射）。角色不参与消息能力判定（FR-GRP-007）。 */
enum class GroupRole(val wire: String) {
    OWNER("owner"),
    ADMIN("admin"),
    MEMBER("member"),
    ;

    companion object {
        fun of(wire: String): GroupRole =
            entries.firstOrNull { it.wire == wire }
                ?: throw GroupFieldException("群成员角色未登记: $wire")
    }
}

/** 成员状态（M029 三态；**只有 [ACTIVE] 算成员**，AC-20 / FR-GRP-006）。 */
enum class GroupMemberStatus(val wire: String) {
    ACTIVE("active"),
    LEFT("left"),
    REMOVED("removed"),
    ;

    companion object {
        fun of(wire: String): GroupMemberStatus =
            entries.firstOrNull { it.wire == wire }
                ?: throw GroupFieldException("群成员状态未登记: $wire")
    }
}

/** 群状态（M028 两态；[DISSOLVED] 为终态）。 */
enum class GroupStatus(val wire: String) {
    ACTIVE("active"),
    DISSOLVED("dissolved"),
    ;

    companion object {
        fun of(wire: String): GroupStatus =
            entries.firstOrNull { it.wire == wire }
                ?: throw GroupFieldException("群状态未登记: $wire")
    }
}

/**
 * 群视图（M028 `group_conversation` 行 + 成员计数）。
 *
 * [lastSeq] 镜像 `conversation.last_seq`（群消息与一对一共用同一序号机制，FR-GRP-003
 * 「服务端最后消息序号」）——本模型不引入第二套计数。
 */
data class Group(
    val conversationId: String,
    val serverId: String,
    val name: String,
    val createdBy: String,
    val status: GroupStatus,
    val lastSeq: Long?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
    val activeMemberCount: Int,
) {
    val dissolved: Boolean get() = status == GroupStatus.DISSOLVED
}

/**
 * 群成员视图（M029 `group_member` 行）。
 * 加入 / 退出 / 移除记录随状态同行：active 行不带退出痕迹，left / removed 行必带。
 */
data class GroupMember(
    val conversationId: String,
    val accountId: String,
    val role: GroupRole,
    val status: GroupMemberStatus,
    val joinedAt: String,
    val leftAt: String?,
    val removedAt: String?,
    val removedBy: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
) {
    val active: Boolean get() = status == GroupMemberStatus.ACTIVE
}

/** 由 [GroupMembershipQuery.GroupConversationRow] 构造领域群视图（读侧复用，无第二套 SQL）。 */
internal fun GroupMembershipQuery.GroupConversationRow.toGroup(activeMemberCount: Int): Group =
    Group(
        conversationId = conversationId,
        serverId = serverId,
        name = name,
        createdBy = createdBy,
        status = GroupStatus.of(status),
        lastSeq = lastSeq,
        createdAt = createdAt,
        updatedAt = updatedAt,
        rowVersion = rowVersion,
        activeMemberCount = activeMemberCount,
    )
