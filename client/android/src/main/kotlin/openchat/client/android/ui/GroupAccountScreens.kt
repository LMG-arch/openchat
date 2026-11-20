package openchat.client.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
    GroupPageColumn(title = "群组") {
        state.groups?.let { groups ->
            PageStateHost(
                state = groups,
                emptyText = "还没有群，可在下方创建或用邀请加入",
                onRetry = { vm.loadGroups() },
            ) { items ->
                items.forEach { group ->
                    GroupRow(
                        group = group,
                        onOpen = { vm.openGroup(group) },
                    )
                }
            }
        }

        HorizontalDivider()
        Text("创建群", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = state.groupNewNameDraft,
            onValueChange = vm::onGroupNewNameChange,
            label = { Text("群名称（必填，最多 ${GroupConsole.MAX_NAME_CHARS} 字符）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = state.groupNewMembersDraft,
            onValueChange = vm::onGroupNewMembersChange,
            label = { Text("初始成员账号 ID（逗号或空格分隔，可留空）") },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { vm.createGroup() },
            enabled = !state.groupBusy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (state.groupBusy) "处理中…" else "创建群") }

        HorizontalDivider()
        Text("接受群邀请", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = state.groupJoinDraft,
            onValueChange = vm::onGroupJoinDraftChange,
            label = { Text("群会话 ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            onClick = { vm.acceptGroupInvite() },
            enabled = !state.groupBusy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("接受邀请并加入") }

        GroupBanner(state.groupAction)
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
private fun GroupRow(group: GroupView, onOpen: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(group.name, style = MaterialTheme.typography.titleSmall)
            Text(
                "状态：${GroupConsole.groupStatusLabel(group.status)} · 有效成员 ${group.activeMemberCount}",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text("会话 ID：${group.conversationId}", style = MaterialTheme.typography.bodySmall)
            Button(onClick = onOpen) { Text("群管理") }
        }
    }
}

@Composable
fun GroupManagementScreen(vm: AppViewModel, state: AppState) {
    GroupPageColumn(title = "群管理") {
        val opened = state.openedGroup
        if (opened == null) {
            Text("正在进入…")
            return@GroupPageColumn
        }
        PageStateHost(
            state = opened,
            onRetry = { vm.loadGroupDetail() },
        ) { group ->
            val members = (state.groupMembers as? UiState.Content)?.value.orEmpty()
            val accountId = state.activeAccount?.key?.accountId
            val viewer = accountId?.let { GroupConsole.viewer(group, members, it) }

            Text(group.name, style = MaterialTheme.typography.headlineSmall)
            Text("状态：${GroupConsole.groupStatusLabel(group.status)}", style = MaterialTheme.typography.bodyMedium)
            Text("创建者：${group.createdBy}", style = MaterialTheme.typography.bodySmall)
            Text("会话 ID：${group.conversationId}", style = MaterialTheme.typography.bodySmall)
            Text(
                "我的角色：${viewer?.let { GroupConsole.roleLabel(it.role) } ?: "非成员"}",
                style = MaterialTheme.typography.bodyMedium,
            )

            GroupPrimaryActions(vm, group, viewer)

            HorizontalDivider()
            Text("成员", style = MaterialTheme.typography.titleMedium)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { vm.toggleGroupInactive() },
                    enabled = !state.groupBusy,
                ) {
                    Text(if (state.groupIncludeInactive) "隐藏已退出成员" else "显示已退出成员")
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
                        Text("暂无成员记录", style = MaterialTheme.typography.bodyMedium)
                    }
                    ordered.forEach { member ->
                        GroupMemberRow(
                            member = member,
                            viewer = viewer,
                            busy = state.groupBusy,
                            onChangeRole = { role -> vm.changeGroupMemberRole(member.accountId, role) },
                            onRemove = { vm.removeGroupMember(member.accountId) },
                        )
                    }
                }
            }

            HorizontalDivider()
            GroupEditActions(vm, state, viewer)
        }
        GroupBanner(state.groupAction)
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回群列表") }
    }
}

@Composable
private fun GroupPrimaryActions(vm: AppViewModel, group: GroupView, viewer: GroupViewer?) {
    val actions = GroupConsole.actions(group, viewer)
    if (GroupAction.OPEN_CHAT in actions) {
        Button(
            onClick = { vm.openGroupChat(group) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("进入群聊") }
    } else {
        Text(
            "当前账号不是该群的有效成员，不能进入群聊。",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (GroupAction.LEAVE in actions) {
        OutlinedButton(
            onClick = { vm.leaveOpenedGroup() },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("退出该群") }
    }
    if (GroupAction.DISSOLVE in actions) {
        OutlinedButton(
            onClick = { vm.dissolveOpenedGroup() },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("解散该群（不可恢复）") }
    }
}

@Composable
private fun GroupMemberRow(
    member: GroupMemberView,
    viewer: GroupViewer?,
    busy: Boolean,
    onChangeRole: (GroupRole) -> Unit,
    onRemove: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(member.accountId, style = MaterialTheme.typography.titleSmall)
            Text(
                "角色 / 状态：${GroupConsole.memberStatusLabel(member)} · 加入于 ${member.joinedAt}",
                style = MaterialTheme.typography.bodySmall,
            )
            member.leftAt?.let { Text("退出于 $it", style = MaterialTheme.typography.bodySmall) }
            member.removedAt?.let { Text("移除于 $it", style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (GroupConsole.canChangeRole(viewer, member, GroupRole.ADMIN) &&
                    member.role != GroupRole.ADMIN
                ) {
                    OutlinedButton(onClick = { onChangeRole(GroupRole.ADMIN) }, enabled = !busy) {
                        Text("设为管理员")
                    }
                }
                if (GroupConsole.canChangeRole(viewer, member, GroupRole.MEMBER) &&
                    member.role != GroupRole.MEMBER
                ) {
                    OutlinedButton(onClick = { onChangeRole(GroupRole.MEMBER) }, enabled = !busy) {
                        Text("设为成员")
                    }
                }
                if (GroupConsole.canRemove(viewer, member)) {
                    OutlinedButton(onClick = onRemove, enabled = !busy) { Text("移除") }
                }
            }
        }
    }
}

@Composable
private fun GroupEditActions(vm: AppViewModel, state: AppState, viewer: GroupViewer?) {
    if (GroupConsole.canRename(viewer)) {
        Text("修改群名称", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = state.groupRenameDraft,
            onValueChange = vm::onGroupRenameDraftChange,
            label = { Text("群名称") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { vm.renameOpenedGroup() },
            enabled = !state.groupBusy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("保存群名称") }
    }
    if (GroupConsole.canInvite(viewer)) {
        Text("邀请成员", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = state.groupInviteDraft,
            onValueChange = vm::onGroupInviteDraftChange,
            label = { Text("被邀请账号 ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { vm.inviteGroupMember() },
            enabled = !state.groupBusy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("发送邀请") }
    }
}

// ------------------------------------------------------------- account status (T-P6-10)

@Composable
fun AccountStatusScreen(vm: AppViewModel, state: AppState) {
    GroupPageColumn(title = "账号状态") {
        val status = state.accountStatus
        if (status == null) {
            Text("正在进入…")
            return@GroupPageColumn
        }
        PageStateHost(
            state = status,
            onRetry = { vm.loadAccountStatus() },
        ) { view -> AccountStatusBody(vm, state, view) }
        GroupBanner(state.actionMessage)
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
private fun AccountStatusBody(vm: AppViewModel, state: AppState, view: AccountStatusView) {
    val enabled = AccountStatusConsole.controlsEnabled(view) && !state.accountStatusBusy
    Text(view.accountId, style = MaterialTheme.typography.titleMedium)
    Text(
        "当前状态：${presenceLabel(view.status)} · 对外${if (view.visible) "可见" else "不可见"}",
        style = MaterialTheme.typography.bodyMedium,
    )
    Text(
        "来源：${AccountStatusConsole.sourceLabel(view.source)} · 生效于 ${view.changedAt}",
        style = MaterialTheme.typography.bodySmall,
    )
    Text(AccountStatusConsole.visibilityNotice(view), style = MaterialTheme.typography.bodyMedium)

    HorizontalDivider()
    Text("设置在线状态", style = MaterialTheme.typography.titleMedium)
    AccountStatusConsole.selectableChoices.forEach { choice ->
        PresenceRow(
            choice = choice,
            selected = AccountStatusConsole.choiceOf(view.status) == choice,
            enabled = enabled,
            onSelect = { vm.setPresence(choice) },
        )
    }
    if (!enabled) {
        Text(
            if (state.accountStatusBusy) "正在提交…" else "注销冷却期内不能手动修改在线状态。",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun PresenceRow(
    choice: PresenceChoice,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        RadioButton(selected = selected, onClick = onSelect, enabled = enabled)
        Text(choice.label, style = MaterialTheme.typography.bodyLarge)
        Text(presenceHint(choice), style = MaterialTheme.typography.bodySmall)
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
    GroupPageColumn(title = "注销账号") {
        val deletion = state.accountDeletion
        if (deletion == null) {
            Text("正在进入…")
            return@GroupPageColumn
        }
        PageStateHost(
            state = deletion,
            onRetry = { vm.loadAccountDeletion() },
        ) { view -> AccountDeletionBody(vm, state, view) }
        GroupBanner(state.deletionAction)
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
private fun AccountDeletionBody(vm: AppViewModel, state: AppState, view: AccountDeletionView) {
    val page = AccountDeletionConsole.page(view, state.deletionFlow)
    Text("不可恢复提示", style = MaterialTheme.typography.titleMedium)
    Text(page.irreversibleNotice, style = MaterialTheme.typography.bodyMedium)
    if (!page.noticeFromServer) {
        Text(
            "服务端未返回提示原文，以上为客户端保守固定文案。",
            style = MaterialTheme.typography.bodySmall,
        )
    }

    HorizontalDivider()
    Text("当前状态：${deletionStatusLabel(page.status)}", style = MaterialTheme.typography.titleMedium)
    when (page.status) {
        DeletionStatus.NONE -> DeletionIdleBody(vm, state)
        DeletionStatus.COOLING -> {
            Text(
                "冷却期剩余：${page.remainingLabel ?: "以服务器返回为准"}",
                style = MaterialTheme.typography.bodyMedium,
            )
            page.cooldownEndsAt?.let {
                Text("冷却结束时刻：$it", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "冷却结束前可撤销；结束后资料、关系、消息、动态、媒体、群成员资格与全部凭证将被删除，且不可恢复。",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(
                onClick = { vm.cancelDeletion() },
                enabled = !state.deletionBusy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.deletionBusy) "处理中…" else "撤销注销申请") }
        }
        DeletionStatus.COMPLETED -> {
            Text(
                page.completedAt?.let { "账号已于 $it 完成注销，页面为只读终态。" }
                    ?: "账号已完成注销，页面为只读终态。",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun DeletionIdleBody(vm: AppViewModel, state: AppState) {
    when (val flow = state.deletionFlow) {
        is DeletionFlowState.TokenIssued -> {
            Text(
                "确认凭证有效期至 ${flow.expiresAt}。请再次核对上方不可恢复提示。",
                style = MaterialTheme.typography.bodyMedium,
            )
            flow.affectedScope.takeIf { it.isNotEmpty() }?.let { scope ->
                Text("影响范围：${scope.joinToString("、")}", style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = { vm.confirmDeletion() },
                enabled = !state.deletionBusy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.deletionBusy) "提交中…" else "确认注销（不可恢复）") }
        }
        is DeletionFlowState.Failed -> {
            Text("上次操作未完成：${flow.message}", style = MaterialTheme.typography.bodyMedium)
            Button(
                onClick = { vm.startDeletion() },
                enabled = !state.deletionBusy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("重新开始注销") }
        }
        else -> {
            Text(
                "注销需要两步确认：先获取一次性确认凭证，再提交注销申请。冷却期内可撤销。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = { vm.startDeletion() },
                enabled = !state.deletionBusy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.deletionBusy) "处理中…" else "我已了解风险，开始注销") }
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
private fun GroupPageColumn(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        content()
    }
}

/** Inline result banner; a page is never blank just because an action failed. */
@Composable
private fun GroupBanner(state: UiState<*>?) {
    when (state) {
        null, is UiState.Empty -> Unit
        is UiState.Content -> Text(
            state.value?.toString().orEmpty().ifBlank { "操作成功" },
            style = MaterialTheme.typography.bodyMedium,
        )
        is UiState.Failure -> Text(
            "操作未完成：${state.message}${state.code?.let { "（$it）" } ?: ""}",
            style = MaterialTheme.typography.bodyMedium,
        )
        is UiState.Offline -> Text("网络不可用：${state.message}", style = MaterialTheme.typography.bodyMedium)
        is UiState.PermissionDenied -> Text("没有权限或会话已过期", style = MaterialTheme.typography.bodyMedium)
        is UiState.Loading -> Text("处理中…", style = MaterialTheme.typography.bodyMedium)
    }
}
