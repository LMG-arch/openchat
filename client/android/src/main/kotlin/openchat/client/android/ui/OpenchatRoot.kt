package openchat.client.android.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    val bridge = remember(container) { ImFeatureBridge(container) }

    BackHandler(
        enabled = state.screen != AppScreen.ModeSelection,
    ) { vm.back() }

    CompositionLocalProvider(
        LocalImBridge provides bridge,
        LocalMediaLoader provides bridge::loadMediaBitmap,
    ) {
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
    Surface(
        color = ImColors.cardBg(),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            WeChatAvatar(seed = server.serverId, label = server.displayName, size = 42.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    server.displayName,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ImColors.textPrimary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    server.baseUrl,
                    fontSize = 12.sp,
                    color = ImColors.textSecondary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Button(
                onClick = onSelect,
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(8.dp),
            ) { Text("登录", color = Color.White) }
            TextButton(onClick = onRemove) {
                Text("移除", color = ImColors.DangerRed, fontSize = 13.sp)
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

// ------------------------------------------------------------------ synced identity resolvers

private data class ResolvedSelf(
    val displayName: String,
    val accountNo: String,
    val avatarMediaId: String?,
    val coverMediaId: String?,
    val signature: String?,
)

private data class ResolvedPeer(
    val title: String,
    val subtitle: String?,
    val avatarMediaId: String?,
    val online: Boolean?,
)

private fun resolveSelf(state: AppState, active: AccountSummary): ResolvedSelf {
    val prof = (state.profile as? UiState.Content)?.value
    val name = friendlyAccountTitle(prof?.displayName ?: active.displayName, active.key.accountId)
    val no = formatAccountNo(prof?.accountNo, active.key.accountId)
    return ResolvedSelf(
        displayName = name,
        accountNo = no,
        avatarMediaId = prof?.avatarMediaId,
        coverMediaId = prof?.coverMediaId,
        signature = prof?.signature?.takeIf { it.isNotBlank() },
    )
}

private fun resolvePeer(
    state: AppState,
    summary: openchat.contracts.model.ConversationSummary,
): ResolvedPeer {
    val groups = (state.groups as? UiState.Content)?.value.orEmpty()
    groups.firstOrNull { it.conversationId == summary.conversationId }?.let { g ->
        return ResolvedPeer(
            title = g.name.ifBlank { "群聊" },
            subtitle = "群聊 · ${g.activeMemberCount}人",
            avatarMediaId = null,
            online = null,
        )
    }
    val relations = (state.relations as? UiState.Content)?.value.orEmpty()
    relations.firstOrNull { it.otherAccountId == summary.counterpartAccountId }?.let { rel ->
        val name = friendlyAccountTitle(rel.otherDisplayName, rel.otherAccountId)
        return ResolvedPeer(
            title = name,
            subtitle = if (rel.otherOnline == true) "在线" else rel.otherAccountNo?.let { "星语号：$it" },
            avatarMediaId = rel.otherAvatarMediaId,
            online = rel.otherOnline,
        )
    }
    val raw = summary.counterpartAccountId.ifBlank { summary.conversationId }
    return ResolvedPeer(
        title = friendlyAccountTitle(raw, raw),
        subtitle = null,
        avatarMediaId = null,
        online = null,
    )
}

// ------------------------------------------------------------------ home (WeChat / QQ 4-Tab Shell)

@Composable
private fun HomeScreen(vm: AppViewModel, state: AppState) {
    val active = state.activeAccount
    if (active == null) {
        PageColumn(title = "星语") {
            Surface(
                color = ImColors.cardBg(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    WeChatAvatar(seed = "openchat", label = "星", size = 64.dp, cornerRadius = 16.dp)
                    Text("欢迎使用星语", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = ImColors.textPrimary())
                    Text("请先选择服务器并登录账号", fontSize = 13.sp, color = ImColors.textSecondary())
                    Button(
                        onClick = { vm.go(AppScreen.Auth) },
                        colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("去登录", color = Color.White) }
                    OutlinedButton(
                        onClick = { vm.go(AppScreen.ServerSelection) },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("选择 / 切换服务器") }
                    OutlinedButton(
                        onClick = { vm.go(AppScreen.ModeSelection) },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("切换运行模式 / 手机服务器") }
                }
            }
        }
        return
    }

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    // Preload profile + relations + groups + conversations on login so names,
    // incremental account_no (e.g. 01/02), avatars and online dots stay 100% in sync with PC.
    LaunchedEffect(active.key) {
        if (state.profile == null) vm.loadProfile()
        if (state.relations == null) vm.loadRelations()
        if (state.groups == null) vm.loadGroups()
        if (state.conversations == null) vm.loadConversations()
    }
    LaunchedEffect(active.key, selectedTab) {
        when (selectedTab) {
            0 -> if (state.conversations == null) vm.loadConversations()
            1 -> if (state.relations == null) vm.loadRelations()
            2 -> if (state.moments == null) vm.loadMoments()
            3 -> if (state.profile == null) vm.loadProfile()
        }
    }

    val unreadTotal = ((state.conversations as? UiState.Content)?.value?.sumOf { it.unreadCount } ?: 0L).toInt()
    val activeSrv = currentActiveServer(state)
    val topTitle = when (selectedTab) {
        0 -> "星语"
        1 -> "通讯录"
        2 -> "动态"
        else -> "我"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(if (selectedTab == 2) ImColors.momentsBg() else ImColors.pageBg()),
    ) {
        if (selectedTab != 2) {
            WeChatTopBar(
                title = topTitle,
                subtitle = if (selectedTab == 0 && activeSrv != null) activeSrv.displayName else null,
                actions = {
                    when (selectedTab) {
                        0 -> {
                            TextButton(onClick = { vm.loadConversations() }) {
                                Text("刷新", color = ImColors.textPrimary(), fontSize = 13.sp)
                            }
                            TextButton(onClick = { vm.go(AppScreen.Groups) }) {
                                Text("+ 群聊", color = ImColors.WeChatGreen, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        1 -> {
                            TextButton(onClick = { vm.go(AppScreen.RelationRequests) }) {
                                Text("+ 添加好友", color = ImColors.WeChatGreen, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        else -> {
                            if (state.runModePlan.startsLocalServer || state.localServerRunning) {
                                TextButton(onClick = { vm.go(AppScreen.ServerHost) }) {
                                    Text("手机服", color = ImColors.WeChatGreen, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                },
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selectedTab) {
                0 -> HomeMessagesTab(vm, state)
                1 -> HomeContactsTab(vm, state)
                2 -> HomeMomentsTab(vm, state, active)
                else -> HomeMeTab(vm, state, active, activeSrv)
            }
        }

        WeChatBottomNavBar(
            selectedTab = selectedTab,
            unreadTotal = unreadTotal,
            onSelect = { selectedTab = it },
        )
    }
}

@Composable
private fun HomeMessagesTab(vm: AppViewModel, state: AppState) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        state.actionMessage?.let {
            Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { MessageBanner(it) }
        }
        val list = state.conversations
        if (list == null) {
            Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                Text("正在同步消息…", color = ImColors.textSecondary(), fontSize = 14.sp)
            }
            return
        }
        PageStateHost(
            state = list,
            emptyText = "暂无聊天消息，去通讯录找好友聊一句吧",
            onRetry = { vm.loadConversations() },
            modifier = Modifier.fillMaxWidth(),
        ) { items ->
            WeChatSectionCard {
                items.forEachIndexed { idx, summary ->
                    ConversationRow(
                        summary = summary,
                        peer = resolvePeer(state, summary),
                        showDivider = idx < items.lastIndex,
                        onClick = { vm.openChat(summary) },
                    )
                }
            }
            if (state.conversationHasMore) {
                Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                    TextButton(
                        onClick = { vm.loadConversations(loadMore = true) },
                        enabled = !state.conversationsLoadingMore,
                    ) {
                        Text(
                            if (state.conversationsLoadingMore) "加载中…" else "加载更多会话",
                            color = ImColors.QqBlue,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeContactsTab(vm: AppViewModel, state: AppState) {
    val bridge = LocalImBridge.current
    val scope = rememberCoroutineScope()
    var expandedAccountId by rememberSaveable { mutableStateOf<String?>(null) }
    var quickStatus by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        WeChatSectionCard {
            WeChatMenuRow(
                iconText = "+",
                iconBg = ImColors.WarnAmber,
                title = "新的朋友",
                subtitle = "发起或处理好友申请",
                showDivider = true,
                onClick = { vm.go(AppScreen.RelationRequests) },
            )
            WeChatMenuRow(
                iconText = "群",
                iconBg = ImColors.WeChatGreen,
                title = "群聊",
                subtitle = "查看与管理混合群聊",
                showDivider = false,
                onClick = { vm.go(AppScreen.Groups) },
            )
        }
        quickStatus?.let { msg ->
            Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Text(msg, fontSize = 12.sp, color = ImColors.WeChatGreen)
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "我的好友",
            fontSize = 12.sp,
            color = ImColors.textSecondary(),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        val relations = state.relations
        if (relations == null) {
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text("正在加载通讯录…", color = ImColors.textSecondary(), fontSize = 14.sp)
            }
            return
        }
        PageStateHost(
            state = relations,
            emptyText = "还没有好友，点击上方「新的朋友」添加",
            onRetry = { vm.loadRelations() },
            modifier = Modifier.fillMaxWidth(),
        ) { items ->
            WeChatSectionCard {
                items.forEachIndexed { idx, relation ->
                    val name = friendlyAccountTitle(relation.otherDisplayName, relation.otherAccountId)
                    val expanded = expandedAccountId == relation.otherAccountId
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                expandedAccountId = if (expanded) null else relation.otherAccountId
                            },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            WeChatAvatar(
                                seed = relation.otherAccountId,
                                label = name,
                                size = 42.dp,
                                avatarMediaId = relation.otherAvatarMediaId,
                                online = relation.otherOnline,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(name, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = ImColors.textPrimary())
                                Text(
                                    relation.otherSignature?.takeIf { it.isNotBlank() }
                                        ?: "星语号：${formatAccountNo(relation.otherAccountNo, relation.otherAccountId)}",
                                    fontSize = 12.sp,
                                    color = ImColors.textSecondary(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                if (relation.otherOnline == true) "在线" else "好友",
                                fontSize = 11.sp,
                                color = if (relation.otherOnline == true) ImColors.WeChatGreen else ImColors.textSecondary(),
                            )
                        }
                        if (expanded) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(ImColors.momentsCommentBg())
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Button(
                                    onClick = {
                                        val existing = (state.conversations as? UiState.Content)?.value
                                            ?.firstOrNull { it.counterpartAccountId == relation.otherAccountId }
                                        if (existing != null) {
                                            vm.openChat(existing)
                                        } else if (bridge != null) {
                                            scope.launch {
                                                val err = bridge.sendDirectText(relation.otherAccountId, "你好")
                                                if (err == null) {
                                                    vm.loadConversations()
                                                    quickStatus = "已向 $name 发起会话，可在消息页查看"
                                                } else {
                                                    quickStatus = "发起会话失败：$err"
                                                }
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.weight(1f),
                                ) { Text("发消息", color = Color.White, fontSize = 13.sp) }
                                OutlinedButton(
                                    onClick = { vm.openPersonalSpace(relation.otherAccountId) },
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.weight(1f),
                                ) { Text("个人空间", fontSize = 13.sp) }
                            }
                        }
                        if (idx < items.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 70.dp),
                                thickness = 0.5.dp,
                                color = ImColors.divider(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeMomentsTab(vm: AppViewModel, state: AppState, active: AccountSummary) {
    val self = active.key.accountId
    val selfProfile = resolveSelf(state, active)
    val relationsMap = (state.relations as? UiState.Content)?.value
        ?.associateBy { it.otherAccountId }.orEmpty()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ImColors.momentsBg())
            .verticalScroll(rememberScrollState()),
    ) {
        WeChatMomentsCover(
            displayName = selfProfile.displayName,
            accountId = self,
            avatarMediaId = selfProfile.avatarMediaId,
            coverMediaId = selfProfile.coverMediaId,
            onRefresh = { vm.loadMoments() },
            onCompose = { vm.openMomentComposer() },
        )
        state.momentAction?.let {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) { MessageBanner(it) }
        }
        PageStateHost(
            state = state.moments ?: UiState.Loading,
            modifier = Modifier.fillMaxWidth(),
            emptyText = "还没有动态，点右上角相机分享一条吧",
            onRetry = { vm.loadMoments() },
        ) { items ->
            items.forEach { moment ->
                val avatarId = if (moment.authorAccountId == self) {
                    selfProfile.avatarMediaId
                } else {
                    relationsMap[moment.authorAccountId]?.otherAvatarMediaId
                }
                MomentCard(
                    moment = moment,
                    selfAccountId = self,
                    authorAvatarMediaId = avatarId,
                    onOpen = { vm.openMomentDetail(moment) },
                    onOpenSpace = { vm.openPersonalSpace(moment.authorAccountId) },
                    onRefresh = { vm.loadMoments() },
                )
            }
            if (state.momentHasMore) {
                Box(Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center) {
                    TextButton(
                        onClick = { vm.loadMoments(loadMore = true) },
                        enabled = !state.momentsLoadingMore,
                    ) {
                        Text(if (state.momentsLoadingMore) "加载中…" else "加载更多动态", color = ImColors.weChatLinkBlue())
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun HomeMeTab(
    vm: AppViewModel,
    state: AppState,
    active: AccountSummary,
    activeSrv: ServerProfile?,
) {
    val selfProfile = resolveSelf(state, active)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        // WeChat-style profile header card (synced with GET /accounts/me/profile)
        Surface(
            color = ImColors.cardBg(),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { vm.go(AppScreen.ProfileEdit) },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                WeChatAvatar(
                    seed = active.key.accountId,
                    label = selfProfile.displayName,
                    size = 62.dp,
                    cornerRadius = 10.dp,
                    avatarMediaId = selfProfile.avatarMediaId,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        selfProfile.displayName,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = ImColors.textPrimary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "星语号：${selfProfile.accountNo}",
                        fontSize = 13.sp,
                        color = ImColors.textSecondary(),
                    )
                    selfProfile.signature?.let { sig ->
                        Text(
                            sig,
                            fontSize = 12.sp,
                            color = ImColors.textSecondary(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text("编辑 ›", fontSize = 13.sp, color = ImColors.textSecondary())
            }
        }

        Spacer(Modifier.height(10.dp))

        WeChatSectionCard {
            WeChatMenuRow(
                iconText = "资",
                iconBg = ImColors.QqBlue,
                title = "我的资料",
                onClick = { vm.go(AppScreen.Profile) },
            )
            WeChatMenuRow(
                iconText = "态",
                iconBg = ImColors.WeChatGreen,
                title = "在线状态",
                onClick = { vm.go(AppScreen.AccountStatus) },
            )
            WeChatMenuRow(
                iconText = "AI",
                iconBg = ImColors.PurpleAccent,
                title = "Agent 凭证",
                subtitle = "管理接入本账号的外部 Agent",
                showDivider = false,
                onClick = { vm.go(AppScreen.AgentCredential) },
            )
        }

        Spacer(Modifier.height(10.dp))

        WeChatSectionCard {
            WeChatMenuRow(
                iconText = "服",
                iconBg = ImColors.TealAccent,
                title = "服务器与账号切换",
                subtitle = "${activeSrv?.displayName ?: active.key.serverId} · ${activeSrv?.baseUrl ?: ""}",
                onClick = { vm.go(AppScreen.AccountSwitch) },
            )
            WeChatMenuRow(
                iconText = "模",
                iconBg = ImColors.WarnAmber,
                title = "运行模式 / 手机服务器",
                subtitle = state.runModePlan.mode.label +
                    if (state.localServerRunning) " · 运行中" else "",
                onClick = {
                    if (state.runModePlan.startsLocalServer || state.localServerRunning) {
                        vm.go(AppScreen.ServerHost)
                    } else {
                        vm.go(AppScreen.ModeSelection)
                    }
                },
            )
            WeChatMenuRow(
                iconText = "色",
                iconBg = Color(0xFF00A870),
                title = "主题外观",
                showDivider = false,
                onClick = { vm.go(AppScreen.Theme) },
            )
        }

        Spacer(Modifier.height(10.dp))

        WeChatSectionCard {
            WeChatMenuRow(
                iconText = "销",
                iconBg = ImColors.DangerRed,
                title = "注销账号",
                showDivider = false,
                onClick = { vm.go(AppScreen.AccountDeletion) },
            )
        }

        Spacer(Modifier.height(12.dp))

        Surface(
            color = ImColors.cardBg(),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { vm.signOut() },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 15.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "退出登录",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = ImColors.DangerRed,
                )
            }
        }
        Spacer(Modifier.height(36.dp))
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(bottom = 4.dp),
        ) {
            WeChatAvatar(
                seed = value.accountId,
                label = value.displayName,
                avatarMediaId = value.avatarMediaId,
                size = 56.dp,
                cornerRadius = 8.dp,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = friendlyAccountTitle(value.displayName, value.accountId),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "星语号：${formatAccountNo(value.accountNo, value.accountId)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = ImColors.textSecondary(),
                )
            }
        }
        LabeledValue("显示名", value.displayName)
        LabeledValue("星语号", formatAccountNo(value.accountNo, value.accountId))
        if (!value.username.isNullOrBlank()) {
            LabeledValue("用户名", value.username!!)
        }
        LabeledValue("个性签名", value.signature ?: "—")
        LabeledValue("简介", value.bio ?: "—")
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
    val bridge = LocalImBridge.current
    val scope = rememberCoroutineScope()
    val selfId = state.activeAccount?.key?.accountId
    var recipient by rememberSaveable { mutableStateOf("") }
    var message by rememberSaveable { mutableStateOf("") }
    var requestId by rememberSaveable { mutableStateOf("") }
    var pendingRequests by remember {
        mutableStateOf<List<openchat.contracts.model.RelationRequestView>>(emptyList())
    }
    var requestsLoaded by remember { mutableStateOf(false) }
    val busy = state.relationAction is UiState.Loading

    LaunchedEffect(selfId, state.relationAction) {
        if (bridge != null && selfId != null) {
            pendingRequests = bridge.loadRelationRequests()
            requestsLoaded = true
        }
    }

    PageColumn(title = "新的朋友与好友管理") {
        if (requestsLoaded && pendingRequests.isNotEmpty()) {
            Text("待处理申请（${pendingRequests.size}）", style = MaterialTheme.typography.titleSmall)
            pendingRequests.forEach { req ->
                val incoming = req.recipientAccountId == selfId
                val peerName = if (incoming) {
                    friendlyAccountTitle(req.requesterDisplayName, req.requesterAccountId)
                } else {
                    friendlyAccountTitle(req.recipientDisplayName, req.recipientAccountId)
                }
                val peerNo = if (incoming) {
                    formatAccountNo(req.requesterAccountNo, req.requesterAccountId)
                } else {
                    formatAccountNo(req.recipientAccountNo, req.recipientAccountId)
                }
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        WeChatAvatar(
                            seed = if (incoming) req.requesterAccountId else req.recipientAccountId,
                            label = peerName,
                            size = 42.dp,
                            cornerRadius = 6.dp,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(peerName, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "星语号：$peerNo",
                                style = MaterialTheme.typography.bodySmall,
                                color = ImColors.textSecondary(),
                            )
                            if (!req.message.isNullOrBlank()) {
                                Text(
                                    "附言：${req.message}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ImColors.textSecondary(),
                                )
                            }
                        }
                        if (incoming && req.status == openchat.contracts.model.RelationRequestStatus.PENDING) {
                            Button(
                                onClick = {
                                    vm.acceptRelationRequest(req.requestId)
                                    scope.launch {
                                        if (bridge != null) {
                                            pendingRequests = bridge.loadRelationRequests()
                                        }
                                    }
                                },
                                enabled = !busy,
                                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                            ) { Text("同意") }
                        } else {
                            Text(
                                text = when (req.status) {
                                    openchat.contracts.model.RelationRequestStatus.PENDING -> "已发送"
                                    openchat.contracts.model.RelationRequestStatus.ACCEPTED -> "已同意"
                                    openchat.contracts.model.RelationRequestStatus.REJECTED -> "已拒绝"
                                    openchat.contracts.model.RelationRequestStatus.CANCELLED -> "已取消"
                                    openchat.contracts.model.RelationRequestStatus.EXPIRED -> "已过期"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = ImColors.textSecondary(),
                            )
                        }
                    }
                }
            }
            HorizontalDivider()
        }

        Text("添加好友", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = recipient,
            onValueChange = { recipient = it },
            label = { Text("对方星语号 / 账号 ID") },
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
            colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
        ) { Text("发送申请") }

        HorizontalDivider()
        Text("我的好友", style = MaterialTheme.typography.titleSmall)
        val relations = state.relations
        if (relations == null) {
            Text("正在进入…")
        } else {
            PageStateHost(state = relations, emptyText = "还没有好友关系", onRetry = { vm.loadRelations() }) { items ->
                items.forEach { RelationRow(it) }
            }
        }

        HorizontalDivider()
        Text("按申请 ID 手动接受", style = MaterialTheme.typography.titleSmall)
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
    val name = friendlyAccountTitle(relation.otherDisplayName, relation.otherAccountId)
    val shortNo = formatAccountNo(relation.otherAccountNo, relation.otherAccountId)
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            WeChatAvatar(
                seed = relation.otherAccountId,
                label = name,
                avatarMediaId = relation.otherAvatarMediaId,
                online = relation.otherOnline,
                size = 40.dp,
                cornerRadius = 6.dp,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, style = MaterialTheme.typography.titleSmall)
                Text(
                    "星语号：$shortNo · ${if (relation.otherOnline == true) "在线" else "离线"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = ImColors.textSecondary(),
                )
            }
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
                ConversationRow(
                    summary = summary,
                    peer = resolvePeer(state, summary),
                ) { vm.openChat(summary) }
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
private fun ConversationRow(
    summary: openchat.contracts.model.ConversationSummary,
    peer: ResolvedPeer? = null,
    showDivider: Boolean = true,
    onClick: () -> Unit,
) {
    val rawName = summary.counterpartAccountId.ifBlank { summary.conversationId }
    val displayName = peer?.title ?: friendlyAccountTitle(rawName, rawName)
    val badge = unreadBadge(summary.unreadCount)
    val timeText = summary.lastMessageAt?.takeIf { it.isNotBlank() }?.let { formatRelativeTime(it) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ImColors.cardBg())
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            WeChatAvatar(
                seed = summary.counterpartAccountId.ifBlank { summary.conversationId },
                label = displayName,
                size = 48.dp,
                badgeCount = badge,
                avatarMediaId = peer?.avatarMediaId,
                online = peer?.online,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = displayName,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = ImColors.textPrimary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (timeText != null) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = timeText,
                            fontSize = 11.sp,
                            color = ImColors.textSecondary(),
                        )
                    }
                }
                Text(
                    text = summary.lastMessageContent?.takeIf { it.isNotBlank() } ?: "（暂无消息）",
                    fontSize = 13.sp,
                    color = ImColors.textSecondary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 76.dp),
                thickness = 0.5.dp,
                color = ImColors.divider(),
            )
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
    var showTools by rememberSaveable { mutableStateOf(false) }
    val peer = conversation?.let { resolvePeer(state, it) }
    val friendlyTitle = peer?.title ?: "聊天"
    val selfProfile = state.activeAccount?.let { resolveSelf(state, it) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ImColors.pageBg()),
    ) {
        WeChatTopBar(
            title = friendlyTitle,
            subtitle = peer?.subtitle,
            onBack = { vm.back() },
            actions = {
                TextButton(onClick = { vm.loadMessages() }) {
                    Text("刷新", color = ImColors.textSecondary(), fontSize = 13.sp)
                }
            },
        )
        if (conversation == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("未选择会话", color = ImColors.textSecondary())
            }
            return
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.messageHasMore) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton(
                        onClick = { vm.loadMessages(loadMore = true) },
                        enabled = !state.messagesLoadingMore,
                    ) {
                        Text(
                            if (state.messagesLoadingMore) "加载中…" else "加载更早消息",
                            color = ImColors.QqBlue,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
            val messages = state.messages
            if (messages == null) {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text("正在进入…", color = ImColors.textSecondary())
                }
            } else {
                when (messages) {
                    is openchat.client.android.core.UiState.Content,
                    is openchat.client.android.core.UiState.Empty,
                    -> {
                        val lines = chatLines(state)
                        if (lines.isEmpty()) {
                            Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                Text("还没有消息，发送第一条吧", color = ImColors.textSecondary(), fontSize = 14.sp)
                            }
                        } else {
                            lines.forEach { line ->
                                ChatRow(
                                    line = line,
                                    peerTitle = friendlyTitle,
                                    peerAvatarMediaId = peer?.avatarMediaId,
                                    selfTitle = selfProfile?.displayName ?: "我",
                                    selfAvatarMediaId = selfProfile?.avatarMediaId,
                                    onRetry = { vm.retryMessage(line.messageId) },
                                    state = state,
                                    onToggleVoice = { mediaId -> vm.toggleVoicePlayback(mediaId) },
                                    onRefresh = { vm.loadMessages() },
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
            }
        }

        // WeChat-style bottom composer bar
        Surface(
            color = ImColors.bottomBarBg(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .navigationBarsPadding(),
            ) {
                HorizontalDivider(thickness = 0.5.dp, color = ImColors.divider())
                state.chatAction?.let {
                    Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) { MessageBanner(it) }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    OutlinedButton(
                        onClick = { showTools = !showTools },
                        shape = RoundedCornerShape(8.dp),
                    ) { Text(if (showTools) "×" else "+", fontSize = 16.sp) }
                    OutlinedTextField(
                        value = state.chatDraft,
                        onValueChange = { vm.editChatDraft(it) },
                        placeholder = { Text("发消息…", fontSize = 14.sp) },
                        shape = RoundedCornerShape(10.dp),
                        maxLines = 4,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { vm.sendMessage() },
                        enabled = !state.sending && state.chatDraft.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                        shape = RoundedCornerShape(8.dp),
                    ) { Text(if (state.sending) "…" else "发送", color = Color.White) }
                }
                if (showTools || state.pickedImages.isNotEmpty() || state.voice !is VoiceRecordingState.Idle) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ImageOutbox(vm, state, onPick = requestPick)
                        VoiceBar(vm, state, onRecord = requestVoice)
                    }
                }
            }
        }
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
    peerTitle: String,
    peerAvatarMediaId: String? = null,
    selfTitle: String,
    selfAvatarMediaId: String? = null,
    onRetry: () -> Unit,
    state: AppState,
    onToggleVoice: (String) -> Unit,
    onRefresh: (() -> Unit)? = null,
) {
    val bridge = LocalImBridge.current
    val scope = rememberCoroutineScope()
    var showMsgActions by remember(line.messageId) { mutableStateOf(false) }
    val bubbleBg = if (line.mine) ImColors.selfBubble() else ImColors.peerBubble()
    val bubbleText = if (line.mine) ImColors.selfBubbleText() else ImColors.textPrimary()
    val bubbleShape = if (line.mine) {
        RoundedCornerShape(topStart = 12.dp, topEnd = 4.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
    } else {
        RoundedCornerShape(topStart = 4.dp, topEnd = 12.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (line.mine) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (!line.mine) {
            WeChatAvatar(
                seed = peerTitle,
                label = peerTitle,
                size = 38.dp,
                cornerRadius = 6.dp,
                avatarMediaId = peerAvatarMediaId,
            )
            Spacer(Modifier.width(8.dp))
        }
        Column(
            horizontalAlignment = if (line.mine) Alignment.End else Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier.widthIn(max = 270.dp),
        ) {
            Surface(
                color = bubbleBg,
                shape = bubbleShape,
                modifier = Modifier.clickable(enabled = !line.recalled) {
                    showMsgActions = !showMsgActions
                },
            ) {
                Column(
                    Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    line.quoteSummary?.let {
                        Surface(
                            color = Color.Black.copy(alpha = 0.06f),
                            shape = RoundedCornerShape(6.dp),
                        ) {
                            Text(
                                "引用：$it",
                                fontSize = 12.sp,
                                color = ImColors.textSecondary(),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                    val mediaId = line.mediaId
                    if (line.mediaKind == "image" && mediaId != null && !line.recalled) {
                        RemoteMediaThumbnail(
                            mediaId = mediaId,
                            modifier = Modifier.width(180.dp).height(140.dp),
                        )
                    } else {
                        Text(line.content, fontSize = 15.sp, color = bubbleText)
                    }
                    if (line.mediaKind == "voice" && mediaId != null && !line.recalled) {
                        VoicePlaybackRow(mediaId, state, onToggleVoice)
                    }
                }
            }
            if (showMsgActions && !line.recalled && bridge != null) {
                Surface(
                    color = Color(0xFF4C4C4C),
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (line.mine) {
                            Text(
                                "撤回",
                                color = Color.White,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable {
                                    showMsgActions = false
                                    scope.launch {
                                        bridge.recallMessage(line.messageId)
                                        onRefresh?.invoke()
                                    }
                                },
                            )
                        }
                        Text(
                            "删除",
                            color = Color(0xFFFFB4B4),
                            fontSize = 11.sp,
                            modifier = Modifier.clickable {
                                showMsgActions = false
                                scope.launch {
                                    bridge.deleteMessageForSelf(line.messageId)
                                    onRefresh?.invoke()
                                }
                            },
                        )
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    line.sourceLabel,
                    fontSize = 10.sp,
                    color = ImColors.textSecondary(),
                )
                line.deliveryLabel?.let {
                    Text(
                        it,
                        fontSize = 10.sp,
                        color = if (it == deliveryLabel(OutgoingDelivery.FAILED)) ImColors.DangerRed else ImColors.textSecondary(),
                    )
                }
                if (line.deliveryLabel == deliveryLabel(OutgoingDelivery.FAILED)) {
                    Text(
                        "重试",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ImColors.DangerRed,
                        modifier = Modifier.clickable(onClick = onRetry),
                    )
                }
            }
        }
        if (line.mine) {
            Spacer(Modifier.width(8.dp))
            WeChatAvatar(
                seed = selfTitle,
                label = selfTitle,
                size = 38.dp,
                cornerRadius = 6.dp,
                avatarMediaId = selfAvatarMediaId,
            )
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
    authorAvatarMediaId: String? = null,
    onOpen: () -> Unit,
    onOpenSpace: (() -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
) {
    val bridge = LocalImBridge.current
    val scope = rememberCoroutineScope()
    var showMenu by remember(moment.momentId) { mutableStateOf(false) }
    var showCommentInput by remember(moment.momentId) { mutableStateOf(false) }
    var commentDraft by remember(moment.momentId) { mutableStateOf("") }
    var busy by remember(moment.momentId) { mutableStateOf(false) }
    var feedback by remember(moment.momentId) { mutableStateOf<String?>(null) }

    val authorName = if (MomentFeed.isAuthor(moment, selfAccountId)) {
        moment.authorDisplayName?.takeIf { it.isNotBlank() && !isRawUuid(it) } ?: "我"
    } else {
        friendlyAccountTitle(moment.authorDisplayName, moment.authorAccountId)
    }
    val likedByMe = moment.likedByMe == true || moment.likes.any { it.accountId == selfAccountId }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ImColors.momentsBg()),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                modifier = if (onOpenSpace != null) Modifier.clickable(onClick = onOpenSpace) else Modifier,
            ) {
                WeChatAvatar(
                    seed = moment.authorAccountId,
                    label = authorName,
                    avatarMediaId = authorAvatarMediaId,
                    size = 42.dp,
                    cornerRadius = 6.dp,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // WeChat blue author name
                Text(
                    text = authorName,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ImColors.weChatLinkBlue(),
                    modifier = if (onOpenSpace != null) Modifier.clickable(onClick = onOpenSpace) else Modifier,
                )

                // Post body
                if (moment.content.isNotBlank()) {
                    Text(
                        text = moment.content,
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        color = ImColors.textPrimary(),
                    )
                }

                // Real photos (single large photo or 3-column WeChat photo grid)
                if (moment.media.isNotEmpty()) {
                    if (moment.media.size == 1) {
                        RemoteMediaThumbnail(
                            mediaId = moment.media.first().mediaId,
                            modifier = Modifier
                                .width(200.dp)
                                .height(160.dp)
                                .clickable(onClick = onOpen),
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            moment.media.chunked(3).forEach { rowMedia ->
                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    rowMedia.forEach { item ->
                                        RemoteMediaThumbnail(
                                            mediaId = item.mediaId,
                                            modifier = Modifier
                                                .size(86.dp)
                                                .clickable(onClick = onOpen),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Bottom meta row: relative time on left + classic WeChat "··" pill on right
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val sourceTag = if (moment.source?.name?.equals("AGENT", ignoreCase = true) == true) " · AI Agent" else ""
                    Text(
                        text = formatRelativeTime(moment.createdAt) + sourceTag,
                        fontSize = 12.sp,
                        color = ImColors.textSecondary(),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (showMenu) {
                            Surface(
                                color = Color(0xFF4C4C4C),
                                shape = RoundedCornerShape(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (likedByMe) "取消赞" else "♡ 赞",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        modifier = Modifier.clickable(enabled = !busy) {
                                            showMenu = false
                                            if (bridge != null) {
                                                busy = true
                                                scope.launch {
                                                    feedback = bridge.toggleLike(moment.momentId, likedByMe)
                                                    busy = false
                                                    onRefresh?.invoke()
                                                }
                                            }
                                        },
                                    )
                                    Text(
                                        text = "评论",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        modifier = Modifier.clickable {
                                            showMenu = false
                                            showCommentInput = !showCommentInput
                                        },
                                    )
                                    Text(
                                        text = "详情",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        modifier = Modifier.clickable {
                                            showMenu = false
                                            onOpen()
                                        },
                                    )
                                }
                            }
                        }
                        Surface(
                            color = ImColors.momentsCommentBg(),
                            shape = RoundedCornerShape(4.dp),
                            modifier = Modifier
                                .width(32.dp)
                                .height(20.dp)
                                .clickable { showMenu = !showMenu },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "••",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = ImColors.weChatLinkBlue(),
                                )
                            }
                        }
                    }
                }

                feedback?.let {
                    Text(it, fontSize = 11.sp, color = ImColors.DangerRed)
                }

                // Inline comment composer
                if (showCommentInput) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = commentDraft,
                            onValueChange = { commentDraft = it },
                            placeholder = { Text("评论…", fontSize = 13.sp) },
                            singleLine = true,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = {
                                if (bridge != null && commentDraft.isNotBlank()) {
                                    busy = true
                                    scope.launch {
                                        val err = bridge.postComment(moment.momentId, commentDraft)
                                        busy = false
                                        if (err == null) {
                                            commentDraft = ""
                                            showCommentInput = false
                                            feedback = null
                                            onRefresh?.invoke()
                                        } else {
                                            feedback = err
                                        }
                                    }
                                }
                            },
                            enabled = !busy && commentDraft.isNotBlank(),
                            colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                            shape = RoundedCornerShape(8.dp),
                        ) { Text("发送", color = Color.White, fontSize = 12.sp) }
                    }
                }

                // WeChat-style gray likes & comments block
                val hasLikes = moment.likes.isNotEmpty() || (moment.likeCount ?: 0L) > 0L
                val hasComments = moment.comments.isNotEmpty()
                if (hasLikes || hasComments) {
                    Surface(
                        color = ImColors.momentsCommentBg(),
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (hasLikes) {
                                val likerText = if (moment.likes.isNotEmpty()) {
                                    moment.likes.joinToString("，") {
                                        friendlyAccountTitle(it.displayName, it.accountId)
                                    }
                                } else {
                                    "${moment.likeCount} 人觉得很赞"
                                }
                                Text(
                                    text = "♡ $likerText",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ImColors.weChatLinkBlue(),
                                )
                            }
                            if (hasLikes && hasComments) {
                                HorizontalDivider(thickness = 0.5.dp, color = ImColors.divider())
                            }
                            moment.comments.forEach { cmt ->
                                val cmtAuthor = friendlyAccountTitle(cmt.authorDisplayName, cmt.authorAccountId)
                                Row(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        text = "$cmtAuthor：",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = ImColors.weChatLinkBlue(),
                                    )
                                    Text(
                                        text = cmt.content,
                                        fontSize = 13.sp,
                                        color = ImColors.textPrimary(),
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = ImColors.divider())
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
            .background(ImColors.pageBg()),
    ) {
        WeChatTopBar(title = title)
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

@Composable
private fun MenuButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(label, color = Color.White) }
}

@Composable
private fun LabeledValue(label: String, value: String) {
    Surface(
        color = ImColors.cardBg(),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, fontSize = 12.sp, color = ImColors.textSecondary())
            Text(value, fontSize = 15.sp, color = ImColors.textPrimary())
        }
    }
}

/** Inline banner for an action result; keeps the page itself interactive. */
@Composable
private fun MessageBanner(state: UiState<*>?) {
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
            "${state.message}${state.code?.let { "（$it）" } ?: ""}",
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
