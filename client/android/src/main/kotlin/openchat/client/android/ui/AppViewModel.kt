package openchat.client.android.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.client.android.core.DuplicateSubmitBlocked
import openchat.client.android.core.SubmitGuard
import openchat.client.android.core.UiState
import openchat.client.android.core.UuidV7
import openchat.client.android.core.toUiState
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.DraftStore
import openchat.client.android.data.KeyValueStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.ProfileDraft
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.RelationRequestCreateRequest
import openchat.contracts.model.RelationView
import openchat.contracts.model.ServerMetadata
import openchat.contracts.model.UpdateAccountProfileRequest

/** Top-level destinations. The back stack is deliberately flat for this task. */
sealed interface AppScreen {
    data object ServerSelection : AppScreen
    data object Auth : AppScreen
    data object Home : AppScreen
    data object Profile : AppScreen
    data object ProfileEdit : AppScreen
    data object AgentCredential : AppScreen
    data object RelationRequests : AppScreen
    data object AccountSwitch : AppScreen
}

/**
 * One immutable snapshot rendered by every screen. Each page carries a
 * [UiState] so the six appendix-G states are reachable without fallback
 * blank screens.
 */
data class AppState(
    val screen: AppScreen = AppScreen.ServerSelection,
    val servers: UiState<List<ServerProfile>> = UiState.Empty,
    /** Server picked on the selection page; auth always acts against this one. */
    val selectedServer: ServerProfile? = null,
    val serverAction: UiState<Unit>? = null,
    val auth: UiState<AccountSummary>? = null,
    val accounts: List<AccountSummary> = emptyList(),
    val activeAccount: AccountSummary? = null,
    val profile: UiState<AccountProfileView>? = null,
    val profileDraft: ProfileDraft = ProfileDraft(),
    val draftRecovered: Boolean = false,
    val submitting: Boolean = false,
    val actionMessage: UiState<String>? = null,
    val credential: UiState<openchat.client.android.data.StoredAgentCredential>? = null,
    val relations: UiState<List<RelationView>>? = null,
    val relationAction: UiState<String>? = null,
)

/**
 * Screen state holder. All network work runs on the injected [scope]; the
 * Compose layer only calls these functions and renders [state].
 */
class AppViewModel(
    private val api: OpenchatApiClient,
    private val sessions: SessionController,
    private val registry: Registry,
    private val drafts: DraftStore,
    private val credentials: AgentCredentialStore,
    private val network: NetworkMonitor,
    private val store: KeyValueStore,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val profileSubmit = SubmitGuard()

    init {
        refreshServers()
    }

    // ---------------------------------------------------------------- navigation

    fun go(screen: AppScreen) {
        if (screen == AppScreen.ProfileEdit) {
            openProfileEditor()
            return
        }
        _state.update { it.copy(screen = screen) }
        when (screen) {
            AppScreen.Profile -> loadProfile()
            AppScreen.AgentCredential -> loadCredential()
            AppScreen.RelationRequests -> loadRelations()
            AppScreen.AccountSwitch -> refreshAccounts()
            else -> Unit
        }
    }

    fun back(): AppScreen {
        val target = when (_state.value.screen) {
            AppScreen.ServerSelection -> AppScreen.ServerSelection
            AppScreen.Auth, AppScreen.Home -> AppScreen.ServerSelection
            else -> AppScreen.Home
        }
        if (target == AppScreen.Home && _state.value.activeAccount == null) {
            return AppScreen.ServerSelection
        }
        _state.update { it.copy(screen = target) }
        return target
    }

    fun dismissMessage() {
        _state.update { it.copy(serverAction = null, actionMessage = null, relationAction = null) }
    }

    // ---------------------------------------------------------------- servers

    fun refreshServers() {
        val list = registry.servers()
        _state.update {
            it.copy(
                servers = if (list.isEmpty()) UiState.Empty else UiState.Content(list),
                accounts = registry.accounts(),
                activeAccount = sessions.activeAccount,
            )
        }
    }

    /** Verify the server metadata endpoint, then remember the server locally. */
    fun addServer(baseUrl: String, displayName: String) {
        if (!network.isOnline()) {
            _state.update { it.copy(serverAction = UiState.Offline("当前无网络，无法连接服务器")) }
            return
        }
        _state.update { it.copy(serverAction = UiState.Loading) }
        scope.launch {
            when (val result = api.checkServer(baseUrl)) {
                is ApiResult.Success -> {
                    val meta: ServerMetadata = result.value
                    val profile = ServerProfile(
                        serverId = meta.serverId,
                        displayName = displayName.ifBlank { meta.displayName },
                        baseUrl = meta.baseUrl.ifBlank { baseUrl },
                    )
                    registry.addServer(profile)
                    refreshServers()
                    _state.update {
                        it.copy(
                            serverAction = UiState.Content(Unit),
                            selectedServer = profile,
                            screen = AppScreen.Auth,
                            actionMessage = UiState.Content("已连接 ${meta.displayName}"),
                        )
                    }
                }
                is ApiResult.Failure ->
                    _state.update { it.copy(serverAction = result.error.toUiState()) }
            }
        }
    }

    fun selectServer(server: ServerProfile) {
        _state.update {
            it.copy(
                serverAction = UiState.Content(Unit),
                selectedServer = server,
                screen = AppScreen.Auth,
            )
        }
    }

    fun removeServer(server: ServerProfile) {
        registry.removeServer(server.serverId)
        refreshServers()
    }

    /**
     * Server the auth page is talking to. The explicit selection wins; the
     * last-added server is only a fallback for a cold start with no pick yet.
     */
    fun currentServer(): ServerProfile? =
        _state.value.selectedServer ?: registry.servers().lastOrNull()

    // ---------------------------------------------------------------- auth

    fun login(username: String, password: String) {
        val server = currentServer() ?: run {
            _state.update { it.copy(auth = UiState.Failure("请先选择服务器")) }
            return
        }
        if (!network.isOnline()) {
            _state.update { it.copy(auth = UiState.Offline("当前无网络，无法登录")) }
            return
        }
        _state.update { it.copy(auth = UiState.Loading) }
        scope.launch {
            when (val result = api.login(server.baseUrl, HumanLoginRequest(username, password, deviceId()))) {
                is ApiResult.Success -> {
                    val view = result.value
                    val key = ServerAccountKey(server.serverId, view.accountId)
                    registry.addAccount(AccountSummary(key, view.accountId, username))
                    sessions.activate(key)
                    sessions.saveSession(
                        StoredDeviceSession(
                            sessionId = view.sessionId,
                            accessToken = view.accessToken,
                            refreshToken = view.refreshToken,
                            expiresAt = view.expiresAt,
                        ),
                    )
                    sessions.openLive(server.baseUrl, view.accessToken)
                    _state.update {
                        it.copy(
                            auth = UiState.Content(sessions.activeAccount!!),
                            accounts = registry.accounts(),
                            activeAccount = sessions.activeAccount,
                            screen = AppScreen.Home,
                            actionMessage = UiState.Content("登录成功"),
                        )
                    }
                }
                is ApiResult.Failure -> _state.update { it.copy(auth = result.error.toUiState()) }
            }
        }
    }

    fun register(displayName: String, username: String, password: String) {
        val server = currentServer() ?: run {
            _state.update { it.copy(auth = UiState.Failure("请先选择服务器")) }
            return
        }
        if (!network.isOnline()) {
            _state.update { it.copy(auth = UiState.Offline("当前无网络，无法注册")) }
            return
        }
        _state.update { it.copy(auth = UiState.Loading) }
        scope.launch {
            val request = HumanRegistrationRequest(
                displayName = displayName,
                username = username,
                password = password,
                deviceId = deviceId(),
            )
            when (val result = api.register(server.baseUrl, request, UuidV7.newId())) {
                is ApiResult.Success -> {
                    val view = result.value
                    val key = ServerAccountKey(server.serverId, view.accountId)
                    registry.addAccount(AccountSummary(key, view.displayName, username))
                    sessions.activate(key)
                    val session = view.deviceSession
                    if (session != null) {
                        sessions.saveSession(
                            StoredDeviceSession(
                                sessionId = session.sessionId,
                                accessToken = session.accessToken,
                                refreshToken = session.refreshToken,
                                expiresAt = session.expiresAt,
                            ),
                        )
                        sessions.openLive(server.baseUrl, session.accessToken)
                    }
                    _state.update {
                        it.copy(
                            auth = UiState.Content(sessions.activeAccount!!),
                            accounts = registry.accounts(),
                            activeAccount = sessions.activeAccount,
                            screen = AppScreen.Home,
                            actionMessage = UiState.Content("注册成功"),
                        )
                    }
                }
                is ApiResult.Failure -> _state.update { it.copy(auth = result.error.toUiState()) }
            }
        }
    }

    // ---------------------------------------------------------------- profile

    fun loadProfile() {
        val (server, token) = context() ?: return
        _state.update { it.copy(profile = UiState.Loading) }
        scope.launch {
            when (val result = api.profile(server.baseUrl, token)) {
                is ApiResult.Success -> _state.update { it.copy(profile = UiState.Content(result.value)) }
                is ApiResult.Failure -> _state.update { it.copy(profile = result.error.toUiState()) }
            }
        }
    }

    /** Restore an unfinished draft (appendix G) or seed it from the loaded profile. */
    fun openProfileEditor() {
        val recovered = drafts.load()
        val profile = (_state.value.profile as? UiState.Content)?.value
        val draft = recovered ?: profile?.let {
            ProfileDraft(
                displayName = it.displayName,
                signature = it.signature.orEmpty(),
                bio = it.bio.orEmpty(),
                avatarMediaId = it.avatarMediaId,
            )
        } ?: ProfileDraft()
        _state.update {
            it.copy(screen = AppScreen.ProfileEdit, profileDraft = draft, draftRecovered = recovered != null)
        }
    }

    fun editDraft(draft: ProfileDraft) {
        if (sessions.activeAccount == null) return
        drafts.save(draft)
        _state.update { it.copy(profileDraft = draft, draftRecovered = true) }
    }

    /** Persist the draft. Duplicate submits while one is in flight are rejected. */
    fun submitProfile() {
        val (server, token) = context() ?: return
        if (!profileSubmit.tryBegin()) {
            _state.update { it.copy(actionMessage = UiState.Failure("提交进行中，请勿重复提交")) }
            return
        }
        val draft = _state.value.profileDraft
        _state.update { it.copy(submitting = true, actionMessage = null) }
        scope.launch {
            try {
                val request = UpdateAccountProfileRequest(
                    displayName = draft.displayName,
                    avatarMediaId = draft.avatarMediaId,
                    signature = draft.signature,
                    bio = draft.bio,
                )
                when (val result = api.updateProfile(server.baseUrl, token, request, UuidV7.newId())) {
                    is ApiResult.Success -> {
                        drafts.clear()
                        _state.update {
                            it.copy(
                                submitting = false,
                                profile = UiState.Content(result.value),
                                screen = AppScreen.Profile,
                                actionMessage = UiState.Content("资料已保存"),
                                draftRecovered = false,
                            )
                        }
                    }
                    is ApiResult.Failure -> _state.update {
                        it.copy(
                            submitting = false,
                            actionMessage = result.error.toUiState(),
                        )
                    }
                }
            } catch (duplicate: DuplicateSubmitBlocked) {
                _state.update { it.copy(submitting = false, actionMessage = UiState.Failure("提交进行中，请勿重复提交")) }
            } finally {
                profileSubmit.end()
            }
        }
    }

    /** Explicitly throw the draft away (back navigation keeps it). */
    fun discardDraft() {
        drafts.clear()
        _state.update { it.copy(profileDraft = ProfileDraft(), draftRecovered = false, screen = AppScreen.Profile) }
    }

    // ---------------------------------------------------------------- agent credentials

    fun loadCredential() {
        val stored = runCatching { credentials.load() }.getOrNull()
        _state.update {
            it.copy(credential = if (stored == null) UiState.Empty else UiState.Content(stored))
        }
    }

    // ---------------------------------------------------------------- relations

    fun loadRelations() {
        val (server, token) = context() ?: return
        _state.update { it.copy(relations = UiState.Loading) }
        scope.launch {
            when (val result = api.relations(server.baseUrl, token)) {
                is ApiResult.Success -> _state.update {
                    it.copy(
                        relations = if (result.value.items.isEmpty()) {
                            UiState.Empty
                        } else {
                            UiState.Content(result.value.items)
                        },
                    )
                }
                is ApiResult.Failure -> _state.update { it.copy(relations = result.error.toUiState()) }
            }
        }
    }

    fun sendRelationRequest(recipientAccountId: String, message: String) {
        val (server, token) = context() ?: return
        if (!network.isOnline()) {
            _state.update { it.copy(relationAction = UiState.Offline("当前无网络，无法发送申请")) }
            return
        }
        if (recipientAccountId.isBlank()) {
            _state.update { it.copy(relationAction = UiState.Failure("请输入对方账号 ID")) }
            return
        }
        _state.update { it.copy(relationAction = UiState.Loading) }
        scope.launch {
            val request = RelationRequestCreateRequest(
                recipientAccountId = recipientAccountId,
                message = message.ifBlank { null },
            )
            when (val result = api.createRelationRequest(server.baseUrl, token, request, UuidV7.newId())) {
                is ApiResult.Success -> _state.update {
                    it.copy(relationAction = UiState.Content("申请已发送"))
                }
                is ApiResult.Failure -> _state.update { it.copy(relationAction = result.error.toUiState()) }
            }
        }
    }

    fun acceptRelationRequest(requestId: String) {
        val (server, token) = context() ?: return
        if (requestId.isBlank()) {
            _state.update { it.copy(relationAction = UiState.Failure("请输入申请 ID")) }
            return
        }
        _state.update { it.copy(relationAction = UiState.Loading) }
        scope.launch {
            when (val result = api.acceptRelationRequest(server.baseUrl, token, requestId, UuidV7.newId())) {
                is ApiResult.Success -> {
                    _state.update { it.copy(relationAction = UiState.Content("已接受申请")) }
                    loadRelations()
                }
                is ApiResult.Failure -> _state.update { it.copy(relationAction = result.error.toUiState()) }
            }
        }
    }

    // ---------------------------------------------------------------- accounts / switching

    fun refreshAccounts() {
        _state.update { it.copy(accounts = registry.accounts(), activeAccount = sessions.activeAccount) }
    }

    /** Switch server + account; only the new account keeps a live connection. */
    fun switchAccount(account: AccountSummary) {
        val server = registry.servers().firstOrNull { it.serverId == account.key.serverId } ?: run {
            _state.update { it.copy(actionMessage = UiState.Failure("服务器记录缺失，请重新添加")) }
            return
        }
        _state.update { it.copy(submitting = true, actionMessage = null) }
        val restored = runCatching { sessions.switchTo(account.key, server.baseUrl) }.getOrDefault(false)
        _state.update {
            it.copy(
                submitting = false,
                selectedServer = server,
                activeAccount = sessions.activeAccount,
                screen = AppScreen.Home,
                profile = null,
                relations = null,
                credential = null,
                actionMessage = if (restored) {
                    UiState.Content("已切换到 ${account.displayName}")
                } else {
                    UiState.Failure("该账号需要重新登录")
                },
            )
        }
        if (restored) loadProfile() else Unit
    }

    fun signOut() {
        runCatching { sessions.signOut() }
        _state.update {
            it.copy(
                activeAccount = null,
                accounts = registry.accounts(),
                profile = null,
                relations = null,
                credential = null,
                screen = AppScreen.Auth,
                actionMessage = UiState.Content("已退出当前账号"),
            )
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun context(): Pair<ServerProfile, String>? {
        val account = _state.value.activeAccount ?: run {
            _state.update { it.copy(actionMessage = UiState.Failure("尚未登录")) }
            return null
        }
        val server = registry.servers().firstOrNull { it.serverId == account.key.serverId } ?: run {
            _state.update { it.copy(actionMessage = UiState.Failure("服务器记录缺失")) }
            return null
        }
        val token = sessions.currentSession()?.accessToken ?: run {
            _state.update { it.copy(actionMessage = UiState.Failure("会话已失效，请重新登录")) }
            return null
        }
        if (!network.isOnline()) {
            _state.update { it.copy(actionMessage = UiState.Offline("当前无网络")) }
            return null
        }
        return server to token
    }

    private fun deviceId(): String {
        store.getString(DEVICE_ID_KEY)?.let { return it }
        val created = UuidV7.newId()
        store.putString(DEVICE_ID_KEY, created)
        return created
    }

    private companion object {
        const val DEVICE_ID_KEY = "openchat.device.id"
    }
}
