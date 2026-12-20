package openchat.client.android.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.ButtonDefaults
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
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
        LocalFullMediaLoader provides bridge::loadFullMediaBitmap,
    ) {
        when (state.screen) {
            AppScreen.ModeSelection -> ModeSelectionScreen(vm, state)
            AppScreen.ServerHost -> ServerHostScreen(vm, state)
            AppScreen.ServerSelection -> ServerSelectionScreen(vm, state)
            AppScreen.Auth -> AuthScreen(vm, state)
            AppScreen.Home -> HomeScreen(vm, state)
            AppScreen.Profile -> ProfileScreen(vm, state)
            AppScreen.ProfileEdit -> ProfileEditScreen(vm, state)
            AppScreen.AgentCredential -> AgentCredentialScreen(state, onBack = { vm.back() })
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
            AppScreen.Theme -> ThemeScreen(container.themePreferences, onBack = { vm.back() })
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

    PageColumn(
        title = "星语 · 选择服务器",
        onBack = if (state.activeAccount != null) {
            { vm.back() }
        } else {
            null
        },
    ) {
        WeChatCard {
            val runningText = if (state.localServerRunning) "（手机服务器运行中）" else ""
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "当前运行模式：${state.runModePlan.mode.label}$runningText",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ImColors.textPrimary(),
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    color = if (state.localServerRunning) ImColors.accentSoft() else ImColors.momentsCommentBg(),
                    shape = RoundedCornerShape(999.dp),
                ) {
                    Text(
                        if (state.localServerRunning) "运行中" else "就绪",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (state.localServerRunning) ImColors.WeChatGreen else ImColors.textSecondary(),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { vm.go(AppScreen.ModeSelection) },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                ) { Text("切换模式") }
                if (state.runModePlan.startsLocalServer || state.localServerRunning) {
                    OutlinedButton(
                        onClick = { vm.go(AppScreen.ServerHost) },
                        shape = RoundedCornerShape(10.dp),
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
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("一键填入本机服务器 ($loopbackUrl)") }
            }
        }
        WeChatSectionLabel("添加新服务器")
        WeChatCard {
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                label = { Text("服务器地址") },
                placeholder = { Text("https://example.com") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text("备注名（可留空）") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { vm.addServer(baseUrl.trim(), displayName.trim()) },
                enabled = !busy && baseUrl.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (busy) "连接中…" else "连接并添加", color = Color.White) }
        }

        MessageBanner(state.serverAction)

        WeChatSectionLabel("已添加的服务器")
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

    PageColumn(title = if (registerMode) "注册账号" else "登录星语", onBack = { vm.back() }) {
        Surface(
            color = ImColors.cardBg(),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(0.5.dp, ImColors.cardBorder()),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OpenchatBrandLogo(size = 46.dp)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (registerMode) "创建星语账号" else "欢迎回到星语",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = ImColors.textPrimary(),
                    )
                    Text(
                        "端到端即时通讯与桌面/手机协同客户端",
                        fontSize = 12.sp,
                        color = ImColors.textSecondary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        val server = state.selectedServer
            ?: state.servers.let { if (it is UiState.Content) it.value.lastOrNull() else null }
        if (server != null) {
            WeChatCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    WeChatAvatar(seed = server.serverId, label = server.displayName, size = 40.dp, cornerRadius = 10.dp)
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            server.displayName,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ImColors.textPrimary(),
                        )
                        Text(
                            server.baseUrl,
                            fontSize = 12.sp,
                            color = ImColors.textSecondary(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Surface(color = ImColors.accentSoft(), shape = RoundedCornerShape(999.dp)) {
                        Text(
                            "当前服务器",
                            fontSize = 11.sp,
                            color = ImColors.WeChatGreen,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }
        }
        WeChatCard {
            Surface(
                color = ImColors.momentsCommentBg(),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth().padding(4.dp),
                ) {
                    Button(
                        onClick = { registerMode = false },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (!registerMode) ImColors.WeChatGreen else Color.Transparent,
                        ),
                        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(vertical = 8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            "登录",
                            color = if (!registerMode) Color.White else ImColors.textSecondary(),
                            fontWeight = if (!registerMode) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                    Button(
                        onClick = { registerMode = true },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (registerMode) ImColors.WeChatGreen else Color.Transparent,
                        ),
                        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(vertical = 8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            "注册",
                            color = if (registerMode) Color.White else ImColors.textSecondary(),
                            fontWeight = if (registerMode) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
            }
            if (registerMode) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("昵称 / 显示名") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("用户名") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("口令") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                shape = RoundedCornerShape(10.dp),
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
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().height(46.dp),
            ) {
                Text(
                    if (busy) "请稍候…" else if (registerMode) "注册并登录" else "登录",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        MessageBanner(state.auth)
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

internal data class ResolvedAccount(
    val displayName: String,
    val accountNo: String,
    val avatarMediaId: String?,
)

internal fun resolveAccount(
    state: AppState,
    accountId: String,
    explicitDisplayName: String? = null,
): ResolvedAccount {
    val cleanId = accountId.trim()
    val active = state.activeAccount
    if (active != null && active.key.accountId == cleanId) {
        val self = resolveSelf(state, active)
        return ResolvedAccount(
            displayName = self.displayName,
            accountNo = self.accountNo,
            avatarMediaId = self.avatarMediaId,
        )
    }
    val rel = (state.relations as? UiState.Content)?.value.orEmpty()
        .firstOrNull { it.otherAccountId == cleanId }
    if (rel != null) {
        return ResolvedAccount(
            displayName = friendlyAccountTitle(rel.otherDisplayName ?: explicitDisplayName, cleanId),
            accountNo = formatAccountNo(rel.otherAccountNo, cleanId),
            avatarMediaId = rel.otherAvatarMediaId,
        )
    }
    val localAccount = state.accounts.firstOrNull { it.key.accountId == cleanId }
    if (localAccount != null) {
        return ResolvedAccount(
            displayName = friendlyAccountTitle(localAccount.displayName.ifBlank { explicitDisplayName }, cleanId),
            accountNo = shortAccountId(cleanId),
            avatarMediaId = null,
        )
    }
    val momentAuthor = (state.moments as? UiState.Content)?.value.orEmpty()
        .firstOrNull { it.authorAccountId == cleanId }
    if (momentAuthor != null) {
        return ResolvedAccount(
            displayName = friendlyAccountTitle(momentAuthor.authorDisplayName ?: explicitDisplayName, cleanId),
            accountNo = shortAccountId(cleanId),
            avatarMediaId = null,
        )
    }
    return ResolvedAccount(
        displayName = friendlyAccountTitle(explicitDisplayName, cleanId),
        accountNo = shortAccountId(cleanId),
        avatarMediaId = null,
    )
}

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
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(0.5.dp, ImColors.cardBorder()),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OpenchatBrandLogo(size = 64.dp)
                    Text("欢迎使用星语", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = ImColors.textPrimary())
                    Text("请先选择服务器并登录账号", fontSize = 13.sp, color = ImColors.textSecondary())
                    Button(
                        onClick = { vm.go(AppScreen.Auth) },
                        colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    ) { Text("去登录", color = Color.White, fontWeight = FontWeight.SemiBold) }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeMessagesTab(vm: AppViewModel, state: AppState) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var refreshing by remember { mutableStateOf(false) }
    val actionMsg = state.actionMessage
    val isRestoreNotice = (actionMsg as? UiState.Content)?.value?.toString()?.contains("已恢复上次登录") == true
    var showRestoreNotice by remember(actionMsg) { mutableStateOf(true) }
    LaunchedEffect(actionMsg, isRestoreNotice) {
        if (isRestoreNotice) {
            delay(2500L)
            showRestoreNotice = false
        }
    }
    LaunchedEffect(state.conversations) {
        if (refreshing && state.conversations !is UiState.Loading) {
            refreshing = false
        }
    }

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = {
            refreshing = true
            vm.loadConversations()
        },
        modifier = Modifier.fillMaxSize(),
    ) {
        val list = state.conversations
        val q = searchQuery.trim()
        val contentItems = (list as? UiState.Content)?.value
        val filtered = remember(contentItems, q, state.relations, state.groups) {
            contentItems?.map { it to resolvePeer(state, it) }?.let { pairs ->
                if (q.isEmpty()) pairs else pairs.filter { (summary, peer) ->
                    peer.title.contains(q, ignoreCase = true) ||
                        (peer.subtitle?.contains(q, ignoreCase = true) == true) ||
                        (summary.lastMessageContent?.contains(q, ignoreCase = true) == true)
                }
            }
        }

        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item(key = "msg_search_bar") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ImColors.topBarBg())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    WeChatSearchBar(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        placeholder = "搜索联系人、群聊或聊天记录",
                    )
                }
            }
            item(key = "msg_action_banner") {
                AnimatedVisibility(
                    visible = actionMsg != null && (!isRestoreNotice || showRestoreNotice),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    if (actionMsg != null) {
                        Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { MessageBanner(actionMsg) }
                    }
                }
            }
            if (list == null) {
                item(key = "msg_syncing") {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text("正在同步消息…", color = ImColors.textSecondary(), fontSize = 14.sp)
                    }
                }
            } else if (filtered != null) {
                if (filtered.isEmpty()) {
                    item(key = "msg_filtered_empty") {
                        Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                            Text(
                                if (q.isEmpty()) "暂无聊天消息，去通讯录找好友聊一句吧" else "未找到与「$q」匹配的会话",
                                color = ImColors.textSecondary(),
                                fontSize = 14.sp,
                            )
                        }
                    }
                } else {
                    itemsIndexed(filtered, key = { _, pair -> pair.first.conversationId }) { idx, (summary, peer) ->
                        Surface(
                            color = ImColors.cardBg(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            ConversationRow(
                                summary = summary,
                                peer = peer,
                                showDivider = idx < filtered.lastIndex,
                                onClick = { vm.openChat(summary) },
                            )
                        }
                    }
                }
                if (state.conversationHasMore && q.isEmpty()) {
                    item(key = "msg_load_more") {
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
            } else {
                item(key = "msg_state_host") {
                    PageStateHost(
                        state = list,
                        emptyText = "暂无聊天消息，去通讯录找好友聊一句吧",
                        onRetry = { vm.loadConversations() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {}
                }
            }
            item(key = "msg_bottom_pad") { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun HomeContactsTab(vm: AppViewModel, state: AppState) {
    val bridge = LocalImBridge.current
    val scope = rememberCoroutineScope()
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var expandedAccountId by rememberSaveable { mutableStateOf<String?>(null) }
    var quickStatus by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(ImColors.topBarBg())
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            WeChatSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "搜索好友昵称、星语号或签名",
            )
        }
        WeChatSectionCard {
            WeChatMenuRow(
                iconText = "+",
                iconBg = ImColors.WarnAmber,
                title = "新的朋友",
                subtitle = "发起或处理好友申请",
                showDivider = true,
                iconKind = ImMenuIconKind.ADD_FRIEND,
                onClick = { vm.go(AppScreen.RelationRequests) },
            )
            WeChatMenuRow(
                iconText = "群",
                iconBg = ImColors.WeChatGreen,
                title = "群聊",
                subtitle = "查看与管理混合群聊",
                showDivider = false,
                iconKind = ImMenuIconKind.GROUP,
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
            val q = searchQuery.trim()
            val filtered = if (q.isEmpty()) {
                items
            } else {
                items.filter { rel ->
                    val name = friendlyAccountTitle(rel.otherDisplayName, rel.otherAccountId)
                    val no = formatAccountNo(rel.otherAccountNo, rel.otherAccountId)
                    name.contains(q, ignoreCase = true) ||
                        no.contains(q, ignoreCase = true) ||
                        (rel.otherSignature?.contains(q, ignoreCase = true) == true)
                }
            }
            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                    Text("未找到与「$q」匹配的好友", color = ImColors.textSecondary(), fontSize = 14.sp)
                }
            } else {
                WeChatSectionCard {
                    filtered.forEachIndexed { idx, relation ->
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
                                Surface(
                                    color = if (relation.otherOnline == true) ImColors.accentSoft() else ImColors.momentsCommentBg(),
                                    shape = RoundedCornerShape(999.dp),
                                ) {
                                    Text(
                                        if (relation.otherOnline == true) "在线" else "好友",
                                        fontSize = 11.sp,
                                        fontWeight = if (relation.otherOnline == true) FontWeight.Medium else FontWeight.Normal,
                                        color = if (relation.otherOnline == true) ImColors.WeChatGreen else ImColors.textSecondary(),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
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
                            if (idx < filtered.lastIndex) {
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
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeMomentsTab(vm: AppViewModel, state: AppState, active: AccountSummary) {
    val self = active.key.accountId
    val selfProfile = resolveSelf(state, active)
    val relationsMap = (state.relations as? UiState.Content)?.value
        ?.associateBy { it.otherAccountId }.orEmpty()
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(state.moments) {
        if (refreshing && state.moments !is UiState.Loading) {
            refreshing = false
        }
    }

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = {
            refreshing = true
            vm.loadMoments()
        },
        modifier = Modifier
            .fillMaxSize()
            .background(ImColors.momentsBg()),
    ) {
        val momentsState = state.moments ?: UiState.Loading
        val momentItems = (momentsState as? UiState.Content)?.value
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item(key = "moments_cover") {
                WeChatMomentsCover(
                    displayName = selfProfile.displayName,
                    accountId = self,
                    avatarMediaId = selfProfile.avatarMediaId,
                    coverMediaId = selfProfile.coverMediaId,
                    signature = selfProfile.signature,
                    onRefresh = { vm.loadMoments() },
                    onCompose = { vm.openMomentComposer() },
                )
            }
            state.momentAction?.let { act ->
                item(key = "moments_action_banner") {
                    Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) { MessageBanner(act) }
                }
            }
            if (momentItems != null) {
                if (momentItems.isEmpty()) {
                    item(key = "moments_empty") {
                        Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                            Text("还没有动态，点右上角相机分享一条吧", color = ImColors.textSecondary(), fontSize = 14.sp)
                        }
                    }
                } else {
                    items(momentItems, key = { it.momentId }) { moment ->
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
                }
                if (state.momentHasMore) {
                    item(key = "moments_load_more") {
                        Box(Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center) {
                            TextButton(
                                onClick = { vm.loadMoments(loadMore = true) },
                                enabled = !state.momentsLoadingMore,
                            ) {
                                Text(if (state.momentsLoadingMore) "加载中…" else "加载更多动态", color = ImColors.weChatLinkBlue())
                            }
                        }
                    }
                }
            } else {
                item(key = "moments_state_host") {
                    PageStateHost(
                        state = momentsState,
                        modifier = Modifier.fillMaxWidth(),
                        emptyText = "还没有动态，点右上角相机分享一条吧",
                        onRetry = { vm.loadMoments() },
                    ) {}
                }
            }
            item(key = "moments_bottom_pad") { Spacer(Modifier.height(24.dp)) }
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
        Spacer(Modifier.height(10.dp))
        Surface(
            color = ImColors.cardBg(),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(0.5.dp, ImColors.cardBorder()),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable { vm.go(AppScreen.ProfileEdit) },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                WeChatAvatar(
                    seed = active.key.accountId,
                    label = selfProfile.displayName,
                    size = 62.dp,
                    cornerRadius = 12.dp,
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
                    Surface(
                        color = ImColors.momentsCommentBg(),
                        shape = RoundedCornerShape(999.dp),
                    ) {
                        Text(
                            "星语号：${selfProfile.accountNo}",
                            fontSize = 11.sp,
                            color = ImColors.textSecondary(),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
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
                Surface(
                    color = ImColors.momentsCommentBg(),
                    shape = RoundedCornerShape(999.dp),
                ) {
                    Text(
                        "编辑 ›",
                        fontSize = 12.sp,
                        color = ImColors.textSecondary(),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        WeChatSectionCard {
            WeChatMenuRow(
                iconText = "资",
                iconBg = ImColors.QqBlue,
                title = "我的资料",
                iconKind = ImMenuIconKind.PROFILE,
                onClick = { vm.go(AppScreen.Profile) },
            )
            WeChatMenuRow(
                iconText = "态",
                iconBg = ImColors.WeChatGreen,
                title = "在线状态",
                iconKind = ImMenuIconKind.STATUS,
                onClick = { vm.go(AppScreen.AccountStatus) },
            )
            WeChatMenuRow(
                iconText = "AI",
                iconBg = ImColors.PurpleAccent,
                title = "Agent 凭证",
                subtitle = "管理接入本账号的外部 Agent",
                showDivider = false,
                iconKind = ImMenuIconKind.AGENT,
                onClick = { vm.go(AppScreen.AgentCredential) },
            )
        }

        Spacer(Modifier.height(10.dp))

        WeChatSectionCard {
            WeChatMenuRow(
                iconText = "服",
                iconBg = ImColors.TealAccent,
                title = "服务器与账号切换",
                subtitle = activeSrv?.let { "${it.displayName} · ${it.baseUrl}" }
                    ?: shortAccountId(active.key.serverId),
                iconKind = ImMenuIconKind.SERVER,
                onClick = { vm.go(AppScreen.AccountSwitch) },
            )
            WeChatMenuRow(
                iconText = "模",
                iconBg = ImColors.WarnAmber,
                title = "运行模式 / 手机服务器",
                subtitle = state.runModePlan.mode.label +
                    if (state.localServerRunning) " · 运行中" else "",
                iconKind = ImMenuIconKind.PHONE_SERVER,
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
                iconKind = ImMenuIconKind.THEME,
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
                iconKind = ImMenuIconKind.DELETE,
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
private fun ThemeScreen(prefs: ThemePreferences, onBack: () -> Unit) {
    val selection by prefs.selection.collectAsStateWithLifecycle()
    val definition = LocalThemeDefinition.current
    PageColumn(title = "主题外观", onBack = onBack) {
        WeChatSectionLabel("主题模式")
        Surface(
            color = ImColors.cardBg(),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                ThemeMode.entries.forEachIndexed { idx, mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { prefs.chooseMode(mode) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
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
                            fontSize = 15.sp,
                            color = ImColors.textPrimary(),
                        )
                    }
                    if (idx < ThemeMode.entries.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 52.dp),
                            thickness = 0.5.dp,
                            color = ImColors.divider(),
                        )
                    }
                }
            }
        }
        WeChatSectionLabel("当前生效主题")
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
    PageColumn(title = "我的资料", onBack = { vm.back() }) {
        MessageBanner(state.actionMessage)
        val profile = state.profile
        if (profile == null) {
            Text("正在进入…", color = ImColors.textSecondary(), fontSize = 14.sp)
            return@PageColumn
        }
        PageStateHost(state = profile, emptyText = "暂无资料", onRetry = { vm.loadProfile() }) { value ->
            ProfileBody(value)
            Button(
                onClick = { vm.go(AppScreen.ProfileEdit) },
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("编辑资料", color = Color.White) }
        }
    }
}

@Composable
private fun ProfileBody(value: AccountProfileView) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        WeChatCard {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                WeChatAvatar(
                    seed = value.accountId,
                    label = value.displayName,
                    avatarMediaId = value.avatarMediaId,
                    size = 60.dp,
                    cornerRadius = 10.dp,
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = friendlyAccountTitle(value.displayName, value.accountId),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ImColors.textPrimary(),
                    )
                    Text(
                        text = "星语号：${formatAccountNo(value.accountNo, value.accountId)}",
                        fontSize = 13.sp,
                        color = ImColors.textSecondary(),
                    )
                }
            }
        }
        LabeledValue("显示名", friendlyAccountTitle(value.displayName, value.accountId))
        LabeledValue("星语号", formatAccountNo(value.accountNo, value.accountId))
        if (!value.username.isNullOrBlank()) {
            LabeledValue("用户名", value.username!!)
        }
        LabeledValue("个性签名", value.signature ?: "—")
        LabeledValue("简介", value.bio ?: "—")
        LabeledValue("资料版本", value.profileVersion.toString())
        LabeledValue("更新时间", formatRelativeTime(value.updatedAt))
    }
}

@Composable
private fun ProfileEditScreen(vm: AppViewModel, state: AppState) {
    val draft = state.profileDraft
    val context = LocalContext.current
    val bridge = LocalImBridge.current
    val scope = rememberCoroutineScope()
    val activeAccountId = state.activeAccount?.key?.accountId.orEmpty()
    var uploadingAvatar by remember { mutableStateOf(false) }
    var avatarFeedback by remember { mutableStateOf<String?>(null) }
    val avatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri == null || bridge == null) return@rememberLauncherForActivityResult
        when (val intake = AndroidImageIntake.prepare(context, uri)) {
            is AndroidImageIntake.Result.Rejected -> avatarFeedback = intake.message
            is AndroidImageIntake.Result.Picked -> {
                uploadingAvatar = true
                avatarFeedback = null
                scope.launch {
                    val (mediaId, err) = bridge.uploadPickedImage(intake.image)
                    uploadingAvatar = false
                    if (mediaId != null) {
                        vm.editDraft(vm.state.value.profileDraft.copy(avatarMediaId = mediaId))
                        avatarFeedback = "头像已上传，点击「保存」生效"
                    } else {
                        avatarFeedback = "头像上传失败：${err ?: "未知错误"}"
                    }
                }
            }
        }
    }

    PageColumn(title = "编辑资料", onBack = { vm.back() }) {
        if (state.draftRecovered) {
            Text("已恢复上次未提交的草稿", fontSize = 12.sp, color = ImColors.textSecondary())
        }
        WeChatCard {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                WeChatAvatar(
                    seed = activeAccountId.ifBlank { draft.displayName },
                    label = draft.displayName.ifBlank { "我" },
                    avatarMediaId = draft.avatarMediaId,
                    size = 56.dp,
                    cornerRadius = 10.dp,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = {
                            avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        enabled = !uploadingAvatar && !state.submitting,
                        shape = RoundedCornerShape(8.dp),
                    ) { Text(if (uploadingAvatar) "头像上传中…" else "从相册更换头像") }
                    avatarFeedback?.let {
                        Text(
                            it,
                            fontSize = 12.sp,
                            color = if (it.contains("失败")) ImColors.DangerRed else ImColors.WeChatGreen,
                        )
                    }
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = ImColors.divider())
            OutlinedTextField(
                value = draft.displayName,
                onValueChange = { vm.editDraft(draft.copy(displayName = it)) },
                label = { Text("显示名") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.signature,
                onValueChange = { vm.editDraft(draft.copy(signature = it)) },
                label = { Text("个性签名") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.bio,
                onValueChange = { vm.editDraft(draft.copy(bio = it)) },
                label = { Text("简介") },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { vm.submitProfile() },
                enabled = !state.submitting && !uploadingAvatar && draft.displayName.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.submitting) "提交中…" else "保存", color = Color.White) }
            OutlinedButton(
                onClick = { vm.discardDraft() },
                enabled = !state.submitting,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("放弃草稿并返回", color = ImColors.textSecondary()) }
        }
        MessageBanner(state.actionMessage)
    }
}

// ------------------------------------------------------------------ agent credential

@Composable
private fun AgentCredentialScreen(state: AppState, onBack: () -> Unit) {
    PageColumn(title = "Agent 凭证", onBack = onBack) {
        val credential = state.credential
        if (credential == null) {
            Text("正在进入…", color = ImColors.textSecondary(), fontSize = 14.sp)
            return@PageColumn
        }
        PageStateHost(state = credential, emptyText = "当前账号还没有 Agent 凭证") { value ->
            val agent = resolveAccount(state, value.agentAccountId)
            LabeledValue("凭证编号", shortAccountId(value.credentialId))
            LabeledValue("Agent 账号", "${agent.displayName}（${agent.accountNo}）")
            LabeledValue("签发时间", formatDateTime(value.issuedAt))
            LabeledValue("到期时间", formatDateTime(value.expiresAt))
            WeChatCard {
                Text(
                    "凭证明文只在签发时显示一次，本页只保留元数据，不会持久化令牌。",
                    fontSize = 12.sp,
                    color = ImColors.textSecondary(),
                )
            }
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
        if (state.relationAction is UiState.Content) {
            vm.loadRelations()
        }
    }

    PageColumn(title = "新的朋友与好友管理", onBack = { vm.back() }) {
        MessageBanner(state.relationAction)
        if (requestsLoaded && pendingRequests.isNotEmpty()) {
            WeChatSectionLabel("待处理申请（${pendingRequests.size}）")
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
                Surface(
                    color = ImColors.cardBg(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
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
                            Text(peerName, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = ImColors.textPrimary())
                            Text(
                                "星语号：$peerNo",
                                fontSize = 12.sp,
                                color = ImColors.textSecondary(),
                            )
                            if (!req.message.isNullOrBlank()) {
                                Text(
                                    "附言：${req.message}",
                                    fontSize = 12.sp,
                                    color = ImColors.textSecondary(),
                                )
                            }
                        }
                        if (incoming && req.status == openchat.contracts.model.RelationRequestStatus.PENDING) {
                            Button(
                                onClick = { vm.acceptRelationRequest(req.requestId) },
                                enabled = !busy,
                                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                                shape = RoundedCornerShape(8.dp),
                            ) { Text("同意", color = Color.White) }
                        } else {
                            Text(
                                text = when (req.status) {
                                    openchat.contracts.model.RelationRequestStatus.PENDING -> "已发送"
                                    openchat.contracts.model.RelationRequestStatus.ACCEPTED -> "已同意"
                                    openchat.contracts.model.RelationRequestStatus.REJECTED -> "已拒绝"
                                    openchat.contracts.model.RelationRequestStatus.CANCELLED -> "已取消"
                                    openchat.contracts.model.RelationRequestStatus.EXPIRED -> "已过期"
                                },
                                fontSize = 12.sp,
                                color = ImColors.textSecondary(),
                            )
                        }
                    }
                }
            }
        }

        WeChatSectionLabel("添加好友")
        WeChatCard {
            OutlinedTextField(
                value = recipient,
                onValueChange = { recipient = it },
                label = { Text("对方星语号 / 账号 ID") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = message,
                onValueChange = { message = it },
                label = { Text("附言（可留空）") },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { vm.sendRelationRequest(recipient.trim(), message.trim()) },
                enabled = !busy && recipient.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
            ) { Text("发送申请", color = Color.White) }
        }

        WeChatSectionLabel("我的好友")
        val relations = state.relations
        if (relations == null) {
            Text("正在进入…", color = ImColors.textSecondary(), fontSize = 14.sp)
        } else {
            PageStateHost(state = relations, emptyText = "还没有好友关系", onRetry = { vm.loadRelations() }) { items ->
                Surface(
                    color = ImColors.cardBg(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        items.forEachIndexed { idx, rel ->
                            RelationRow(rel, showDivider = idx < items.lastIndex)
                        }
                    }
                }
            }
        }

        WeChatSectionLabel("按申请 ID 手动接受")
        WeChatCard {
            OutlinedTextField(
                value = requestId,
                onValueChange = { requestId = it },
                label = { Text("申请 ID") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = { vm.acceptRelationRequest(requestId.trim()) },
                enabled = !busy && requestId.isNotBlank(),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("接受申请") }
        }
    }
}

@Composable
private fun RelationRow(relation: RelationView, showDivider: Boolean = false) {
    val name = friendlyAccountTitle(relation.otherDisplayName, relation.otherAccountId)
    val shortNo = formatAccountNo(relation.otherAccountNo, relation.otherAccountId)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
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
                Text(name, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = ImColors.textPrimary())
                Text(
                    "星语号：$shortNo · ${if (relation.otherOnline == true) "在线" else "离线"}",
                    fontSize = 12.sp,
                    color = ImColors.textSecondary(),
                )
            }
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 64.dp),
                thickness = 0.5.dp,
                color = ImColors.divider(),
            )
        }
    }
}

// ------------------------------------------------------------------ account switch

@Composable
private fun AccountSwitchScreen(vm: AppViewModel, state: AppState) {
    PageColumn(title = "服务器与账号切换", onBack = { vm.back() }) {
        MessageBanner(state.actionMessage)
        val activeSrv = currentActiveServer(state)
        WeChatSectionLabel("当前服务器")
        WeChatCard {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                WeChatAvatar(
                    seed = activeSrv?.serverId ?: "server",
                    label = activeSrv?.displayName ?: "服",
                    size = 42.dp,
                    cornerRadius = 8.dp,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        activeSrv?.displayName ?: "未选择服务器",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ImColors.textPrimary(),
                    )
                    if (activeSrv != null) {
                        Text(
                            activeSrv.baseUrl,
                            fontSize = 12.sp,
                            color = ImColors.textSecondary(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { vm.go(AppScreen.ServerSelection) },
                    colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                ) { Text("切换服务器", color = Color.White) }
                OutlinedButton(
                    onClick = { vm.go(AppScreen.ModeSelection) },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                ) { Text("运行模式") }
            }
            if (state.runModePlan.startsLocalServer || state.localServerRunning) {
                OutlinedButton(
                    onClick = { vm.go(AppScreen.ServerHost) },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("手机服务器管理") }
            }
        }
        WeChatSectionLabel("已登录账号")
        if (state.accounts.isEmpty()) {
            WeChatCard {
                Text("还没有登录过账号", fontSize = 14.sp, color = ImColors.textSecondary())
            }
        } else {
            Surface(
                color = ImColors.cardBg(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column {
                    state.accounts.forEachIndexed { idx, account ->
                        AccountRow(account, state, vm, showDivider = idx < state.accounts.lastIndex)
                    }
                }
            }
        }
        Button(
            onClick = { vm.go(AppScreen.Auth) },
            enabled = !state.submitting,
            colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("登录其他账号", color = Color.White) }
    }
}

@Composable
private fun AccountRow(
    account: AccountSummary,
    state: AppState,
    vm: AppViewModel,
    showDivider: Boolean = false,
) {
    val active = state.activeAccount?.key == account.key
    val servers = (state.servers as? UiState.Content)?.value.orEmpty()
    val serverName = servers.firstOrNull { it.serverId == account.key.serverId }?.displayName
        ?: shortAccountId(account.key.serverId)
    val resolved = if (active) {
        resolveSelf(state, account).let { ResolvedAccount(it.displayName, it.accountNo, it.avatarMediaId) }
    } else {
        ResolvedAccount(
            displayName = friendlyAccountTitle(account.displayName, account.key.accountId),
            accountNo = shortAccountId(account.key.accountId),
            avatarMediaId = null,
        )
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            WeChatAvatar(
                seed = account.key.accountId,
                label = resolved.displayName,
                avatarMediaId = resolved.avatarMediaId,
                size = 44.dp,
                cornerRadius = 8.dp,
                online = if (active) true else null,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = resolved.displayName,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ImColors.textPrimary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "星语号：${resolved.accountNo} · $serverName",
                    fontSize = 12.sp,
                    color = ImColors.textSecondary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (active) {
                Surface(
                    color = ImColors.WeChatGreen.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        text = "当前",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = ImColors.WeChatGreen,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            } else {
                Button(
                    onClick = { vm.switchAccount(account) },
                    enabled = !state.submitting,
                    colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                    shape = RoundedCornerShape(8.dp),
                ) { Text("切换", color = Color.White, fontSize = 13.sp) }
            }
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

// ------------------------------------------------------------------ conversations / chat

@Composable
private fun ConversationsScreen(vm: AppViewModel, state: AppState) {
    PageColumn(title = "消息", onBack = { vm.back() }) {
        val list = state.conversations
        if (list == null) {
            Text("正在进入…", color = ImColors.textSecondary(), fontSize = 14.sp)
            return@PageColumn
        }
        PageStateHost(
            state = list,
            emptyText = "还没有会话",
            onRetry = { vm.loadConversations() },
        ) { items ->
            Surface(
                color = ImColors.cardBg(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column {
                    items.forEachIndexed { idx, summary ->
                        ConversationRow(
                            summary = summary,
                            peer = resolvePeer(state, summary),
                            showDivider = idx < items.lastIndex,
                        ) { vm.openChat(summary) }
                    }
                }
            }
            if (state.conversationHasMore) {
                OutlinedButton(
                    onClick = { vm.loadConversations(loadMore = true) },
                    enabled = !state.conversationsLoadingMore,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (state.conversationsLoadingMore) "加载中…" else "加载更多会话") }
            }
        }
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
    val isGroupChat = conversation != null && (
        conversation.type.equals("group", ignoreCase = true) ||
            (state.groups as? UiState.Content)?.value.orEmpty()
                .any { it.conversationId == conversation.conversationId }
        )
    val bridge = LocalImBridge.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val lines = chatLines(state)
    val lastMessageId = lines.lastOrNull()?.messageId
    var replyTarget by remember(conversation?.conversationId) { mutableStateOf<Pair<String, String>?>(null) }
    var quoteSending by remember { mutableStateOf(false) }
    var quoteError by remember(conversation?.conversationId) { mutableStateOf<String?>(null) }

    LaunchedEffect(conversation?.conversationId, lastMessageId, showTools) {
        if (lines.isNotEmpty()) {
            val targetIdx = lines.lastIndex + (if (state.messageHasMore) 1 else 0)
            listState.scrollToItem(targetIdx)
        }
    }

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
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.messageHasMore) {
                item(key = "chat_load_more") {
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
            }
            val messages = state.messages
            if (messages == null) {
                item(key = "chat_entering") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("正在进入…", color = ImColors.textSecondary())
                    }
                }
            } else {
                when (messages) {
                    is openchat.client.android.core.UiState.Content,
                    is openchat.client.android.core.UiState.Empty,
                    -> {
                        if (lines.isEmpty()) {
                            item(key = "chat_empty") {
                                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                    Text("还没有消息，发送第一条吧", color = ImColors.textSecondary(), fontSize = 14.sp)
                                }
                            }
                        } else {
                            items(lines, key = { it.messageId }) { line ->
                                val senderResolved = if (!line.mine && isGroupChat && line.senderAccountId.isNotBlank()) {
                                    resolveAccount(state, line.senderAccountId)
                                } else {
                                    null
                                }
                                val senderSeed = when {
                                    line.mine -> state.activeAccount?.key?.accountId ?: (selfProfile?.displayName ?: "我")
                                    line.senderAccountId.isNotBlank() -> line.senderAccountId
                                    else -> conversation.counterpartAccountId.ifBlank { friendlyTitle }
                                }
                                val speakerTitle = if (line.mine) {
                                    selfProfile?.displayName ?: "我"
                                } else {
                                    senderResolved?.displayName ?: friendlyTitle
                                }
                                ChatRow(
                                    line = line,
                                    peerSeed = senderSeed,
                                    peerTitle = senderResolved?.displayName ?: friendlyTitle,
                                    peerAvatarMediaId = if (isGroupChat) senderResolved?.avatarMediaId else peer?.avatarMediaId,
                                    showSenderName = isGroupChat && !line.mine,
                                    selfSeed = state.activeAccount?.key?.accountId ?: (selfProfile?.displayName ?: "我"),
                                    selfTitle = selfProfile?.displayName ?: "我",
                                    selfAvatarMediaId = selfProfile?.avatarMediaId,
                                    onRetry = { vm.retryMessage(line.messageId) },
                                    state = state,
                                    onToggleVoice = { mediaId -> vm.toggleVoicePlayback(mediaId) },
                                    onRefresh = { vm.loadMessages() },
                                    onQuote = if (!isGroupChat && conversation.counterpartAccountId.isNotBlank() && !line.recalled) {
                                        {
                                            val preview = when (line.mediaKind) {
                                                "image" -> "[图片]"
                                                "voice" -> "[语音]"
                                                else -> line.content.trim().take(36)
                                            }
                                            replyTarget = line.messageId to "$speakerTitle：$preview"
                                            quoteError = null
                                        }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                    }
                    else -> item(key = "chat_state_host") {
                        PageStateHost(
                            state = messages,
                            emptyText = "还没有消息，发送第一条吧",
                            onRetry = { vm.loadMessages() },
                        ) {}
                    }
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
                quoteError?.let { err ->
                    Text(
                        text = err,
                        color = ImColors.DangerRed,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                    )
                }
                replyTarget?.let { (_, preview) ->
                    Surface(
                        color = ImColors.cardBg(),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(0.5.dp, ImColors.cardBorder()),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "引用 $preview",
                                fontSize = 12.sp,
                                color = ImColors.textSecondary(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "×",
                                fontSize = 15.sp,
                                color = ImColors.textSecondary(),
                                modifier = Modifier.clickable { replyTarget = null },
                            )
                        }
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(ImColors.cardBg())
                            .border(1.dp, ImColors.divider(), RoundedCornerShape(10.dp))
                            .clickable { showTools = !showTools },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (showTools) "×" else "+",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Normal,
                            color = ImColors.textPrimary(),
                        )
                    }
                    OutlinedTextField(
                        value = state.chatDraft,
                        onValueChange = { vm.editChatDraft(it) },
                        placeholder = { Text("发消息…", fontSize = 14.sp) },
                        shape = RoundedCornerShape(10.dp),
                        maxLines = 4,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = {
                            val activeQuote = replyTarget
                            val toId = conversation.counterpartAccountId
                            if (activeQuote != null && bridge != null && toId.isNotBlank()) {
                                val text = state.chatDraft.trim()
                                if (text.isNotEmpty()) {
                                    quoteSending = true
                                    quoteError = null
                                    scope.launch {
                                        val err = bridge.sendQuotedDirectText(toId, text, activeQuote.first)
                                        quoteSending = false
                                        if (err == null) {
                                            replyTarget = null
                                            vm.editChatDraft("")
                                            vm.loadMessages()
                                        } else {
                                            quoteError = err
                                        }
                                    }
                                }
                            } else {
                                vm.sendMessage()
                            }
                        },
                        enabled = !state.sending && !quoteSending && state.chatDraft.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                        shape = RoundedCornerShape(8.dp),
                    ) { Text(if (state.sending || quoteSending) "…" else "发送", color = Color.White) }
                }
                if (showTools || state.pickedImages.isNotEmpty() || state.voice !is VoiceRecordingState.Idle) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (showTools && state.pickedImages.isEmpty() && state.voice is VoiceRecordingState.Idle) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                ImToolTile(
                                    iconText = "图",
                                    title = "选择图片",
                                    iconBg = ImColors.QqBlue,
                                    enabled = !state.uploadingImages,
                                    onClick = requestPick,
                                    modifier = Modifier.weight(1f),
                                )
                                ImToolTile(
                                    iconText = "声",
                                    title = "按住说话",
                                    iconBg = ImColors.WeChatGreen,
                                    enabled = !state.voiceSending,
                                    onClick = requestVoice,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            state.pickerNotice?.let {
                                Text(it, style = MaterialTheme.typography.labelSmall)
                            }
                            MessageBanner(state.imageAction)
                            MessageBanner(state.voiceAction)
                        } else {
                            ImageOutbox(vm, state, onPick = requestPick)
                            VoiceBar(vm, state, onRecord = requestVoice)
                        }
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
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    if (state.uploadingImages) {
                        "上传中…"
                    } else {
                        "发送图片（${state.pickedImages.size}）"
                    },
                    color = Color.White,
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
    Surface(
        color = ImColors.cardBg(),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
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
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(6.dp)),
                )
            }
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    "#${index + 1} ${image.displayName ?: "图片"}",
                    fontSize = 14.sp,
                    color = ImColors.textPrimary(),
                )
                Text(
                    "${image.width}x${image.height} · ${image.bytes.size / 1024} KB",
                    fontSize = 11.sp,
                    color = ImColors.textSecondary(),
                )
                Text(uploadLabel(upload), fontSize = 11.sp, color = ImColors.textSecondary())
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                OutlinedButton(
                    onClick = { vm.movePickedImageUp(image.id) },
                    enabled = !busy && index > 0,
                    shape = RoundedCornerShape(8.dp),
                ) { Text("上移", fontSize = 12.sp) }
                OutlinedButton(
                    onClick = { vm.movePickedImageDown(image.id) },
                    enabled = !busy && index < lastIndex,
                    shape = RoundedCornerShape(8.dp),
                ) { Text("下移", fontSize = 12.sp) }
                OutlinedButton(
                    onClick = { vm.removePickedImage(image.id) },
                    enabled = !busy,
                    shape = RoundedCornerShape(8.dp),
                ) { Text("移除", fontSize = 12.sp, color = ImColors.DangerRed) }
            }
        }
    }
}

private fun uploadLabel(state: UploadState?): String = when (state) {
    null, UploadState.Queued -> "待上传"
    UploadState.Uploading -> "上传中…"
    is UploadState.Uploaded -> "已上传"
    is UploadState.Failed -> "上传失败：${state.message}，可重试"
}

@Composable
private fun ChatRow(
    line: ChatLine,
    peerSeed: String,
    peerTitle: String,
    peerAvatarMediaId: String? = null,
    showSenderName: Boolean = false,
    selfSeed: String,
    selfTitle: String,
    selfAvatarMediaId: String? = null,
    onRetry: () -> Unit,
    state: AppState,
    onToggleVoice: (String) -> Unit,
    onRefresh: (() -> Unit)? = null,
    onQuote: (() -> Unit)? = null,
) {
    val bridge = LocalImBridge.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var showMsgActions by remember(line.messageId) { mutableStateOf(false) }
    var copiedNotice by remember(line.messageId) { mutableStateOf(false) }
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
                seed = peerSeed,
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
            if (!line.mine && showSenderName && peerTitle.isNotBlank()) {
                Text(
                    text = peerTitle,
                    fontSize = 11.sp,
                    color = ImColors.textSecondary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 2.dp),
                )
            }
            Surface(
                color = bubbleBg,
                shape = bubbleShape,
                border = if (line.mine) null else BorderStroke(0.5.dp, ImColors.cardBorder()),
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
                            modifier = Modifier
                                .width(180.dp)
                                .height(140.dp)
                                .clip(RoundedCornerShape(10.dp)),
                            previewable = true,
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
                        if (line.mediaKind != "image" && line.mediaKind != "voice" && line.content.isNotBlank()) {
                            Text(
                                "复制",
                                color = Color.White,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable {
                                    clipboard.setText(AnnotatedString(line.content))
                                    showMsgActions = false
                                    copiedNotice = true
                                    scope.launch {
                                        delay(1500L)
                                        copiedNotice = false
                                    }
                                },
                            )
                        }
                        if (onQuote != null) {
                            Text(
                                "引用",
                                color = Color.White,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable {
                                    showMsgActions = false
                                    onQuote()
                                },
                            )
                        }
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
            if (copiedNotice) {
                Text("已复制", fontSize = 10.sp, color = ImColors.WeChatGreen)
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                line.createdAt?.takeIf { it.isNotBlank() }?.let { ts ->
                    Text(
                        formatRelativeTime(ts),
                        fontSize = 10.sp,
                        color = ImColors.textSecondary(),
                    )
                }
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
                seed = selfSeed,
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
    val playing = playback is VoicePlaybackState.Playing && playback.mediaId == mediaId
    val label = when {
        playing ->
            "暂停 ${formatVoiceDuration(playback.positionMs)} / ${formatVoiceDuration(playback.durationMs)}"
        playback is VoicePlaybackState.Paused && playback.mediaId == mediaId ->
            "继续 ${formatVoiceDuration(playback.positionMs)}"
        else -> {
            val duration = state.voiceDurations[mediaId]
            if (duration == null) "播放语音" else "播放语音 ${formatVoiceDuration(duration)}"
        }
    }
    val tint = if (playing) ImColors.WeChatGreen else ImColors.textPrimary()
    Surface(
        color = if (playing) ImColors.accentSoft() else ImColors.momentsCommentBg(),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.5.dp, if (playing) ImColors.WeChatGreen.copy(alpha = 0.55f) else ImColors.cardBorder()),
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable { onToggle(mediaId) },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ImVoiceWaveIcon(tint = tint, playing = playing, size = 18.dp)
            Text(
                label,
                fontSize = 13.sp,
                fontWeight = if (playing) FontWeight.SemiBold else FontWeight.Medium,
                color = tint,
            )
        }
    }
    if (playback is VoicePlaybackState.Failed && playback.mediaId == mediaId) {
        Text("播放失败：${playback.message}", fontSize = 11.sp, color = ImColors.DangerRed)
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
                    shape = RoundedCornerShape(8.dp),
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
                        fontSize = 13.sp,
                        color = ImColors.textPrimary(),
                    )
                    Button(
                        onClick = { vm.stopVoiceRecording() },
                        colors = ButtonDefaults.buttonColors(containerColor = ImColors.DangerRed),
                        shape = RoundedCornerShape(8.dp),
                    ) { Text("停止", color = Color.White) }
                    OutlinedButton(
                        onClick = { vm.cancelVoiceRecording() },
                        shape = RoundedCornerShape(8.dp),
                    ) { Text("取消") }
                }
                Text("上限 1:00，到点自动停止", fontSize = 11.sp, color = ImColors.textSecondary())
            }
            is VoiceRecordingState.Ready -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "已录音 ${formatVoiceDuration(voice.durationMs)}",
                        fontSize = 13.sp,
                        color = ImColors.textPrimary(),
                    )
                    Button(
                        onClick = { vm.sendRecordedVoice() },
                        enabled = !state.voiceSending,
                        colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            if (state.voiceSending) "发送中…" else "发送语音",
                            color = Color.White,
                        )
                    }
                    OutlinedButton(
                        onClick = { vm.cancelVoiceRecording() },
                        enabled = !state.voiceSending,
                        shape = RoundedCornerShape(8.dp),
                    ) { Text("删除", color = ImColors.DangerRed) }
                }
            }
            is VoiceRecordingState.TooShort -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "录音过短（${formatVoiceDuration(voice.elapsedMs)}），未上传",
                        fontSize = 13.sp,
                        color = ImColors.textSecondary(),
                    )
                    OutlinedButton(onClick = onRecord, shape = RoundedCornerShape(8.dp)) { Text("重新录音") }
                }
            }
            is VoiceRecordingState.Failed -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(voice.failure.message, fontSize = 13.sp, color = ImColors.DangerRed)
                    OutlinedButton(
                        onClick = { vm.resetVoiceResult() },
                        shape = RoundedCornerShape(8.dp),
                    ) { Text("知道了") }
                }
            }
        }
        state.voiceUpload?.let {
            Text(voiceUploadLabel(it), fontSize = 11.sp, color = ImColors.textSecondary())
        }
        state.microphoneNotice?.let {
            Text(it, fontSize = 11.sp, color = ImColors.textSecondary())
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
    PageColumn(
        title = "朋友圈",
        onBack = { vm.back() },
        actions = {
            TextButton(onClick = { vm.openMomentComposer() }) {
                Text("发布", color = ImColors.WeChatGreen, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        },
    ) {
        MessageBanner(state.momentAction)
        PageStateHost(
            state = state.moments ?: UiState.Loading,
            modifier = Modifier.fillMaxWidth(),
            emptyText = "还没有可见的动态",
            onRetry = { vm.loadMoments() },
        ) { items ->
            Surface(
                color = ImColors.momentsBg(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column {
                    items.forEach { moment ->
                        val author = resolveAccount(state, moment.authorAccountId, moment.authorDisplayName)
                        MomentCard(
                            moment = moment,
                            selfAccountId = self,
                            authorAvatarMediaId = author.avatarMediaId,
                            onOpen = { vm.openMomentDetail(moment) },
                            onOpenSpace = { vm.openPersonalSpace(moment.authorAccountId) },
                            onRefresh = { vm.loadMoments() },
                        )
                    }
                }
            }
            if (state.momentHasMore) {
                OutlinedButton(
                    onClick = { vm.loadMoments(loadMore = true) },
                    enabled = !state.momentsLoadingMore,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (state.momentsLoadingMore) "加载中…" else "加载更多") }
            }
        }
    }
}

@Composable
private fun MomentDetailScreen(vm: AppViewModel, state: AppState) {
    val self = state.activeAccount?.key?.accountId
    PageColumn(title = "动态详情", onBack = { vm.back() }) {
        MessageBanner(state.momentAction)
        PageStateHost(
            state = state.openedMoment ?: UiState.Loading,
            modifier = Modifier.fillMaxWidth(),
            emptyText = "动态不存在或不可见",
            onRetry = { vm.loadMomentDetail() },
        ) { moment ->
            MomentBody(state = state, moment = moment)
            OutlinedButton(
                onClick = { vm.openPersonalSpace(moment.authorAccountId) },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("查看作者个人空间") }

            if (MomentFeed.isAuthor(moment, self)) {
                WeChatSectionLabel("可见范围")
                WeChatCard {
                    MomentAudienceEditor(
                        initialScope = moment.audienceScope,
                        busy = state.momentAction is UiState.Loading,
                        submitLabel = "保存受众",
                        onSubmit = { scope, targets -> vm.updateMomentAudience(scope, targets) },
                    )
                }
                WeChatCard {
                    MomentDeleteControl(
                        busy = state.momentAction is UiState.Loading,
                        onDelete = { vm.deleteMoment(moment.momentId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun MomentComposerScreen(vm: AppViewModel, state: AppState) {
    val composer = state.composer
    val context = LocalContext.current
    val bridge = LocalImBridge.current
    val scope = rememberCoroutineScope()
    var uploadingMedia by remember { mutableStateOf(false) }
    var mediaFeedback by remember { mutableStateOf<String?>(null) }
    val momentImagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 9),
    ) { uris ->
        if (uris.isEmpty() || bridge == null) return@rememberLauncherForActivityResult
        uploadingMedia = true
        mediaFeedback = null
        scope.launch {
            var added = 0
            var lastErr: String? = null
            for (uri in uris) {
                when (val intake = AndroidImageIntake.prepare(context, uri)) {
                    is AndroidImageIntake.Result.Rejected -> lastErr = intake.message
                    is AndroidImageIntake.Result.Picked -> {
                        val (mediaId, err) = bridge.uploadPickedImage(intake.image)
                        if (mediaId != null) {
                            vm.addMomentImage(mediaId)
                            added++
                        } else {
                            lastErr = err
                        }
                    }
                }
            }
            uploadingMedia = false
            mediaFeedback = when {
                lastErr != null && added > 0 -> "已添加 $added 张图片，部分失败：$lastErr"
                lastErr != null -> "图片上传失败：$lastErr"
                added > 0 -> "已添加 $added 张图片"
                else -> null
            }
        }
    }

    PageColumn(title = "发布动态", onBack = { vm.back() }) {
        WeChatCard {
            OutlinedTextField(
                value = composer.content,
                onValueChange = vm::editMomentContent,
                label = { Text("这一刻的想法…") },
                minLines = 4,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "还可输入 ${composer.remainingChars} 字",
                fontSize = 12.sp,
                color = ImColors.textSecondary(),
            )
        }

        WeChatSectionLabel("配图（${composer.mediaIds.size}/9，顺序即展示顺序）")
        WeChatCard {
            OutlinedButton(
                onClick = {
                    momentImagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                enabled = !uploadingMedia && !state.composerBusy && composer.mediaIds.size < 9,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (uploadingMedia) "图片上传中…" else "+ 从相册添加图片") }
            mediaFeedback?.let {
                Text(
                    it,
                    fontSize = 12.sp,
                    color = if (it.contains("失败")) ImColors.DangerRed else ImColors.WeChatGreen,
                )
            }
            if (composer.mediaIds.isNotEmpty()) {
                composer.mediaIds.forEachIndexed { index, mediaId ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        RemoteMediaThumbnail(
                            mediaId = mediaId,
                            modifier = Modifier.size(44.dp),
                            previewable = true,
                        )
                        Text(
                            "图片 ${index + 1}",
                            fontSize = 14.sp,
                            color = ImColors.textPrimary(),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = { vm.moveMomentImageUp(mediaId) }, enabled = index > 0) { Text("↑") }
                        OutlinedButton(
                            onClick = { vm.moveMomentImageDown(mediaId) },
                            enabled = index < composer.mediaIds.lastIndex,
                        ) { Text("↓") }
                        OutlinedButton(onClick = { vm.removeMomentImage(mediaId) }) {
                            Text("移除", color = ImColors.DangerRed)
                        }
                    }
                }
            }
        }

        WeChatSectionLabel("谁可以看 · ${MomentFeed.audienceLabel(composer.audience)}")
        WeChatCard {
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
        }

        state.composerError?.let {
            Text(it, color = ImColors.DangerRed, fontSize = 13.sp)
        }
        MessageBanner(state.composerNotice)

        Button(
            onClick = { vm.publishMoment() },
            enabled = !state.composerBusy,
            colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (state.composerBusy) "处理中…" else "发表", color = Color.White) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { vm.saveMomentDraft() },
                enabled = !state.composerBusy,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f),
            ) { Text("保存草稿") }
            OutlinedButton(
                onClick = { vm.discardMomentDraft() },
                enabled = !state.composerBusy,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f),
            ) { Text("放弃草稿", color = ImColors.textSecondary()) }
        }
    }
}

@Composable
private fun PersonalSpaceScreen(vm: AppViewModel, state: AppState) {
    val self = state.activeAccount?.key?.accountId
    val spaceAccountId = state.personalSpaceAccountId
    val resolvedOwner = spaceAccountId?.let { resolveAccount(state, it) }
    PageColumn(
        title = resolvedOwner?.displayName ?: "个人空间",
        onBack = { vm.back() },
    ) {
        if (spaceAccountId != null && resolvedOwner != null) {
            WeChatCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    WeChatAvatar(
                        seed = spaceAccountId,
                        label = resolvedOwner.displayName,
                        avatarMediaId = resolvedOwner.avatarMediaId,
                        size = 56.dp,
                        cornerRadius = 10.dp,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = resolvedOwner.displayName,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ImColors.textPrimary(),
                        )
                        Text(
                            text = "星语号：${resolvedOwner.accountNo}",
                            fontSize = 13.sp,
                            color = ImColors.textSecondary(),
                        )
                    }
                }
            }
        }
        MessageBanner(state.momentAction)
        PageStateHost(
            state = state.personalSpace ?: UiState.Loading,
            modifier = Modifier.fillMaxWidth(),
            emptyText = "该账号暂无可查看的动态",
            onRetry = { vm.loadPersonalSpace() },
        ) { items ->
            Surface(
                color = ImColors.momentsBg(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column {
                    items.forEach { moment ->
                        MomentCard(
                            moment = moment,
                            selfAccountId = self,
                            authorAvatarMediaId = resolvedOwner?.avatarMediaId,
                            onOpen = { vm.openMomentDetail(moment) },
                            onRefresh = { vm.loadPersonalSpace() },
                        )
                    }
                }
            }
            if (state.personalSpaceHasMore) {
                OutlinedButton(
                    onClick = { vm.loadPersonalSpace(loadMore = true) },
                    enabled = !state.personalSpaceLoadingMore,
                    shape = RoundedCornerShape(10.dp),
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
private fun MomentBody(state: AppState, moment: MomentView) {
    val author = resolveAccount(state, moment.authorAccountId, moment.authorDisplayName)
    WeChatCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            WeChatAvatar(
                seed = moment.authorAccountId,
                label = author.displayName,
                avatarMediaId = author.avatarMediaId,
                size = 42.dp,
                cornerRadius = 6.dp,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = author.displayName,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ImColors.weChatLinkBlue(),
                )
                Text(
                    text = "${formatRelativeTime(moment.createdAt)} · ${sourceLabel(moment.source)}",
                    fontSize = 12.sp,
                    color = ImColors.textSecondary(),
                )
            }
        }
        Text(
            text = moment.content.ifBlank { "（无正文）" },
            fontSize = 15.sp,
            lineHeight = 22.sp,
            color = ImColors.textPrimary(),
        )
        if (moment.media.isNotEmpty()) {
            if (moment.media.size == 1) {
                RemoteMediaThumbnail(
                    mediaId = moment.media.first().mediaId,
                    modifier = Modifier
                        .width(220.dp)
                        .height(176.dp),
                    previewable = true,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    moment.media.chunked(3).forEach { rowMedia ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            rowMedia.forEach { item ->
                                RemoteMediaThumbnail(
                                    mediaId = item.mediaId,
                                    modifier = Modifier.size(92.dp),
                                    previewable = true,
                                )
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = ImColors.divider())
        Text(
            text = "受众：${MomentFeed.audienceLabel(moment)}（版本 ${moment.audienceVersion}）",
            fontSize = 12.sp,
            color = ImColors.textSecondary(),
        )
        val hasLikes = moment.likes.isNotEmpty() || (moment.likeCount ?: 0L) > 0L
        val hasComments = moment.comments.isNotEmpty()
        if (hasLikes || hasComments) {
            Surface(
                color = ImColors.momentsCommentBg(),
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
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
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (submitLabel != null) {
        Button(
            onClick = { onSubmit(scope, parseAccountIds(targets)) },
            enabled = !busy,
            colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(submitLabel, color = Color.White) }
    }
}

@Composable
private fun RowScope.AudienceChoice(label: String, selected: Boolean, busy: Boolean, onClick: () -> Unit) {
    val modifier = Modifier.weight(1f)
    if (selected) {
        Button(
            onClick = onClick,
            enabled = !busy,
            colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
            shape = RoundedCornerShape(8.dp),
            modifier = modifier,
        ) { Text(label, color = Color.White, fontSize = 12.sp) }
    } else {
        OutlinedButton(
            onClick = onClick,
            enabled = !busy,
            shape = RoundedCornerShape(8.dp),
            modifier = modifier,
        ) { Text(label, fontSize = 12.sp) }
    }
}

@Composable
private fun MomentDeleteControl(busy: Boolean, onDelete: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    if (!confirming) {
        OutlinedButton(
            onClick = { confirming = true },
            enabled = !busy,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("删除动态", color = ImColors.DangerRed)
        }
    } else {
        Text("删除后不可恢复，确认删除？", fontSize = 14.sp, color = ImColors.DangerRed)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { confirming = false; onDelete() },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.DangerRed),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f),
            ) { Text("确认删除", color = Color.White) }
            OutlinedButton(
                onClick = { confirming = false },
                enabled = !busy,
                shape = RoundedCornerShape(10.dp),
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
    PageColumn(
        title = "星语 · 运行模式",
        onBack = if (state.activeAccount != null) {
            { vm.back() }
        } else {
            null
        },
    ) {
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
        WeChatSectionLabel("选择运行模式")
        AppRunMode.entries.forEach { mode ->
            val selected = mode == state.runModePlan.mode
            WeChatCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        mode.label,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ImColors.textPrimary(),
                        modifier = Modifier.weight(1f),
                    )
                    if (selected) {
                        Surface(
                            color = ImColors.accentSoft(),
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Text(
                                "当前模式",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = ImColors.WeChatGreen,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
                Text(mode.description, fontSize = 13.sp, color = ImColors.textSecondary())
                Button(
                    onClick = { startActions.getValue(mode)() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) ImColors.WeChatGreen else ImColors.QqBlue,
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (selected) "重新应用此模式" else "选择此模式", color = Color.White)
                }
            }
        }
        if (state.runModePlan.clientEnabled) {
            OutlinedButton(
                onClick = { vm.go(AppScreen.ServerSelection) },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("进入客户端") }
        } else {
            Text(
                "仅手机服务器模式下客户端界面停用；其他设备通过本机地址连接。",
                fontSize = 12.sp,
                color = ImColors.textSecondary(),
            )
        }
        OutlinedButton(
            onClick = { vm.go(AppScreen.ServerHost) },
            shape = RoundedCornerShape(10.dp),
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
    PageColumn(title = "手机服务器", onBack = { vm.back() }) {
        val runStatus = serverRunStatusFor(state)
        LabeledValue("运行状态", runStatus)
        LabeledValue("运行模式", plan.mode.label)
        LabeledValue("监听地址", facts.listeningAddress)
        LabeledValue("访问范围", facts.reach)
        LabeledValue("存储", "数据统一收拢在手机服务器数据根目录内，备份输出目录在根目录之外")
        LabeledValue("常驻通知", "运行期间显示不可隐藏的通知；异常停止不会误报消息已送达")
        LabeledValue("服务器 ID", state.modeMetadata?.serverId?.let { shortAccountId(it) } ?: "启动后由服务器公布")
        LabeledValue("证书指纹", state.modeMetadata?.certFingerprint ?: "启动后由服务器公布")
        LabeledValue("日志", "通过常驻通知与系统日志查看运行状态")
        MessageBanner(state.modeMessage)
        if (plan.startsLocalServer) {
            Button(
                onClick = startServer,
                colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("启动 / 重启手机服务器", color = Color.White) }
            OutlinedButton(
                onClick = { vm.stopLocalServer() },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("停止手机服务器", color = ImColors.DangerRed) }
        }
        if (plan.clientEnabled) {
            if (state.activeAccount != null) {
                Button(
                    onClick = { vm.go(AppScreen.Home) },
                    colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("返回聊天首页", color = Color.White) }
            }
            OutlinedButton(
                onClick = { vm.go(AppScreen.ServerSelection) },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (state.activeAccount != null) "选择 / 切换服务器" else "进入客户端") }
        }
        OutlinedButton(
            onClick = { vm.go(AppScreen.ModeSelection) },
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("返回运行模式") }
        if (state.modeInit == ModeInitStatus.FAILED) {
            Text(
                "启动失败时不会虚报运行状态；请检查常驻通知或重新启动。",
                fontSize = 12.sp,
                color = ImColors.DangerRed,
            )
        }
    }
}

@Composable
private fun PageColumn(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ImColors.pageBg()),
    ) {
        WeChatTopBar(title = title, onBack = onBack, actions = actions)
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
