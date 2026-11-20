package openchat.client.android.groups

import openchat.contracts.model.GroupConversationType
import openchat.contracts.model.GroupMemberStatus
import openchat.contracts.model.GroupMemberView
import openchat.contracts.model.GroupRole
import openchat.contracts.model.GroupStatus
import openchat.contracts.model.GroupView
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GroupConsoleTest {
    private val group = GroupView(
        conversationId = "conv-1",
        type = GroupConversationType.GROUP,
        name = "测试群",
        createdBy = "owner-1",
        status = GroupStatus.ACTIVE,
        activeMemberCount = 3,
        lastSeq = 12,
        createdAt = "2026-11-20T00:00:00Z",
    )

    private fun member(
        id: String,
        role: GroupRole,
        status: GroupMemberStatus = GroupMemberStatus.ACTIVE,
        joinedAt: String = "2026-11-20T00:00:00Z",
    ) = GroupMemberView(accountId = id, role = role, status = status, joinedAt = joinedAt)

    private val owner = member("owner-1", GroupRole.OWNER)
    private val admin = member("admin-1", GroupRole.ADMIN)
    private val plain = member("member-1", GroupRole.MEMBER)
    private val members = listOf(plain, admin, owner)

    private fun viewer(id: String) = GroupConsole.viewer(group, members, id)

    @Test
    fun nameValidationRejectsBlankAndTooLong() {
        assertEquals("群名称不能为空", GroupConsole.nameError("   "))
        assertEquals(64, "群".repeat(64).length)
        assertNull(GroupConsole.nameError("群".repeat(64)))
        assertEquals("群名称不能超过 64 个字符", GroupConsole.nameError("群".repeat(65)))
        assertEquals("测试群", GroupConsole.normalizeName("  测试群  "))
    }

    @Test
    fun viewerIsActiveOnlyForActiveMemberAndActiveGroup() {
        assertTrue(viewer("owner-1")?.active == true)
        assertNull(viewer("stranger"))
        val removed = member("member-1", GroupRole.MEMBER, GroupMemberStatus.REMOVED)
        val asRemoved = GroupConsole.viewer(group, listOf(owner, removed), "member-1")
        assertFalse(asRemoved?.active == true)
        val dissolved = group.copy(status = GroupStatus.DISSOLVED)
        val asDissolved = GroupConsole.viewer(dissolved, members, "owner-1")
        assertFalse(asDissolved?.active == true)
    }

    @Test
    fun ownerSeesEveryManagementAction() {
        assertEquals(
            setOf(
                GroupAction.OPEN_CHAT,
                GroupAction.RENAME,
                GroupAction.INVITE,
                GroupAction.REMOVE_MEMBER,
                GroupAction.CHANGE_ROLE,
                GroupAction.DISSOLVE,
            ),
            GroupConsole.actions(group, viewer("owner-1")),
        )
        assertFalse(GroupConsole.canLeave(viewer("owner-1")))
        assertTrue(GroupConsole.canDissolve(viewer("owner-1")))
    }

    @Test
    fun adminCanManageMembersButCannotDissolveOrChangeRoles() {
        val adminViewer = viewer("admin-1")
        val actions = GroupConsole.actions(group, adminViewer)
        assertTrue(GroupAction.RENAME in actions)
        assertTrue(GroupAction.REMOVE_MEMBER in actions)
        assertTrue(GroupAction.LEAVE in actions)
        assertFalse(GroupAction.DISSOLVE in actions)
        assertFalse(GroupAction.CHANGE_ROLE in actions)
        assertFalse(GroupConsole.canDissolve(adminViewer))
        assertFalse(GroupConsole.canChangeRole(adminViewer, plain, GroupRole.ADMIN))
    }

    @Test
    fun plainMemberCannotRemoveOrChangeRoles() {
        val memberViewer = viewer("member-1")
        assertFalse(GroupConsole.canRemove(memberViewer, plain))
        assertFalse(GroupConsole.canRemove(memberViewer, admin))
        assertFalse(GroupConsole.canChangeRole(memberViewer, owner, GroupRole.ADMIN))
        assertTrue(GroupAction.INVITE in GroupConsole.actions(group, memberViewer))
        assertTrue(GroupAction.LEAVE in GroupConsole.actions(group, memberViewer))
    }

    @Test
    fun removalRulesProtectSelfAndOwner() {
        val ownerViewer = viewer("owner-1")
        val adminViewer = viewer("admin-1")
        assertFalse(GroupConsole.canRemove(ownerViewer, owner))
        assertFalse(GroupConsole.canRemove(ownerViewer, owner.copy(accountId = "owner-1")))
        assertTrue(GroupConsole.canRemove(ownerViewer, admin))
        assertTrue(GroupConsole.canRemove(ownerViewer, plain))
        assertFalse(GroupConsole.canRemove(adminViewer, admin.copy(accountId = "admin-2")))
        assertTrue(GroupConsole.canRemove(adminViewer, plain))
        assertFalse(GroupConsole.canRemove(adminViewer, owner))
        val left = plain.copy(status = GroupMemberStatus.LEFT)
        assertFalse(GroupConsole.canRemove(ownerViewer, left))
    }

    @Test
    fun roleChangeOnlyByOwnerAndNeverOnOwner() {
        val ownerViewer = viewer("owner-1")
        assertTrue(GroupConsole.canChangeRole(ownerViewer, plain, GroupRole.ADMIN))
        assertTrue(GroupConsole.canChangeRole(ownerViewer, admin, GroupRole.MEMBER))
        assertFalse(GroupConsole.canChangeRole(ownerViewer, owner, GroupRole.ADMIN))
        assertFalse(GroupConsole.canChangeRole(viewer("admin-1"), plain, GroupRole.ADMIN))
        assertFalse(GroupConsole.canChangeRole(ownerViewer, plain, GroupRole.OWNER))
    }

    @Test
    fun dissolvedGroupOffersNoActions() {
        val dissolved = group.copy(status = GroupStatus.DISSOLVED)
        assertTrue(GroupConsole.actions(dissolved, viewer("owner-1")).isEmpty())
        // The viewer projection already folds in the dissolved group status.
        assertFalse(GroupConsole.canOpenChat(GroupConsole.viewer(dissolved, members, "owner-1")))
    }

    @Test
    fun membersAreOrderedByStateThenRoleThenJoinTime() {
        val left = member("old-1", GroupRole.OWNER, GroupMemberStatus.LEFT, "2026-01-01T00:00:00Z")
        val laterAdmin = member("admin-2", GroupRole.ADMIN, joinedAt = "2026-11-21T00:00:00Z")
        val ordered = GroupConsole.orderedMembers(
            listOf(plain, laterAdmin, owner, left, admin),
        )
        assertEquals(listOf("owner-1", "admin-1", "admin-2", "member-1"), ordered.map { it.accountId })
        val withInactive = GroupConsole.orderedMembers(
            listOf(plain, laterAdmin, owner, left, admin),
            includeInactive = true,
        )
        assertEquals("old-1", withInactive.last().accountId)
    }

    @Test
    fun activeCountIgnoresLeftAndRemovedRows() {
        val left = member("m-2", GroupRole.MEMBER, GroupMemberStatus.LEFT)
        val removed = member("m-3", GroupRole.MEMBER, GroupMemberStatus.REMOVED)
        assertEquals(3, GroupConsole.activeCount(listOf(owner, admin, plain, left, removed)))
    }

    @Test
    fun labelsCoverEveryRoleAndStatus() {
        assertEquals("群主", GroupConsole.roleLabel(GroupRole.OWNER))
        assertEquals("管理员", GroupConsole.roleLabel(GroupRole.ADMIN))
        assertEquals("成员", GroupConsole.roleLabel(GroupRole.MEMBER))
        assertEquals("已退出", GroupConsole.memberStatusLabel(plain.copy(status = GroupMemberStatus.LEFT)))
        assertEquals("已移除", GroupConsole.memberStatusLabel(plain.copy(status = GroupMemberStatus.REMOVED)))
        assertEquals("正常", GroupConsole.groupStatusLabel(GroupStatus.ACTIVE))
        assertEquals("已解散", GroupConsole.groupStatusLabel(GroupStatus.DISSOLVED))
    }
}
