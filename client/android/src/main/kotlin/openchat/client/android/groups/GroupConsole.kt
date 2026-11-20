package openchat.client.android.groups

import openchat.contracts.model.GroupMemberStatus
import openchat.contracts.model.GroupMemberView
import openchat.contracts.model.GroupRole
import openchat.contracts.model.GroupStatus
import openchat.contracts.model.GroupView

/**
 * Group actions the Android pages can offer. Every action maps to exactly one
 * registered `/api/app/v1/groups/...` route; nothing here invents capability.
 */
enum class GroupAction {
    OPEN_CHAT,
    RENAME,
    INVITE,
    REMOVE_MEMBER,
    CHANGE_ROLE,
    LEAVE,
    DISSOLVE,
}

/** The calling account as seen inside one group. */
data class GroupViewer(
    val accountId: String,
    val role: GroupRole,
    /** Active member of an active group; a removed/left row is never active. */
    val active: Boolean,
)

/**
 * Pure permission and ordering rules for group pages (FR-GRP-003 / 006).
 *
 * The server is still the authority; this class only decides which controls
 * are worth showing and prevents the UI from issuing a request that the
 * contract already says must fail (for example letting the owner leave or
 * letting an admin remove the owner).
 */
object GroupConsole {
    /** Contract limit is measured in characters, not UTF-8 bytes. */
    const val MAX_NAME_CHARS = 64

    fun normalizeName(raw: String): String = raw.trim()

    /** Returns a user-facing reason or null when the name may be submitted. */
    fun nameError(raw: String): String? {
        val name = normalizeName(raw)
        return when {
            name.isEmpty() -> "群名称不能为空"
            name.length > MAX_NAME_CHARS -> "群名称不能超过 $MAX_NAME_CHARS 个字符"
            else -> null
        }
    }

    fun viewer(
        group: GroupView,
        members: List<GroupMemberView>,
        accountId: String,
    ): GroupViewer? {
        val row = members.firstOrNull { it.accountId == accountId } ?: return null
        return GroupViewer(
            accountId = row.accountId,
            role = row.role,
            active = group.status == GroupStatus.ACTIVE && row.status == GroupMemberStatus.ACTIVE,
        )
    }

    fun canOpenChat(viewer: GroupViewer?): Boolean = viewer?.active == true

    fun canRename(viewer: GroupViewer?): Boolean =
        viewer?.active == true && viewer.role in setOf(GroupRole.OWNER, GroupRole.ADMIN)

    fun canInvite(viewer: GroupViewer?): Boolean = viewer?.active == true

    /** Owners must dissolve instead of leaving, so a group never becomes ownerless. */
    fun canLeave(viewer: GroupViewer?): Boolean =
        viewer?.active == true && viewer.role != GroupRole.OWNER

    fun canDissolve(viewer: GroupViewer?): Boolean =
        viewer?.active == true && viewer.role == GroupRole.OWNER

    /**
     * Owner may remove any non-owner active member; an admin may remove only
     * plain members. Nobody removes themselves here (leaving has its own route)
     * and the owner can never be removed.
     */
    fun canRemove(
        viewer: GroupViewer?,
        target: GroupMemberView,
    ): Boolean {
        if (viewer?.active != true) return false
        if (target.status != GroupMemberStatus.ACTIVE) return false
        if (target.accountId == viewer.accountId) return false
        if (target.role == GroupRole.OWNER) return false
        return when (viewer.role) {
            GroupRole.OWNER -> true
            GroupRole.ADMIN -> target.role == GroupRole.MEMBER
            GroupRole.MEMBER -> false
        }
    }

    /** Only the owner changes roles, and the owner's own role is immutable. */
    fun canChangeRole(
        viewer: GroupViewer?,
        target: GroupMemberView,
        newRole: GroupRole,
    ): Boolean {
        if (viewer?.active != true || viewer.role != GroupRole.OWNER) return false
        if (target.status != GroupMemberStatus.ACTIVE) return false
        if (target.role == GroupRole.OWNER) return false
        return newRole == GroupRole.ADMIN || newRole == GroupRole.MEMBER
    }

    fun actions(group: GroupView, viewer: GroupViewer?): Set<GroupAction> {
        if (group.status != GroupStatus.ACTIVE || viewer?.active != true) return emptySet()
        return buildSet {
            add(GroupAction.OPEN_CHAT)
            if (canRename(viewer)) add(GroupAction.RENAME)
            if (canInvite(viewer)) add(GroupAction.INVITE)
            if (viewer.role == GroupRole.OWNER || viewer.role == GroupRole.ADMIN) {
                add(GroupAction.REMOVE_MEMBER)
            }
            if (viewer.role == GroupRole.OWNER) {
                add(GroupAction.CHANGE_ROLE)
                add(GroupAction.DISSOLVE)
            }
            if (canLeave(viewer)) add(GroupAction.LEAVE)
        }
    }

    /**
     * Active members first, then owner / admin / member. Joined time and
     * account id make the order deterministic across refreshes.
     */
    fun orderedMembers(
        members: List<GroupMemberView>,
        includeInactive: Boolean = false,
    ): List<GroupMemberView> =
        members
            .asSequence()
            .filter { includeInactive || it.status == GroupMemberStatus.ACTIVE }
            .sortedWith(
                compareBy<GroupMemberView> { if (it.status == GroupMemberStatus.ACTIVE) 0 else 1 }
                    .thenBy { roleRank(it.role) }
                    .thenBy { it.joinedAt }
                    .thenBy { it.accountId },
            )
            .toList()

    fun activeCount(members: List<GroupMemberView>): Int =
        members.count { it.status == GroupMemberStatus.ACTIVE }

    fun roleLabel(role: GroupRole): String = when (role) {
        GroupRole.OWNER -> "群主"
        GroupRole.ADMIN -> "管理员"
        GroupRole.MEMBER -> "成员"
    }

    fun memberStatusLabel(member: GroupMemberView): String = when (member.status) {
        GroupMemberStatus.ACTIVE -> roleLabel(member.role)
        GroupMemberStatus.LEFT -> "已退出"
        GroupMemberStatus.REMOVED -> "已移除"
    }

    fun groupStatusLabel(status: GroupStatus): String = when (status) {
        GroupStatus.ACTIVE -> "正常"
        GroupStatus.DISSOLVED -> "已解散"
    }

    private fun roleRank(role: GroupRole): Int = when (role) {
        GroupRole.OWNER -> 0
        GroupRole.ADMIN -> 1
        GroupRole.MEMBER -> 2
    }
}
