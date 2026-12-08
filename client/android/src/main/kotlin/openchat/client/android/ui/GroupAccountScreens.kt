package openchat.client.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import openchat.client.android.account.AccountDeletionConsole
import openchat.client.android.account.AccountStatusConsole
import openchat.client.android.account.DeletionFlowState
import openchat.client.android.account.PresenceChoice
import openchat.client.android.core.UiState
import openchat.client.android.groups.GroupAction
import openchat.client.android.groups.GroupConsole
import openchat.client.android.groups.GroupViewer
import openchat.contracts.model.AccountDeletionView
import openchat.contracts.model.AccountStatusView
import openchat.contracts.model.DeletionStatus
import openchat.contracts.model.GroupMemberView
import openchat.contracts.model.GroupRole
import openchat.contracts.model.GroupView
import openchat.contracts.model.PresenceState

// ------------------------------------------------------------------ groups (T-P6-10)

@Composable
fun GroupsScreen(vm: AppViewModel, state: AppState) {
    GroupPageColumn(title = "群聊", onBack = { vm.back() }) {
        GroupBanner(state.groupAction)
        WeChatSectionLabel("我的群聊")
        state.groups?.let { groups ->
            PageStateHost(
                state = groups,
                emptyText = "还没有群，可在下方创建或用邀请加入",
                onRetry = { vm.loadGroups() },
            ) { items ->
                Surface(
                    color = ImColors.cardBg(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        items.forEachIndexed { idx, group ->
                            GroupRow(
                                group = group,
                                showDivider = idx < items.lastIndex,
                                onOpen = { vm.openGroup(group) },
                            )
                        }
                    }
                }
            }
        }

        WeChatSectionLabel("创建群聊")
        WeChatCard {
            OutlinedTextField(
                value = state.groupNewNameDraft,
                onValueChange = vm::onGroupNewNameChange,
                label = { Text("群名称（必填，最多 ${GroupConsole.MAX_NAME_CHARS} 字符）") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = state.groupNewMembersDraft,
                onValueChange = vm::onGroupNewMembersChange,
                label = { Text("初始成员星语号 / 账号 ID（逗号或空格分隔，可留空）") },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { vm.createGroup() },
                enabled = !state.groupBusy,
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.groupBusy) "处理中…" else "创建群聊", color = Color.White) }
        }

        WeChatSectionLabel("接受群邀请")
        WeChatCard {
            OutlinedTextField(
                value = state.groupJoinDraft,
                onValueChange = vm::onGroupJoinDraftChange,
                label = { Text("群会话 ID") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = { vm.acceptGroupInvite() },
                enabled = !state.groupBusy,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("接受邀请并加入", color = ImColors.textPrimary()) }
        }
    }
}

@Composable
private fun GroupRow(
    group: GroupView,
    showDivider: Boolean,
    onOpen: () -> Unit,
) {
    val groupTitle = group.name.ifBlank { "群聊" }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            WeChatAvatar(
                seed = group.conversationId,
                label = groupTitle,
                size = 44.dp,
                cornerRadius = 8.dp,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = groupTitle,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = ImColors.textPrimary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${GroupConsole.groupStatusLabel(group.status)} · ${group.activeMemberCount} 人 · 群号 ${shortAccountId(group.conversationId)}",
                    fontSize = 12.sp,
                    color = ImColors.textSecondary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = "管理 ›",
                fontSize = 13.sp,
                color = ImColors.textSecondary(),
            )
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 70.dp),
                thickness = 0.5.dp,
                color = ImColors.divider(),
            )
        }
    }
}

@Composable
fun GroupManagementScreen(vm: AppViewModel, state: AppState) {
    GroupPageColumn(title = "群聊管理", onBack = { vm.back() }) {
        val opened = state.openedGroup
        if (opened == null) {
            Text("正在进入…", color = ImColors.textSecondary(), fontSize = 14.sp)
            return@GroupPageColumn
        }
        GroupBanner(state.groupAction)
        PageStateHost(
            state = opened,
            onRetry = { vm.loadGroupDetail() },
        ) { group ->
            val members = (state.groupMembers as? UiState.Content)?.value.orEmpty()
            val accountId = state.activeAccount?.key?.accountId
            val viewer = accountId?.let { GroupConsole.viewer(group, members, it) }
            val creator = resolveAccount(state, group.createdBy)

            WeChatCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    WeChatAvatar(
                        seed = group.conversationId,
                        label = group.name.ifBlank { "群聊" },
                        size = 52.dp,
                        cornerRadius = 10.dp,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = group.name.ifBlank { "群聊" },
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ImColors.textPrimary(),
                        )
                        Text(
                            text = "状态：${GroupConsole.groupStatusLabel(group.status)} · 我的角色：${viewer?.let { GroupConsole.roleLabel(it.role) } ?: "非成员"}",
                            fontSize = 12.sp,
                            color = ImColors.textSecondary(),
                        )
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = ImColors.divider())
                Text(
                    text = "群主 / 创建者：${creator.displayName}",
                    fontSize = 13.sp,
                    color = ImColors.textSecondary(),
                )
                Text(
                    text = "群号：${shortAccountId(group.conversationId)}",
                    fontSize = 13.sp,
                    color = ImColors.textSecondary(),
                )
                GroupPrimaryActions(vm, group, viewer)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                WeChatSectionLabel("群成员")
                OutlinedButton(
                    onClick = { vm.toggleGroupInactive() },
                    enabled = !state.groupBusy,
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        if (state.groupIncludeInactive) "隐藏已退出成员" else "显示已退出成员",
                        fontSize = 12.sp,
                        color = ImColors.textPrimary(),
                    )
                }
            }
            state.groupMembers?.let { memberState ->
                PageStateHost(
                    state = memberState,
                    emptyText = "暂无成员记录",
                    onRetry = { vm.loadGroupDetail() },
                ) { rawMembers ->
                    val ordered = GroupConsole.orderedMembers(rawMembers, state.groupIncludeInactive)
                    if (ordered.isEmpty()) {
                        WeChatCard {
                            Text("暂无成员记录", fontSize = 14.sp, color = ImColors.textSecondary())
                        }
                    } else {
                        Surface(
                            color = ImColors.cardBg(),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column {
                                ordered.forEachIndexed { idx, member ->
                                    GroupMemberRow(
                                        state = state,
                                        member = member,
                                        viewer = viewer,
                                        busy = state.groupBusy,
                                        showDivider = idx < ordered.lastIndex,
                                        onChangeRole = { role -> vm.changeGroupMemberRole(member.accountId, role) },
                                        onRemove = { vm.removeGroupMember(member.accountId) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            GroupEditActions(vm, state, viewer)
        }
    }
}

@Composable
private fun GroupPrimaryActions(vm: AppViewModel, group: GroupView, viewer: GroupViewer?) {
    val actions = GroupConsole.actions(group, viewer)
    if (GroupAction.OPEN_CHAT in actions) {
        Button(
            onClick = { vm.openGroupChat(group) },
            colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("进入群聊", color = Color.White) }
    } else {
        Text(
            "当前账号不是该群的有效成员，不能进入群聊。",
            fontSize = 12.sp,
            color = ImColors.textSecondary(),
        )
    }
    if (GroupAction.LEAVE in actions) {
        OutlinedButton(
            onClick = { vm.leaveOpenedGroup() },
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("退出该群", color = ImColors.DangerRed) }
    }
    if (GroupAction.DISSOLVE in actions) {
        OutlinedButton(
            onClick = { vm.dissolveOpenedGroup() },
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("解散该群（不可恢复）", color = ImColors.DangerRed) }
    }
}

@Composable
private fun GroupMemberRow(
    state: AppState,
    member: GroupMemberView,
    viewer: GroupViewer?,
    busy: Boolean,
    showDivider: Boolean,
    onChangeRole: (GroupRole) -> Unit,
    onRemove: () -> Unit,
) {
    val resolved = resolveAccount(state, member.accountId)
    Column(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WeChatAvatar(
                    seed = member.accountId,
                    label = resolved.displayName,
                    avatarMediaId = resolved.avatarMediaId,
                    size = 38.dp,
                    cornerRadius = 6.dp,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = resolved.displayName,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = ImColors.textPrimary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${GroupConsole.memberStatusLabel(member)} · 加入于 ${formatRelativeTime(member.joinedAt)}",
                        fontSize = 12.sp,
                        color = ImColors.textSecondary(),
                    )
                }
            }
            member.leftAt?.let {
                Text("退出于 ${formatRelativeTime(it)}", fontSize = 12.sp, color = ImColors.textSecondary())
            }
            member.removedAt?.let {
                Text("移除于 ${formatRelativeTime(it)}", fontSize = 12.sp, color = ImColors.textSecondary())
            }
            val canMakeAdmin = GroupConsole.canChangeRole(viewer, member, GroupRole.ADMIN) &&
                member.role != GroupRole.ADMIN
            val canMakeMember = GroupConsole.canChangeRole(viewer, member, GroupRole.MEMBER) &&
                member.role != GroupRole.MEMBER
            val canRemove = GroupConsole.canRemove(viewer, member)
            if (canMakeAdmin || canMakeMember || canRemove) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (canMakeAdmin) {
                        OutlinedButton(
                            onClick = { onChangeRole(GroupRole.ADMIN) },
                            enabled = !busy,
                            shape = RoundedCornerShape(8.dp),
                        ) { Text("设为管理员", fontSize = 12.sp) }
                    }
                    if (canMakeMember) {
                        OutlinedButton(
                            onClick = { onChangeRole(GroupRole.MEMBER) },
                            enabled = !busy,
                            shape = RoundedCornerShape(8.dp),
                        ) { Text("设为成员", fontSize = 12.sp) }
                    }
                    if (canRemove) {
                        OutlinedButton(
                            onClick = onRemove,
                            enabled = !busy,
                            shape = RoundedCornerShape(8.dp),
                        ) { Text("移除", fontSize = 12.sp, color = ImColors.DangerRed) }
                    }
                }
            }
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 62.dp),
                thickness = 0.5.dp,
                color = ImColors.divider(),
            )
        }
    }
}

@Composable
private fun GroupEditActions(vm: AppViewModel, state: AppState, viewer: GroupViewer?) {
    if (GroupConsole.canRename(viewer)) {
        WeChatSectionLabel("修改群名称")
        WeChatCard {
            OutlinedTextField(
                value = state.groupRenameDraft,
                onValueChange = vm::onGroupRenameDraftChange,
                label = { Text("群名称") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { vm.renameOpenedGroup() },
                enabled = !state.groupBusy,
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("保存群名称", color = Color.White) }
        }
    }
    if (GroupConsole.canInvite(viewer)) {
        WeChatSectionLabel("邀请成员")
        WeChatCard {
            OutlinedTextField(
                value = state.groupInviteDraft,
                onValueChange = vm::onGroupInviteDraftChange,
                label = { Text("被邀请成员星语号 / 账号 ID") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { vm.inviteGroupMember() },
                enabled = !state.groupBusy,
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("发送邀请", color = Color.White) }
        }
    }
}

// ------------------------------------------------------------- account status (T-P6-10)

@Composable
fun AccountStatusScreen(vm: AppViewModel, state: AppState) {
    GroupPageColumn(title = "在线状态", onBack = { vm.back() }) {
        GroupBanner(state.actionMessage)
        val status = state.accountStatus
        if (status == null) {
            Text("正在进入…", color = ImColors.textSecondary(), fontSize = 14.sp)
            return@GroupPageColumn
        }
        PageStateHost(
            state = status,
            onRetry = { vm.loadAccountStatus() },
        ) { view -> AccountStatusBody(vm, state, view) }
    }
}

@Composable
private fun AccountStatusBody(vm: AppViewModel, state: AppState, view: AccountStatusView) {
    val enabled = AccountStatusConsole.controlsEnabled(view) && !state.accountStatusBusy
    val resolved = resolveAccount(state, view.accountId)

    WeChatCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            WeChatAvatar(
                seed = view.accountId,
                label = resolved.displayName,
                avatarMediaId = resolved.avatarMediaId,
                size = 48.dp,
                cornerRadius = 8.dp,
                online = view.status == PresenceState.ONLINE,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = resolved.displayName,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ImColors.textPrimary(),
                )
                Text(
                    text = "星语号：${resolved.accountNo}",
                    fontSize = 12.sp,
                    color = ImColors.textSecondary(),
                )
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = ImColors.divider())
        Text(
            text = "当前状态：${presenceLabel(view.status)} · 对外${if (view.visible) "可见" else "不可见"}",
            fontSize = 14.sp,
            color = ImColors.textPrimary(),
        )
        Text(
            text = "来源：${AccountStatusConsole.sourceLabel(view.source)} · 生效于 ${formatRelativeTime(view.changedAt)}",
            fontSize = 12.sp,
            color = ImColors.textSecondary(),
        )
        Text(
            text = AccountStatusConsole.visibilityNotice(view),
            fontSize = 13.sp,
            color = ImColors.textSecondary(),
        )
    }

    WeChatSectionLabel("设置在线状态")
    Surface(
        color = ImColors.cardBg(),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            AccountStatusConsole.selectableChoices.forEachIndexed { idx, choice ->
                PresenceRow(
                    choice = choice,
                    selected = AccountStatusConsole.choiceOf(view.status) == choice,
                    enabled = enabled,
                    showDivider = idx < AccountStatusConsole.selectableChoices.lastIndex,
                    onSelect = { vm.setPresence(choice) },
                )
            }
        }
    }
    if (!enabled) {
        Text(
            text = if (state.accountStatusBusy) "正在提交…" else "注销冷却期内不能手动修改在线状态。",
            fontSize = 12.sp,
            color = ImColors.textSecondary(),
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun PresenceRow(
    choice: PresenceChoice,
    selected: Boolean,
    enabled: Boolean,
    showDivider: Boolean,
    onSelect: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onSelect),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(selected = selected, onClick = onSelect, enabled = enabled)
            Column(modifier = Modifier.weight(1f)) {
                Text(choice.label, fontSize = 15.sp, color = ImColors.textPrimary())
                Text(presenceHint(choice), fontSize = 12.sp, color = ImColors.textSecondary())
            }
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 52.dp),
                thickness = 0.5.dp,
                color = ImColors.divider(),
            )
        }
    }
}

private fun presenceHint(choice: PresenceChoice): String = when (choice) {
    PresenceChoice.ONLINE -> "对外显示在线"
    PresenceChoice.OFFLINE -> "对外不可见，与隐身不可区分"
    PresenceChoice.INVISIBLE -> "对外不可见，与离线不可区分"
}

private fun presenceLabel(status: PresenceState): String = when (status) {
    PresenceState.ONLINE -> "在线"
    PresenceState.OFFLINE -> "离线"
    PresenceState.INVISIBLE -> "隐身"
    PresenceState.DEACTIVATING -> "注销冷却中"
}

// ----------------------------------------------------------- account deletion (T-P6-10)

@Composable
fun AccountDeletionScreen(vm: AppViewModel, state: AppState) {
    GroupPageColumn(title = "注销账号", onBack = { vm.back() }) {
        GroupBanner(state.deletionAction)
        val deletion = state.accountDeletion
        if (deletion == null) {
            Text("正在进入…", color = ImColors.textSecondary(), fontSize = 14.sp)
            return@GroupPageColumn
        }
        PageStateHost(
            state = deletion,
            onRetry = { vm.loadAccountDeletion() },
        ) { view -> AccountDeletionBody(vm, state, view) }
    }
}

@Composable
private fun AccountDeletionBody(vm: AppViewModel, state: AppState, view: AccountDeletionView) {
    val page = AccountDeletionConsole.page(view, state.deletionFlow)
    WeChatCard {
        Text(
            text = "不可恢复提示",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = ImColors.DangerRed,
        )
        Text(
            text = page.irreversibleNotice,
            fontSize = 14.sp,
            color = ImColors.textPrimary(),
        )
        if (!page.noticeFromServer) {
            Text(
                text = "服务端未返回提示原文，以上为客户端保守固定文案。",
                fontSize = 12.sp,
                color = ImColors.textSecondary(),
            )
        }
    }

    WeChatCard {
        Text(
            text = "当前状态：${deletionStatusLabel(page.status)}",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = ImColors.textPrimary(),
        )
        when (page.status) {
            DeletionStatus.NONE -> DeletionIdleBody(vm, state)
            DeletionStatus.COOLING -> {
                Text(
                    text = "冷却期剩余：${page.remainingLabel ?: "以服务器返回为准"}",
                    fontSize = 14.sp,
                    color = ImColors.textPrimary(),
                )
                page.cooldownEndsAt?.let {
                    Text(
                        text = "冷却结束时刻：${formatDateTime(it)}",
                        fontSize = 12.sp,
                        color = ImColors.textSecondary(),
                    )
                }
                Text(
                    text = "冷却结束前可撤销；结束后资料、关系、消息、动态、媒体、群成员资格与全部凭证将被删除，且不可恢复。",
                    fontSize = 13.sp,
                    color = ImColors.textSecondary(),
                )
                Button(
                    onClick = { vm.cancelDeletion() },
                    enabled = !state.deletionBusy,
                    colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (state.deletionBusy) "处理中…" else "撤销注销申请", color = Color.White) }
            }
            DeletionStatus.COMPLETED -> {
                Text(
                    text = page.completedAt?.let { "账号已于 ${formatDateTime(it)} 完成注销，页面为只读终态。" }
                        ?: "账号已完成注销，页面为只读终态。",
                    fontSize = 14.sp,
                    color = ImColors.textSecondary(),
                )
            }
        }
    }
}

@Composable
private fun DeletionIdleBody(vm: AppViewModel, state: AppState) {
    when (val flow = state.deletionFlow) {
        is DeletionFlowState.TokenIssued -> {
            Text(
                text = "确认凭证有效期至 ${formatDateTime(flow.expiresAt)}。请再次核对上方不可恢复提示。",
                fontSize = 13.sp,
                color = ImColors.textPrimary(),
            )
            flow.affectedScope.takeIf { it.isNotEmpty() }?.let { scope ->
                Text(
                    text = "影响范围：${scope.joinToString("、")}",
                    fontSize = 12.sp,
                    color = ImColors.textSecondary(),
                )
            }
            Button(
                onClick = { vm.confirmDeletion() },
                enabled = !state.deletionBusy,
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.DangerRed),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.deletionBusy) "提交中…" else "确认注销（不可恢复）", color = Color.White) }
        }
        is DeletionFlowState.Failed -> {
            Text(
                text = "上次操作未完成：${flow.message}",
                fontSize = 13.sp,
                color = ImColors.DangerRed,
            )
            Button(
                onClick = { vm.startDeletion() },
                enabled = !state.deletionBusy,
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.DangerRed),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("重新开始注销", color = Color.White) }
        }
        else -> {
            Text(
                text = "注销需要两步确认：先获取一次性确认凭证，再提交注销申请。冷却期内可撤销。",
                fontSize = 13.sp,
                color = ImColors.textSecondary(),
            )
            Button(
                onClick = { vm.startDeletion() },
                enabled = !state.deletionBusy,
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.DangerRed),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.deletionBusy) "处理中…" else "我已了解风险，开始注销", color = Color.White) }
        }
    }
}

private fun deletionStatusLabel(status: DeletionStatus): String = when (status) {
    DeletionStatus.NONE -> "未申请注销"
    DeletionStatus.COOLING -> "注销冷却中"
    DeletionStatus.COMPLETED -> "已注销"
}

// ------------------------------------------------------------------ shared bits

@Composable
private fun GroupPageColumn(
    title: String,
    onBack: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ImColors.pageBg()),
    ) {
        WeChatTopBar(title = title, onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            content()
        }
    }
}

/** Inline result banner; a page is never blank just because an action failed. */
@Composable
private fun GroupBanner(state: UiState<*>?) {
    if (state == null || state is UiState.Empty) return
    val (bg, fg, text) = when (state) {
        is UiState.Content -> Triple(
            ImColors.WeChatGreen.copy(alpha = 0.12f),
            ImColors.WeChatGreen,
            state.value?.toString().orEmpty().ifBlank { "操作成功" },
        )
        is UiState.Failure -> Triple(
            ImColors.DangerRed.copy(alpha = 0.12f),
            ImColors.DangerRed,
            "操作未完成：${state.message}${state.code?.let { "（$it）" } ?: ""}",
        )
        is UiState.Offline -> Triple(
            ImColors.WarnAmber.copy(alpha = 0.16f),
            ImColors.WarnAmber,
            "网络不可用：${state.message}",
        )
        is UiState.PermissionDenied -> Triple(
            ImColors.DangerRed.copy(alpha = 0.12f),
            ImColors.DangerRed,
            "没有权限或会话已过期",
        )
        is UiState.Loading -> Triple(
            ImColors.QqBlue.copy(alpha = 0.12f),
            ImColors.QqBlue,
            "处理中…",
        )
        is UiState.Empty -> return
    }
    Surface(
        color = bg,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
        )
    }
}
