package openchat.client.android.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import openchat.client.android.AppContainer
import openchat.client.android.account.AccountDeletionConsole
import openchat.client.android.account.AccountStatusConsole
import openchat.client.android.account.DeletionFlowState
import openchat.client.android.account.PresenceChoice
import openchat.client.android.core.UiState
import openchat.client.android.groups.GroupConsole
import openchat.client.android.groups.GroupViewer
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.ProfileDraft
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.ThemePreferences
import openchat.client.android.media.AndroidImageIntake
import openchat.client.android.media.GalleryPermission
import openchat.client.android.media.ImagePickOutcome
import openchat.client.android.media.MicrophoneAccess
import openchat.client.android.media.PickedImage
import openchat.client.android.media.UploadState
import openchat.client.android.media.VoicePlaybackState
import openchat.client.android.media.VoiceRecordingState
import openchat.client.android.media.formatVoiceDuration
import openchat.client.android.mode.AppRunMode
import openchat.client.android.mode.LoopbackEndpoint
import openchat.client.android.mode.ModeInitStatus
import openchat.client.android.mode.ServerNotificationPermission
import openchat.client.android.moments.MomentFeed
import openchat.client.android.ui.theme.LocalThemeDefinition
import openchat.client.android.ui.theme.ThemeAppearance
import openchat.client.android.ui.theme.ThemeMode
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.MomentAudienceScope
import openchat.contracts.model.MomentView
import openchat.contracts.model.RelationView

@Composable
fun OpenchatRoot(container: AppContainer) {
    // D-A-481: the container owns one view model for the process. Building it in
    // `remember` tied the UI state to the composition, so an Activity recreation
    // (rotation / ui-mode change) silently reset it while the Application-scoped
    // session kept the active account and live connection.
    val vm = container.viewModel
    val state by vm.state.collectAsStateWithLifecycle()

    BackHandler(
        enabled = state.screen != AppScreen.ModeSelection,
    ) { vm.back() }

    when (state.screen) {
        AppScreen.ModeSelection -> ModeSelectionScreen(vm, state)
        AppScreen.ServerHost -> ServerHostScreen(vm, state)
        AppScreen.ServerSelection -> ServerSelectionScreen(vm, state)
        AppScreen.Auth -> AuthScreen(vm, state)
        AppScreen.Home -> HomeScreen(vm, state)
        AppScreen.Profile -> ProfileScreen(vm, state)
        AppScreen.ProfileEdit -> ProfileEditScreen(vm, state)
        AppScreen.AgentCredential -> AgentCredentialScreen(state)
        AppScreen.RelationRequests -> RelationRequestsScreen(vm, state)
        AppScreen.AccountSwitch -> AccountSwitchScreen(vm, state)
        AppScreen.Conversations -> ConversationsScreen(vm, state)
        AppScreen.Chat -> ChatScreen(vm, state)
        AppScreen.Moments -> MomentsScreen(vm, state)
        AppScreen.MomentDetail -> MomentDetailScreen(vm, state)
        AppScreen.MomentComposer -> MomentComposerScreen(vm, state)
        AppScreen.PersonalSpace -> PersonalSpaceScreen(vm, state)
        AppScreen.Groups -> GroupsScreen(vm, state)
        AppScreen.GroupManagement -> GroupManagementScreen(vm, state)
        AppScreen.AccountStatus -> AccountStatusScreen(vm, state)
        AppScreen.AccountDeletion -> AccountDeletionScreen(vm, state)
        AppScreen.Theme -> ThemeScreen(container.themePreferences)
    }
}

// ------------------------------------------------------------------ server selection

private fun currentActiveServer(state: AppState): ServerProfile? {
    val list = (state.servers as? UiState.Content)?.value.orEmpty()
    val sid = state.activeAccount?.key?.serverId
    if (sid != null) {
        list.firstOrNull { it.serverId == sid }?.let { return it }
    }
    return state.selectedServer
}

@Composable
private fun ServerSelectionScreen(vm: AppViewModel, state: AppState) {
    var baseUrl by rememberSaveable { mutableStateOf("") }
    var displayName by rememberSaveable { mutableStateOf("") }
    val busy = state.serverAction is UiState.Loading

    PageColumn(title = "星语 · 选择服务器") {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val runningText = if (state.localServerRunning) "（手机服务器运行中）" else ""
                Text(
                    "当前运行模式：${state.runModePlan.mode.label}$runningText",
                    style = MaterialTheme.typography.titleSmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { vm.go(AppScreen.ModeSelection) },
                        modifier = Modifier.weight(1f),
                    ) { Text("切换模式") }
                    if (state.runModePlan.startsLocalServer || state.localServerRunning) {
                        OutlinedButton(
                            onClick = { vm.go(AppScreen.ServerHost) },
                            modifier = Modifier.weight(1f),
                        ) { Text("手机服务器") }
                    }
                }
                if (state.runModePlan.loopbackBaseUrl != null || state.localServerRunning) {
                    val loopbackUrl = state.runModePlan.loopbackBaseUrl ?: LoopbackEndpoint().baseUrl
                    OutlinedButton(
                        onClick = {
                            baseUrl = loopbackUrl
                            if (displayName.isBlank()) displayName = "手机内置服务器"
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("一键填入本机服务器 ($loopbackUrl)") }
                }
            }
        }
        OutlinedTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            label = { Text("服务器地址") },
            placeholder = { Text("https://example.com") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = displayName,
            onValueChange = { displayName = it },
            label = { Text("备注名（可留空）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { vm.addServer(baseUrl.trim(), displayName.trim()) },
            enabled = !busy && baseUrl.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (busy) "连接中…" else "连接并添加") }

        MessageBanner(state.serverAction)
        HorizontalDivider()

        Text("已添加的服务器", style = MaterialTheme.typography.titleMedium)
        when (val servers = state.servers) {
            is UiState.Content -> servers.value.forEach { server ->
                ServerRow(server, onSelect = { vm.selectServer(server) }, onRemove = { vm.removeServer(server) })
            }
            else -> PageStateHost(
                state = servers,
                emptyText = "还没有添加服务器",
                modifier = Modifier.fillMaxWidth(),
            ) { }
        }
    }
}

@Composable
private fun ServerRow(server: ServerProfile, onSelect: () -> Unit, onRemove: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(server.displayName, style = MaterialTheme.typography.titleSmall)
            Text(server.baseUrl, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onSelect) { Text("登录") }
                OutlinedButton(onClick = onRemove) { Text("移除") }
            }
        }
    }
}

// ------------------------------------------------------------------ auth

@Composable
private fun AuthScreen(vm: AppViewModel, state: AppState) {
    var registerMode by rememberSaveable { mutableStateOf(false) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var displayName by rememberSaveable { mutableStateOf("") }
    val busy = state.auth is UiState.Loading

    PageColumn(title = "登录 / 注册") {
        val server = state.selectedServer
            ?: state.servers.let { if (it is UiState.Content) it.value.lastOrNull() else null }
        if (server != null) {
            Text("服务器：${server.displayName}", style = MaterialTheme.typography.bodyMedium)
            Text(server.baseUrl, style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { registerMode = false }, enabled = registerMode) { Text("登录") }
            Button(onClick = { registerMode = true }, enabled = !registerMode) { Text("注册") }
        }
        if (registerMode) {
            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text("显示名") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text("用户名") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("口令") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                if (registerMode) {
                    vm.register(displayName.trim(), username.trim(), password)
                } else {
                    vm.login(username.trim(), password)
                }
            },
            enabled = !busy && username.isNotBlank() && password.isNotBlank() &&
                (!registerMode || displayName.isNotBlank()),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (busy) "请稍候…" else if (registerMode) "注册并登录" else "登录") }

        MessageBanner(state.auth)
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回服务器列表") }
    }
}

// ------------------------------------------------------------------ home

@Composable
private fun HomeScreen(vm: AppViewModel, state: AppState) {
    PageColumn(title = "星语") {
        val active = state.activeAccount
        if (active == null) {
            Text("当前没有激活账号")
            Button(onClick = { vm.go(AppScreen.Auth) }) { Text("去登录") }
            OutlinedButton(
                onClick = { vm.go(AppScreen.ServerSelection) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("选择 / 切换服务器") }
            OutlinedButton(
                onClick = { vm.go(AppScreen.ModeSelection) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("切换运行模式 / 手机服务器") }
            return@PageColumn
        }
        val activeSrv = currentActiveServer(state)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "当前服务器：${activeSrv?.displayName ?: active.key.serverId}",
                    style = MaterialTheme.typography.titleSmall,
                )
                if (activeSrv != null) {
                    Text(activeSrv.baseUrl, style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    "运行模式：${state.runModePlan.mode.label}" +
                        if (state.localServerRunning) " · 手机服务器运行中" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { vm.go(AppScreen.ServerSelection) },
                        modifier = Modifier.weight(1f),
                    ) { Text("切换服务器") }
                    if (state.runModePlan.startsLocalServer || state.localServerRunning) {
                        OutlinedButton(
                            onClick = { vm.go(AppScreen.ServerHost) },
                            modifier = Modifier.weight(1f),
                        ) { Text("手机服务器") }
                    }
                }
            }
        }
        Text("当前账号：${active.displayName}", style = MaterialTheme.typography.titleMedium)
        Text(active.key.accountId, style = MaterialTheme.typography.bodySmall)
        MessageBanner(state.actionMessage)
        MenuButton("消息") { vm.openConversations() }
        MenuButton("我的资料") { vm.go(AppScreen.Profile) }
        MenuButton("资料编辑") { vm.go(AppScreen.ProfileEdit) }
        MenuButton("Agent 凭证") { vm.go(AppScreen.AgentCredential) }
        MenuButton("好友申请") { vm.go(AppScreen.RelationRequests) }
        MenuButton("动态流") { vm.openMoments() }
        MenuButton("发布动态") { vm.openMomentComposer() }
        MenuButton("主题设置") { vm.go(AppScreen.Theme) }
        MenuButton("群组") { vm.go(AppScreen.Groups) }
        MenuButton("账号状态") { vm.go(AppScreen.AccountStatus) }
        MenuButton("注销账号") { vm.go(AppScreen.AccountDeletion) }
        MenuButton("切换服务器 / 账号") { vm.go(AppScreen.AccountSwitch) }
        MenuButton("运行模式 / 手机服务器") { vm.go(AppScreen.ModeSelection) }
        OutlinedButton(onClick = { vm.signOut() }, modifier = Modifier.fillMaxWidth()) { Text("退出当前账号") }
    }
}

// ------------------------------------------------------------------ theme

/**
 * Display-only theme settings (T-P5-07 / spec 10.8). The page only edits a
 * device-level preference; business pages are untouched by theme changes.
 */
@Composable
private fun ThemeScreen(prefs: ThemePreferences) {
    val selection by prefs.selection.collectAsStateWithLifecycle()
    val definition = LocalThemeDefinition.current
    PageColumn(title = "主题") {
        Text("主题模式", style = MaterialTheme.typography.titleMedium)
        ThemeMode.entries.forEach { mode ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { prefs.chooseMode(mode) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RadioButton(selected = selection.mode == mode, onClick = { prefs.chooseMode(mode) })
                Text(
                    when (mode) {
                        ThemeMode.SIMPLE -> "简洁（浅色，默认）"
                        ThemeMode.DARK -> "深色"
                        ThemeMode.SYSTEM -> "跟随系统"
                    },
                )
            }
        }
        HorizontalDivider()
        Text("当前生效主题", style = MaterialTheme.typography.titleMedium)
        LabeledValue("主题 ID", definition.themeId)
        LabeledValue("名称", definition.name)
        LabeledValue("作者", definition.author)
        LabeledValue("主题版本", definition.version.toString())
        LabeledValue("主题接口版本", definition.apiVersion.toString())
        LabeledValue(
            "兼容应用版本",
            "${definition.minAppVersion} ~ ${definition.maxAppVersion?.toString() ?: "不限"}",
        )
        LabeledValue("外观", if (definition.appearance == ThemeAppearance.DARK) "深色" else "浅色")
        LabeledValue(
            "资源清单",
            if (definition.resources.isEmpty()) {
                "无自定义资源"
            } else {
                definition.resources.joinToString { "${it.kind.name.lowercase()}:${it.name}" }
            },
        )
    }
}

// ------------------------------------------------------------------ profile

@Composable
private fun ProfileScreen(vm: AppViewModel, state: AppState) {
    PageColumn(title = "我的资料") {
        MessageBanner(state.actionMessage)
        val profile = state.profile
        if (profile == null) {
            Text("正在进入…")
            return@PageColumn
        }
        PageStateHost(state = profile, emptyText = "暂无资料", onRetry = { vm.loadProfile() }) { value ->
            ProfileBody(value)
            Button(onClick = { vm.go(AppScreen.ProfileEdit) }, modifier = Modifier.fillMaxWidth()) { Text("编辑资料") }
        }
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
private fun ProfileBody(value: AccountProfileView) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LabeledValue("显示名", value.displayName)
        LabeledValue("个性签名", value.signature ?: "—")
        LabeledValue("简介", value.bio ?: "—")
        LabeledValue("头像媒体", value.avatarMediaId ?: "未设置")
        LabeledValue("资料版本", value.profileVersion.toString())
        LabeledValue("更新时间", value.updatedAt)
    }
}

@Composable
private fun ProfileEditScreen(vm: AppViewModel, state: AppState) {
    val draft = state.profileDraft
    PageColumn(title = "编辑资料") {
        if (state.draftRecovered) {
            Text("已恢复上次未提交的草稿", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedTextField(
            value = draft.displayName,
            onValueChange = { vm.editDraft(draft.copy(displayName = it)) },
            label = { Text("显示名") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = draft.signature,
            onValueChange = { vm.editDraft(draft.copy(signature = it)) },
            label = { Text("个性签名") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = draft.bio,
            onValueChange = { vm.editDraft(draft.copy(bio = it)) },
            label = { Text("简介") },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = draft.avatarMediaId.orEmpty(),
            onValueChange = { vm.editDraft(draft.copy(avatarMediaId = it.ifBlank { null })) },
            label = { Text("头像媒体 ID（可留空）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { vm.submitProfile() },
            enabled = !state.submitting && draft.displayName.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (state.submitting) "提交中…" else "保存") }
        MessageBanner(state.actionMessage)
        OutlinedButton(
            onClick = { vm.discardDraft() },
            enabled = !state.submitting,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("放弃草稿并返回") }
    }
}

// ------------------------------------------------------------------ agent credential

@Composable
private fun AgentCredentialScreen(state: AppState) {
    PageColumn(title = "Agent 凭证") {
        val credential = state.credential
        if (credential == null) {
            Text("正在进入…")
            return@PageColumn
        }
        PageStateHost(state = credential, emptyText = "当前账号还没有 Agent 凭证") { value ->
            LabeledValue("凭证 ID", value.credentialId)
            LabeledValue("Agent 账号", value.agentAccountId)
            LabeledValue("签发时间", value.issuedAt)
            LabeledValue("到期时间", value.expiresAt)
            Text(
                "凭证明文只在签发时显示一次，本页只保留元数据，不会持久化令牌。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

// ------------------------------------------------------------------ relations

@Composable
private fun RelationRequestsScreen(vm: AppViewModel, state: AppState) {
    var recipient by rememberSaveable { mutableStateOf("") }
    var message by rememberSaveable { mutableStateOf("") }
    var requestId by rememberSaveable { mutableStateOf("") }
    val busy = state.relationAction is UiState.Loading

    PageColumn(title = "好友申请与关系") {
        val relations = state.relations
        if (relations == null) {
            Text("正在进入…")
            return@PageColumn
        }
        PageStateHost(state = relations, emptyText = "还没有好友关系", onRetry = { vm.loadRelations() }) { items ->
            items.forEach { RelationRow(it) }
        }
        HorizontalDivider()
        Text("发起好友申请", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = recipient,
            onValueChange = { recipient = it },
            label = { Text("对方账号 ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = message,
            onValueChange = { message = it },
            label = { Text("附言（可留空）") },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { vm.sendRelationRequest(recipient.trim(), message.trim()) },
            enabled = !busy && recipient.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("发送申请") }

        Text("接受好友申请", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = requestId,
            onValueChange = { requestId = it },
            label = { Text("申请 ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            onClick = { vm.acceptRelationRequest(requestId.trim()) },
            enabled = !busy && requestId.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("接受申请") }

        MessageBanner(state.relationAction)
        OutlinedButton(onClick = { vm.go(AppScreen.Home) }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
private fun RelationRow(relation: RelationView) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(relation.otherDisplayName ?: relation.otherAccountId, style = MaterialTheme.typography.titleSmall)
            Text(relation.otherAccountId, style = MaterialTheme.typography.bodySmall)
            Text("状态：${relation.status}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

// ------------------------------------------------------------------ account switch

@Composable
private fun AccountSwitchScreen(vm: AppViewModel, state: AppState) {
    PageColumn(title = "切换服务器 / 账号") {
        MessageBanner(state.actionMessage)
        val activeSrv = currentActiveServer(state)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "当前服务器：${activeSrv?.displayName ?: "未选择服务器"}",
                    style = MaterialTheme.typography.titleSmall,
                )
                if (activeSrv != null) {
                    Text(activeSrv.baseUrl, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { vm.go(AppScreen.ServerSelection) },
                        modifier = Modifier.weight(1f),
                    ) { Text("切换服务器") }
                    OutlinedButton(
                        onClick = { vm.go(AppScreen.ModeSelection) },
                        modifier = Modifier.weight(1f),
                    ) { Text("运行模式") }
                }
                if (state.runModePlan.startsLocalServer || state.localServerRunning) {
                    OutlinedButton(
                        onClick = { vm.go(AppScreen.ServerHost) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("手机服务器管理") }
                }
            }
        }
        Text("已登录账号", style = MaterialTheme.typography.titleMedium)
        if (state.accounts.isEmpty()) {
            Text("还没有登录过账号")
        } else {
            state.accounts.forEach { account -> AccountRow(account, state, vm) }
        }
        Button(
            onClick = { vm.go(AppScreen.Auth) },
            enabled = !state.submitting,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("登录其他账号") }
        OutlinedButton(onClick = { vm.go(AppScreen.Home) }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
private fun AccountRow(account: AccountSummary, state: AppState, vm: AppViewModel) {
    val active = state.activeAccount?.key == account.key
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                (if (active) "● " else "") + account.displayName,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(account.key.accountId, style = MaterialTheme.typography.bodySmall)
            Text(account.key.serverId, style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = { vm.switchAccount(account) },
                enabled = !active && !state.submitting,
            ) { Text(if (active) "当前账号" else "切换") }
        }
    }
}

// ------------------------------------------------------------------ conversations / chat

@Composable
private fun ConversationsScreen(vm: AppViewModel, state: AppState) {
    PageColumn(title = "消息") {
        val list = state.conversations
        if (list == null) {
            Text("正在进入…")
            return@PageColumn
        }
        PageStateHost(
            state = list,
            emptyText = "还没有会话",
            onRetry = { vm.loadConversations() },
        ) { items ->
            items.forEach { summary ->
                ConversationRow(summary) { vm.openChat(summary) }
            }
            if (state.conversationHasMore) {
                OutlinedButton(
                    onClick = { vm.loadConversations(loadMore = true) },
                    enabled = !state.conversationsLoadingMore,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (state.conversationsLoadingMore) "加载中…" else "加载更多会话") }
            }
        }
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
private fun ConversationRow(summary: openchat.contracts.model.ConversationSummary, onClick: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                summary.counterpartAccountId.ifBlank { summary.conversationId },
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                summary.lastMessageContent?.takeIf { it.isNotBlank() } ?: "（暂无消息）",
                style = MaterialTheme.typography.bodyMedium,
            )
            unreadBadge(summary.unreadCount)?.let {
                Text("未读 $it", style = MaterialTheme.typography.labelSmall)
            }
            Button(onClick = onClick) { Text("打开会话") }
        }
    }
}

@Composable
private fun ChatScreen(vm: AppViewModel, state: AppState) {
    val conversation = state.chat
    val title = conversation?.let { it.counterpartAccountId.ifBlank { it.conversationId } } ?: "聊天"
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 9),
    ) { uris ->
        if (uris.isEmpty()) {
            vm.applyImagePick(ImagePickOutcome.Cancelled)
            return@rememberLauncherForActivityResult
        }
        val picked = mutableListOf<PickedImage>()
        var rejection: String? = null
        uris.forEach { uri ->
            when (val result = AndroidImageIntake.prepare(context, uri)) {
                is AndroidImageIntake.Result.Picked -> picked += result.image
                is AndroidImageIntake.Result.Rejected -> rejection = result.message
            }
        }
        vm.applyImagePick(ImagePickOutcome.Picked(picked))
        rejection?.let(vm::rejectPickedImage)
    }
    val permission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        // Denied still opens the system photo picker; nothing else is disabled.
        vm.onGalleryAccess(GalleryPermission.access(granted))
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    val requestPick = {
        val permissionName = GalleryPermission.requiredPermission(Build.VERSION.SDK_INT)
        val granted = context.checkSelfPermission(permissionName) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) {
            vm.onGalleryAccess(GalleryPermission.access(true))
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } else {
            permission.launch(permissionName)
        }
    }
    val microphone = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        vm.onMicrophoneAccess(if (granted) MicrophoneAccess.GRANTED else MicrophoneAccess.DENIED)
        // Denial only disables recording; the rest of the chat keeps working.
        if (granted) vm.startVoiceRecording()
    }
    val requestVoice = {
        val granted = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) {
            vm.onMicrophoneAccess(MicrophoneAccess.GRANTED)
            vm.startVoiceRecording()
        } else {
            microphone.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }
    PageColumn(title = title) {
        if (conversation == null) {
            Text("未选择会话")
            return@PageColumn
        }
        if (state.messageHasMore) {
            OutlinedButton(
                onClick = { vm.loadMessages(loadMore = true) },
                enabled = !state.messagesLoadingMore,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.messagesLoadingMore) "加载中…" else "加载更早消息") }
        }
        val messages = state.messages
        if (messages == null) {
            Text("正在进入…")
            return@PageColumn
        }
        when (messages) {
            // A locally accepted/pending row must stay visible even when the
            // server has no history yet, so Empty renders the merged rows too.
            is openchat.client.android.core.UiState.Content,
            is openchat.client.android.core.UiState.Empty,
            -> {
                val lines = chatLines(state)
                if (lines.isEmpty()) {
                    Text("还没有消息，发送第一条吧")
                } else {
                    lines.forEach { line ->
                        ChatRow(
                            line = line,
                            onRetry = { vm.retryMessage(line.messageId) },
                            state = state,
                            onToggleVoice = { mediaId -> vm.toggleVoicePlayback(mediaId) },
                        )
                    }
                }
            }
            else -> PageStateHost(
                state = messages,
                emptyText = "还没有消息，发送第一条吧",
                onRetry = { vm.loadMessages() },
            ) {}
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = state.chatDraft,
                onValueChange = { vm.editChatDraft(it) },
                label = { Text("消息") },
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = { vm.sendMessage() },
                enabled = !state.sending && state.chatDraft.isNotBlank(),
            ) { Text(if (state.sending) "发送中…" else "发送") }
        }
        ImageOutbox(vm, state, onPick = requestPick)
        VoiceBar(vm, state, onRecord = requestVoice)
        MessageBanner(state.chatAction)
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回会话列表") }
    }
}

/** Image outbox: ordered preview, per-image upload state and the send entry. */
@Composable
private fun ImageOutbox(vm: AppViewModel, state: AppState, onPick: () -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedButton(onClick = onPick, enabled = !state.uploadingImages) { Text("选择图片") }
        if (state.pickedImages.isNotEmpty()) {
            OutlinedButton(
                onClick = { vm.clearPickedImages() },
                enabled = !state.uploadingImages,
            ) { Text("清空") }
            Button(
                onClick = { vm.sendPickedImages() },
                enabled = !state.uploadingImages,
            ) {
                Text(
                    if (state.uploadingImages) {
                        "上传中…"
                    } else {
                        "发送图片（${state.pickedImages.size}）"
                    },
                )
            }
        }
    }
    state.pickerNotice?.let {
        Text(it, style = MaterialTheme.typography.labelSmall)
    }
    state.pickedImages.forEachIndexed { index, image ->
        PickedImageRow(
            index = index,
            lastIndex = state.pickedImages.lastIndex,
            image = image,
            upload = state.imageUploads[image.id],
            busy = state.uploadingImages,
            vm = vm,
        )
    }
    MessageBanner(state.imageAction)
}

@Composable
private fun PickedImageRow(
    index: Int,
    lastIndex: Int,
    image: PickedImage,
    upload: UploadState?,
    busy: Boolean,
    vm: AppViewModel,
) {
    val thumbnail = remember(image.id) { AndroidImageIntake.thumbnail(image.bytes) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (thumbnail != null) {
                Image(
                    bitmap = thumbnail,
                    contentDescription = "第 ${index + 1} 张图片",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(56.dp),
                )
            }
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    "#${index + 1} ${image.displayName ?: "图片"}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "${image.width}x${image.height} · ${image.bytes.size / 1024} KB",
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(uploadLabel(upload), style = MaterialTheme.typography.labelSmall)
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                OutlinedButton(
                    onClick = { vm.movePickedImageUp(image.id) },
                    enabled = !busy && index > 0,
                ) { Text("上移") }
                OutlinedButton(
                    onClick = { vm.movePickedImageDown(image.id) },
                    enabled = !busy && index < lastIndex,
                ) { Text("下移") }
                OutlinedButton(
                    onClick = { vm.removePickedImage(image.id) },
                    enabled = !busy,
                ) { Text("移除") }
            }
        }
    }
}

private fun uploadLabel(state: UploadState?): String = when (state) {
    null, UploadState.Queued -> "待上传"
    UploadState.Uploading -> "上传中…"
    is UploadState.Uploaded -> "已上传（${state.mediaId}）"
    is UploadState.Failed -> "上传失败：${state.message}，可重试"
}

@Composable
private fun ChatRow(
    line: ChatLine,
    onRetry: () -> Unit,
    state: AppState,
    onToggleVoice: (String) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(line.content, style = MaterialTheme.typography.bodyLarge)
            val mediaId = line.mediaId
            if (line.mediaKind == "voice" && mediaId != null && !line.recalled) {
                VoicePlaybackRow(mediaId, state, onToggleVoice)
            }
            line.quoteSummary?.let {
                Text("引用：$it", style = MaterialTheme.typography.bodySmall)
            }
            // Provenance is always visible, including the explicit unknown case.
            Text(
                line.sourceLabel + if (line.mine) " · 我方消息" else "",
                style = MaterialTheme.typography.labelSmall,
            )
            line.deliveryLabel?.let {
                Text(it, style = MaterialTheme.typography.labelSmall)
            }
            if (line.deliveryLabel == deliveryLabel(OutgoingDelivery.FAILED)) {
                OutlinedButton(onClick = onRetry) { Text("重试发送") }
            }
        }
    }
}

/** Play / pause / resume for one voice message; only one clip plays at a time. */
@Composable
private fun VoicePlaybackRow(mediaId: String, state: AppState, onToggle: (String) -> Unit) {
    val playback = state.voicePlayback
    val label = when {
        playback is VoicePlaybackState.Playing && playback.mediaId == mediaId ->
            "暂停 ${formatVoiceDuration(playback.positionMs)} / ${formatVoiceDuration(playback.durationMs)}"
        playback is VoicePlaybackState.Paused && playback.mediaId == mediaId ->
            "继续 ${formatVoiceDuration(playback.positionMs)}"
        else -> {
            val duration = state.voiceDurations[mediaId]
            if (duration == null) "播放语音" else "播放语音 ${formatVoiceDuration(duration)}"
        }
    }
    OutlinedButton(onClick = { onToggle(mediaId) }) { Text(label) }
    if (playback is VoicePlaybackState.Failed && playback.mediaId == mediaId) {
        Text("播放失败：${playback.message}", style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * Voice bar: record, live duration against the frozen 60 s limit, cancel,
 * send and upload state. Microphone denial leaves every other control usable.
 */
@Composable
private fun VoiceBar(vm: AppViewModel, state: AppState, onRecord: () -> Unit) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when (val voice = state.voice) {
            VoiceRecordingState.Idle -> {
                OutlinedButton(
                    onClick = onRecord,
                    enabled = !state.voiceSending,
                ) { Text("按住说话") }
            }
            is VoiceRecordingState.Recording -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "录音中 ${formatVoiceDuration(voice.elapsedMs)} / " +
                            formatVoiceDuration(60_000),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onClick = { vm.stopVoiceRecording() }) { Text("停止") }
                    OutlinedButton(onClick = { vm.cancelVoiceRecording() }) { Text("取消") }
                }
                Text("上限 1:00，到点自动停止", style = MaterialTheme.typography.labelSmall)
            }
            is VoiceRecordingState.Ready -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "已录音 ${formatVoiceDuration(voice.durationMs)}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(
                        onClick = { vm.sendRecordedVoice() },
                        enabled = !state.voiceSending,
                    ) {
                        Text(
                            if (state.voiceSending) "发送中…" else "发送语音",
                        )
                    }
                    OutlinedButton(
                        onClick = { vm.cancelVoiceRecording() },
                        enabled = !state.voiceSending,
                    ) { Text("删除") }
                }
            }
            is VoiceRecordingState.TooShort -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "录音过短（${formatVoiceDuration(voice.elapsedMs)}），未上传",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedButton(onClick = onRecord) { Text("重新录音") }
                }
            }
            is VoiceRecordingState.Failed -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(voice.failure.message, style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = { vm.resetVoiceResult() }) { Text("知道了") }
                }
            }
        }
        state.voiceUpload?.let {
            Text(voiceUploadLabel(it), style = MaterialTheme.typography.labelSmall)
        }
        state.microphoneNotice?.let {
            Text(it, style = MaterialTheme.typography.labelSmall)
        }
        MessageBanner(state.voiceAction)
    }
}

private fun voiceUploadLabel(state: UploadState?): String = when (state) {
    null, UploadState.Queued -> "待上传"
    UploadState.Uploading -> "语音上传中…"
    is UploadState.Uploaded -> "语音已上传"
    is UploadState.Failed -> "语音上传失败：${state.message}，可重试"
}

// ------------------------------------------------------------------ moments (T-P4-06)

@Composable
private fun MomentsScreen(vm: AppViewModel, state: AppState) {
    val self = state.activeAccount?.key?.accountId
    PageColumn(title = "星语 · 动态流") {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Button(onClick = { vm.openMomentComposer() }, modifier = Modifier.weight(1f)) {
                Text("发布动态")
            }
            OutlinedButton(onClick = { vm.loadMoments() }, modifier = Modifier.weight(1f)) {
                Text("刷新")
            }
        }
        OutlinedButton(onClick = { vm.go(AppScreen.Home) }, modifier = Modifier.fillMaxWidth()) {
            Text("返回主页")
        }
        MessageBanner(state.momentAction)
        PageStateHost(
            state = state.moments ?: UiState.Loading,
            modifier = Modifier.fillMaxWidth(),
            emptyText = "还没有可见的动态",
            onRetry = { vm.loadMoments() },
        ) { items ->
            items.forEach { moment ->
                MomentCard(
                    moment = moment,
                    selfAccountId = self,
                    onOpen = { vm.openMomentDetail(moment) },
                    onOpenSpace = { vm.openPersonalSpace(moment.authorAccountId) },
                )
            }
            if (state.momentHasMore) {
                OutlinedButton(
                    onClick = { vm.loadMoments(loadMore = true) },
                    enabled = !state.momentsLoadingMore,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (state.momentsLoadingMore) "加载中…" else "加载更多") }
            }
        }
    }
}

@Composable
private fun MomentDetailScreen(vm: AppViewModel, state: AppState) {
    val self = state.activeAccount?.key?.accountId
    PageColumn(title = "动态详情") {
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
        MessageBanner(state.momentAction)
        PageStateHost(
            state = state.openedMoment ?: UiState.Loading,
            modifier = Modifier.fillMaxWidth(),
            emptyText = "动态不存在或不可见",
            onRetry = { vm.loadMomentDetail() },
        ) { moment ->
            MomentBody(moment)
            OutlinedButton(
                onClick = { vm.openPersonalSpace(moment.authorAccountId) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("查看作者个人空间") }

            if (MomentFeed.isAuthor(moment, self)) {
                HorizontalDivider()
                MomentAudienceEditor(
                    initialScope = moment.audienceScope,
                    busy = state.momentAction is UiState.Loading,
                    submitLabel = "保存受众",
                    onSubmit = { scope, targets -> vm.updateMomentAudience(scope, targets) },
                )
                HorizontalDivider()
                MomentDeleteControl(
                    busy = state.momentAction is UiState.Loading,
                    onDelete = { vm.deleteMoment(moment.momentId) },
                )
            }
        }
    }
}

@Composable
private fun MomentComposerScreen(vm: AppViewModel, state: AppState) {
    val composer = state.composer
    PageColumn(title = "发布动态") {
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
        OutlinedTextField(
            value = composer.content,
            onValueChange = vm::editMomentContent,
            label = { Text("动态正文") },
            minLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "还可输入 ${composer.remainingChars} 字",
            style = MaterialTheme.typography.bodySmall,
        )

        if (composer.mediaIds.isNotEmpty()) {
            Text("图片（顺序即展示顺序）", style = MaterialTheme.typography.titleMedium)
            composer.mediaIds.forEachIndexed { index, mediaId ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("${index + 1}. $mediaId", modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { vm.moveMomentImageUp(mediaId) }, enabled = index > 0) { Text("↑") }
                    OutlinedButton(
                        onClick = { vm.moveMomentImageDown(mediaId) },
                        enabled = index < composer.mediaIds.lastIndex,
                    ) { Text("↓") }
                    OutlinedButton(onClick = { vm.removeMomentImage(mediaId) }) { Text("移除") }
                }
            }
        }

        HorizontalDivider()
        Text("受众", style = MaterialTheme.typography.titleMedium)
        Text("当前选择：${MomentFeed.audienceLabel(composer.audience)}", style = MaterialTheme.typography.bodyMedium)
        MomentAudienceEditor(
            initialScope = composer.audience.scope,
            initialTargets = composer.audience.targetAccountIds,
            busy = state.composerBusy,
            submitLabel = null,
            onSubmit = { scope, targets ->
                vm.chooseMomentAudience(scope)
                if (scope == MomentAudienceScope.SPECIFIED) vm.setMomentAudienceTargets(targets)
            },
        )

        state.composerError?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        MessageBanner(state.composerNotice)

        Button(
            onClick = { vm.publishMoment() },
            enabled = !state.composerBusy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (state.composerBusy) "处理中…" else "发布") }
        OutlinedButton(
            onClick = { vm.saveMomentDraft() },
            enabled = !state.composerBusy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("保存草稿") }
        OutlinedButton(
            onClick = { vm.discardMomentDraft() },
            enabled = !state.composerBusy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("放弃草稿") }
    }
}

@Composable
private fun PersonalSpaceScreen(vm: AppViewModel, state: AppState) {
    val self = state.activeAccount?.key?.accountId
    PageColumn(title = "个人空间") {
        OutlinedButton(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("返回") }
        state.personalSpaceAccountId?.let {
            Text("账号：$it", style = MaterialTheme.typography.bodyMedium)
        }
        MessageBanner(state.momentAction)
        PageStateHost(
            state = state.personalSpace ?: UiState.Loading,
            modifier = Modifier.fillMaxWidth(),
            emptyText = "该账号暂无可查看的动态",
            onRetry = { vm.loadPersonalSpace() },
        ) { items ->
            items.forEach { moment ->
                MomentCard(
                    moment = moment,
                    selfAccountId = self,
                    onOpen = { vm.openMomentDetail(moment) },
                )
            }
            if (state.personalSpaceHasMore) {
                OutlinedButton(
                    onClick = { vm.loadPersonalSpace(loadMore = true) },
                    enabled = !state.personalSpaceLoadingMore,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (state.personalSpaceLoadingMore) "加载中…" else "加载更多") }
            }
        }
    }
}

@Composable
private fun MomentCard(
    moment: MomentView,
    selfAccountId: String?,
    onOpen: () -> Unit,
    onOpenSpace: (() -> Unit)? = null,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                if (MomentFeed.isAuthor(moment, selfAccountId)) "我" else moment.authorAccountId,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                moment.content.ifBlank { "（无正文）" },
                style = MaterialTheme.typography.bodyLarge,
            )
            val media = MomentFeed.mediaSummary(moment)
            Text(
                listOfNotNull(
                    media.takeIf { it.isNotEmpty() },
                    MomentFeed.audienceLabel(moment),
                    sourceLabel(moment.source),
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(moment.createdAt, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpen) { Text("详情") }
                if (onOpenSpace != null) {
                    OutlinedButton(onClick = onOpenSpace) { Text("个人空间") }
                }
            }
        }
    }
}

@Composable
private fun MomentBody(moment: MomentView) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(moment.content.ifBlank { "（无正文）" }, style = MaterialTheme.typography.bodyLarge)
            Text("作者：${moment.authorAccountId}", style = MaterialTheme.typography.bodySmall)
            Text(
                "受众：${MomentFeed.audienceLabel(moment)}（版本 ${moment.audienceVersion}）",
                style = MaterialTheme.typography.bodySmall,
            )
            MomentFeed.mediaSummary(moment).takeIf { it.isNotEmpty() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            Text(sourceLabel(moment.source), style = MaterialTheme.typography.bodySmall)
            Text("发布于 ${moment.createdAt}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Audience picker shared by the composer and the detail page (FR-MOM-012 / 014). */
@Composable
private fun MomentAudienceEditor(
    initialScope: MomentAudienceScope,
    initialTargets: List<String> = emptyList(),
    busy: Boolean,
    submitLabel: String?,
    onSubmit: (MomentAudienceScope, List<String>) -> Unit,
) {
    var scope by remember(initialScope) { mutableStateOf(initialScope) }
    var targets by remember(initialTargets) {
        mutableStateOf(initialTargets.joinToString(", "))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        AudienceChoice("全部联系人", scope == MomentAudienceScope.ALL_CONTACTS, busy) {
            scope = MomentAudienceScope.ALL_CONTACTS
            if (submitLabel == null) onSubmit(scope, emptyList())
        }
        AudienceChoice("指定联系人", scope == MomentAudienceScope.SPECIFIED, busy) {
            scope = MomentAudienceScope.SPECIFIED
            if (submitLabel == null) onSubmit(scope, parseAccountIds(targets))
        }
        AudienceChoice("仅自己", scope == MomentAudienceScope.SELF_ONLY, busy) {
            scope = MomentAudienceScope.SELF_ONLY
            if (submitLabel == null) onSubmit(scope, emptyList())
        }
    }
    if (scope == MomentAudienceScope.SPECIFIED) {
        OutlinedTextField(
            value = targets,
            onValueChange = {
                targets = it
                if (submitLabel == null) onSubmit(MomentAudienceScope.SPECIFIED, parseAccountIds(it))
            },
            label = { Text("目标账号 ID（逗号分隔）") },
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (submitLabel != null) {
        Button(
            onClick = { onSubmit(scope, parseAccountIds(targets)) },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(submitLabel) }
    }
}

@Composable
private fun RowScope.AudienceChoice(label: String, selected: Boolean, busy: Boolean, onClick: () -> Unit) {
    val modifier = Modifier.weight(1f)
    if (selected) {
        Button(onClick = onClick, enabled = !busy, modifier = modifier) { Text(label) }
    } else {
        OutlinedButton(onClick = onClick, enabled = !busy, modifier = modifier) { Text(label) }
    }
}

@Composable
private fun MomentDeleteControl(busy: Boolean, onDelete: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    if (!confirming) {
        OutlinedButton(onClick = { confirming = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text("删除动态")
        }
    } else {
        Text("删除后不可恢复，确认删除？")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { confirming = false; onDelete() },
                enabled = !busy,
                modifier = Modifier.weight(1f),
            ) { Text("确认删除") }
            OutlinedButton(
                onClick = { confirming = false },
                enabled = !busy,
                modifier = Modifier.weight(1f),
            ) { Text("取消") }
        }
    }
}

private fun parseAccountIds(raw: String): List<String> =
    raw.split(',', '，', ' ', '\n', '\t')
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()

// ------------------------------------------------------------------ shared bits

// ------------------------------------------------------------------ run mode

/**
 * Starts a mode, first asking for the notification permission the on-going phone-server
 * notification needs on Android 13+ (D-A-463).
 *
 * Starting is never blocked on the grant: a denial only hides the notification, while
 * refusing to start would remove the server entirely. The request therefore runs first and
 * the start follows either way.
 */
@Composable
private fun rememberServerStartAction(vm: AppViewModel, mode: AppRunMode): () -> Unit {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        vm.selectMode(mode)
    }
    return {
        val required = ServerNotificationPermission.requiredPermission(Build.VERSION.SDK_INT)
        when {
            required == null -> vm.selectMode(mode)
            context.checkSelfPermission(required) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED -> vm.selectMode(mode)
            else -> permission.launch(required)
        }
    }
}

/**
 * Startup and mode-selection page (T-P7-03 / spec 9.2): three entries, the current
 * initialization state and the last status persisted by the previous run.
 */
@Composable
private fun ModeSelectionScreen(vm: AppViewModel, state: AppState) {
    val startActions = AppRunMode.entries.associateWith { rememberServerStartAction(vm, it) }
    PageColumn(title = "星语 · 运行模式") {
        // D-A-478: on cold start the plan is only the saved preference; say so rather
        // than implying the seeded serving mode is already running (AC-24).
        val modeValue = state.runModePlan.mode.label +
            if (state.runModePlan.startsLocalServer && !state.localServerRunning) "（本进程未启动）" else ""
        LabeledValue("当前模式", modeValue)
        // D-A-490: an external STOP must not leave "就绪" next to "（本进程未启动）".
        val initStatus = serverRunStatusFor(state)
        LabeledValue("初始化状态", initStatus)
        LabeledValue("上次状态", state.lastModeStatus ?: "暂无记录")
        MessageBanner(state.modeMessage)
        AppRunMode.entries.forEach { mode ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(mode.label, style = MaterialTheme.typography.titleMedium)
                    Text(mode.description, style = MaterialTheme.typography.bodySmall)
                    Button(
                        onClick = { startActions.getValue(mode)() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (mode == state.runModePlan.mode) "重新应用此模式" else "选择此模式")
                    }
                }
            }
        }
        if (state.runModePlan.clientEnabled) {
            OutlinedButton(
                onClick = { vm.go(AppScreen.ServerSelection) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("进入客户端") }
        } else {
            Text(
                "仅手机服务器模式下客户端界面停用；其他设备通过本机地址连接。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        OutlinedButton(
            onClick = { vm.go(AppScreen.ServerHost) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("手机服务器管理") }
    }
}

/**
 * Phone-server management page (spec 10.x): state, address, port, reach, storage and the
 * ongoing notification. Failure states never claim messages were delivered (AC-24).
 */
@Composable
private fun ServerHostScreen(vm: AppViewModel, state: AppState) {
    val plan = state.runModePlan
    // D-A-477: an explicit stop falls back to client-only, and this page is also reachable
    // from mode selection under a client-only plan. Never name an address or a reach
    // scope for a plan that starts no local server (AC-24).
    // D-A-478: the seeded cold-start plan is not a running server; only a confirmed
    // start/restart in this process may turn the address into a fact.
    // D-A-484: derive through the shared helper so the wiring is test-covered.
    val facts = serverHostFactsFor(state)
    val startServer = rememberServerStartAction(vm, plan.mode)
    PageColumn(title = "手机服务器") {
        val runStatus = serverRunStatusFor(state)
        LabeledValue("运行状态", runStatus)
        LabeledValue("运行模式", plan.mode.label)
        LabeledValue("监听地址", facts.listeningAddress)
        LabeledValue("访问范围", facts.reach)
        LabeledValue("存储", "数据统一收拢在手机服务器数据根目录内，备份输出目录在根目录之外")
        LabeledValue("常驻通知", "运行期间显示不可隐藏的通知；异常停止不会误报消息已送达")
        LabeledValue("服务器 ID", state.modeMetadata?.serverId ?: "启动后由服务器公布")
        LabeledValue("证书指纹", state.modeMetadata?.certFingerprint ?: "启动后由服务器公布")
        LabeledValue("日志", "通过常驻通知与系统日志查看运行状态")
        MessageBanner(state.modeMessage)
        if (plan.startsLocalServer) {
            Button(
                onClick = startServer,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("启动 / 重启手机服务器") }
            OutlinedButton(
                onClick = { vm.stopLocalServer() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("停止手机服务器") }
        }
        if (plan.clientEnabled) {
            if (state.activeAccount != null) {
                Button(
                    onClick = { vm.go(AppScreen.Home) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("返回聊天首页") }
            }
            OutlinedButton(
                onClick = { vm.go(AppScreen.ServerSelection) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.activeAccount != null) "选择 / 切换服务器" else "进入客户端") }
        }
        OutlinedButton(
            onClick = { vm.go(AppScreen.ModeSelection) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("返回运行模式") }
        if (state.modeInit == ModeInitStatus.FAILED) {
            Text(
                "启动失败时不会虚报运行状态；请检查常驻通知或重新启动。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun PageColumn(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        content()
    }
}

@Composable
private fun MenuButton(label: String, onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

@Composable
private fun LabeledValue(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

/** Inline banner for an action result; keeps the page itself interactive. */
@Composable
private fun MessageBanner(state: UiState<*>?) {
    if (state == null) return
    when (state) {
        is UiState.Content -> Text(
            state.value?.toString().orEmpty().ifBlank { "操作成功" },
            style = MaterialTheme.typography.bodyMedium,
        )
        is UiState.Failure -> Text("${state.message}${state.code?.let { "（$it）" } ?: ""}")
        is UiState.Offline -> Text("网络不可用：${state.message}")
        is UiState.PermissionDenied -> Text("没有权限或会话已过期")
        is UiState.Loading -> Text("处理中…")
        is UiState.Empty -> Unit
    }
}
