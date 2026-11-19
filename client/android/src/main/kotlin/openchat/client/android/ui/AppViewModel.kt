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
import openchat.client.android.media.GalleryAccess
import openchat.client.android.media.GalleryAccessPolicy
import openchat.client.android.media.ImagePickOutcome
import openchat.client.android.media.ImageUploadQueue
import openchat.client.android.media.MediaGateway
import openchat.client.android.media.MediaSendPlanner
import openchat.client.android.media.OrderedImageSelection
import openchat.client.android.media.PickedImage
import openchat.client.android.media.PreparedImage
import openchat.client.android.media.UploadOutcome
import openchat.client.android.media.UploadState
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.MessageView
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
    data object Conversations : AppScreen
    data object Chat : AppScreen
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
    /** Conversation list page (keyset pagination; cursor is server-issued). */
    val conversations: UiState<List<ConversationSummary>>? = null,
    val conversationCursor: String? = null,
    val conversationHasMore: Boolean = false,
    val conversationsLoadingMore: Boolean = false,
    /** Currently open conversation and its history. */
    val chat: ConversationSummary? = null,
    val messages: UiState<List<MessageView>>? = null,
    val messageCursor: String? = null,
    val messageHasMore: Boolean = false,
    val messagesLoadingMore: Boolean = false,
    val chatReadSeq: Long? = null,
    val outgoing: List<OutgoingMessage> = emptyList(),
    val chatDraft: String = "",
    val sending: Boolean = false,
    val chatAction: UiState<String>? = null,
    /** Image outbox for the open conversation, in send order (T-P3-02). */
    val pickedImages: List<PickedImage> = emptyList(),
    /** Per-image upload state, keyed by [PickedImage.id]. */
    val imageUploads: Map<String, UploadState> = emptyMap(),
    val uploadingImages: Boolean = false,
    /** Inline gallery-permission / rejection notice; other features stay usable. */
    val pickerNotice: String? = null,
    val imageAction: UiState<String>? = null,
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

    /** Ordered image outbox; all ordering rules live in the tested pure class. */
    private val imageSelection = OrderedImageSelection()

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
            AppScreen.Conversations -> loadConversations()
            else -> Unit
        }
    }

    fun back(): AppScreen {
        val target = when (_state.value.screen) {
            AppScreen.ServerSelection -> AppScreen.ServerSelection
            AppScreen.Auth, AppScreen.Home -> AppScreen.ServerSelection
            AppScreen.Chat -> AppScreen.Conversations
            AppScreen.Conversations -> AppScreen.Home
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

    // ---------------------------------------------------------------- conversations / chat

    fun openConversations() {
        _state.update { it.copy(screen = AppScreen.Conversations) }
        loadConversations()
    }

    fun loadConversations(loadMore: Boolean = false) {
        val (server, token) = context() ?: return
        if (loadMore && (!_state.value.conversationHasMore || _state.value.conversationsLoadingMore)) return
        val existing = (_state.value.conversations as? UiState.Content)?.value.orEmpty()
        val cursor = if (loadMore) _state.value.conversationCursor else null
        _state.update {
            it.copy(
                conversations = if (loadMore) it.conversations else UiState.Loading,
                conversationsLoadingMore = loadMore,
            )
        }
        scope.launch {
            when (val result = api.conversations(server.baseUrl, token, cursor)) {
                is ApiResult.Success -> {
                    val merged = if (loadMore) {
                        mergeConversations(existing, result.value.value.items)
                    } else {
                        result.value.value.items
                    }
                    _state.update {
                        it.copy(
                            conversations = if (merged.isEmpty()) {
                                UiState.Empty
                            } else {
                                UiState.Content(merged)
                            },
                            conversationCursor = result.value.nextCursor,
                            conversationHasMore = result.value.hasMore,
                            conversationsLoadingMore = false,
                        )
                    }
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        conversations = if (loadMore) it.conversations else result.error.toUiState(),
                        conversationsLoadingMore = false,
                    )
                }
            }
        }
    }

    /** Open a conversation, load its newest page and advance the read cursor. */
    fun openChat(conversation: ConversationSummary) {
        _state.update {
            it.copy(
                screen = AppScreen.Chat,
                chat = conversation,
                messages = UiState.Loading,
                messageCursor = null,
                messageHasMore = false,
                chatReadSeq = conversation.readPosition?.lastReadSeq,
                outgoing = it.outgoing.filter { pending -> pending.conversationId == conversation.conversationId },
                chatDraft = "",
                chatAction = null,
                pickedImages = emptyList(),
                imageUploads = emptyMap(),
                uploadingImages = false,
                pickerNotice = null,
                imageAction = null,
            )
        }
        imageSelection.clear()
        loadMessages()
    }

    fun loadMessages(loadMore: Boolean = false) {
        val (server, token) = context() ?: return
        val conversation = _state.value.chat ?: return
        if (loadMore && (!_state.value.messageHasMore || _state.value.messagesLoadingMore)) return
        val existing = (_state.value.messages as? UiState.Content)?.value.orEmpty()
        val cursor = if (loadMore) _state.value.messageCursor else null
        _state.update {
            it.copy(
                messages = if (loadMore) it.messages else UiState.Loading,
                messagesLoadingMore = loadMore,
            )
        }
        scope.launch {
            when (val result = api.messages(server.baseUrl, token, conversation.conversationId, cursor)) {
                is ApiResult.Success -> {
                    val page = result.value.value
                    val merged = mergeHistory(if (loadMore) existing else emptyList(), page.items)
                    _state.update {
                        it.copy(
                            messages = if (merged.isEmpty()) UiState.Empty else UiState.Content(merged),
                            messageCursor = result.value.nextCursor,
                            messageHasMore = result.value.hasMore,
                            messagesLoadingMore = false,
                            // Confirmed outgoing rows disappear once the server page carries them.
                            outgoing = it.outgoing.filterNot { pending ->
                                pending.conversationId == conversation.conversationId &&
                                    pending.serverMessageId != null &&
                                    merged.any { message -> message.messageId == pending.serverMessageId }
                            },
                        )
                    }
                    if (!loadMore) markRead(conversation, merged)
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        messages = if (loadMore) it.messages else result.error.toUiState(),
                        messagesLoadingMore = false,
                    )
                }
            }
        }
    }

    /** Best-effort, monotonic read cursor. Failure never blocks reading. */
    private fun markRead(conversation: ConversationSummary, messages: List<MessageView>) {
        val (server, token) = context() ?: return
        val newest = messages.maxOfOrNull { it.serverSeq } ?: conversation.lastSeq ?: return
        val previous = _state.value.chatReadSeq
        val target = advanceReadPosition(previous, newest) ?: return
        if (previous != null && target <= previous) return
        _state.update { it.copy(chatReadSeq = target) }
        scope.launch {
            when (val result = api.markRead(server.baseUrl, token, conversation.conversationId, target, UuidV7.newId())) {
                is ApiResult.Success -> {
                    val confirmed = result.value
                    _state.update {
                        it.copy(
                            chatReadSeq = advanceReadPosition(it.chatReadSeq, confirmed.lastReadSeq),
                            conversations = (it.conversations as? UiState.Content)?.let { content ->
                                UiState.Content(
                                    content.value.map { summary ->
                                        if (summary.conversationId == confirmed.conversationId) {
                                            summary.copy(readPosition = confirmed, unreadCount = 0)
                                        } else {
                                            summary
                                        }
                                    },
                                )
                            } ?: it.conversations,
                            chat = it.chat?.let { open ->
                                if (open.conversationId == confirmed.conversationId) {
                                    open.copy(readPosition = confirmed, unreadCount = 0)
                                } else {
                                    open
                                }
                            },
                        )
                    }
                }
                is ApiResult.Failure -> Unit
            }
        }
    }

    fun editChatDraft(text: String) {
        _state.update { it.copy(chatDraft = text) }
    }

    fun sendMessage() {
        val (server, token) = context() ?: return
        val conversation = _state.value.chat ?: return
        val text = _state.value.chatDraft.trim()
        if (text.isEmpty()) {
            _state.update { it.copy(chatAction = UiState.Failure("消息内容不能为空")) }
            return
        }
        if (_state.value.sending) return
        val pending = OutgoingMessage(
            localId = UuidV7.newId(),
            conversationId = conversation.conversationId,
            content = text,
            idempotencyKey = UuidV7.newId(),
            delivery = OutgoingDelivery.SENDING,
        )
        _state.update {
            it.copy(outgoing = it.outgoing + pending, chatDraft = "", sending = true, chatAction = null)
        }
        deliver(server, token, pending)
    }

    /** Retry reuses the original idempotency key, so the server cannot double-insert. */
    fun retryMessage(localId: String) {
        val (server, token) = context() ?: return
        val pending = _state.value.outgoing.firstOrNull {
            it.localId == localId && it.delivery == OutgoingDelivery.FAILED
        } ?: return
        _state.update {
            it.copy(
                sending = true,
                outgoing = it.outgoing.map { row ->
                    if (row.localId == localId) row.copy(delivery = OutgoingDelivery.SENDING) else row
                },
            )
        }
        deliver(server, token, pending.copy(delivery = OutgoingDelivery.SENDING))
    }

    private fun deliver(server: ServerProfile, token: String, pending: OutgoingMessage) {
        scope.launch {
            val request = if (pending.mediaId != null) {
                // A media message carries the asset id and no body text (FR-MED-004).
                ConversationSendMessageRequest(mediaId = pending.mediaId)
            } else {
                ConversationSendMessageRequest(content = pending.content)
            }
            when (
                val result = api.sendMessage(
                    server.baseUrl,
                    token,
                    pending.conversationId,
                    request,
                    pending.idempotencyKey,
                )
            ) {
                is ApiResult.Success -> _state.update {
                    it.copy(
                        sending = false,
                        outgoing = it.outgoing.map { row ->
                            if (row.localId == pending.localId) {
                                row.copy(
                                    delivery = OutgoingDelivery.ACCEPTED,
                                    serverMessageId = result.value.messageId,
                                )
                            } else {
                                row
                            }
                        },
                        chatAction = UiState.Content(deliveryLabel(OutgoingDelivery.ACCEPTED)),
                    )
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        sending = false,
                        outgoing = it.outgoing.map { row ->
                            if (row.localId == pending.localId) {
                                row.copy(delivery = OutgoingDelivery.FAILED)
                            } else {
                                row
                            }
                        },
                        chatAction = result.error.toUiState(),
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- images (T-P3-02)

    /**
     * Gallery permission is advisory only: denial switches to the system photo
     * picker and shows a notice, but never disables chat or any other page
     * (AC-14).
     */
    fun onGalleryAccess(access: GalleryAccess) {
        val plan = GalleryAccessPolicy.plan(access)
        _state.update { it.copy(pickerNotice = plan.notice) }
    }

    /** Applies one picker callback; selection order is the send order. */
    fun applyImagePick(outcome: ImagePickOutcome) {
        if (outcome is ImagePickOutcome.PermissionDenied) {
            onGalleryAccess(GalleryAccess.DENIED)
            return
        }
        val applied = imageSelection.apply(outcome)
        val rejected = applied.rejections.map { it.message }.distinct()
        _state.update {
            it.copy(
                pickedImages = imageSelection.images,
                imageAction = when {
                    rejected.isNotEmpty() -> UiState.Failure(rejected.joinToString("；"))
                    applied.duplicates > 0 -> UiState.Content("已跳过 ${applied.duplicates} 张重复图片")
                    applied.added.isNotEmpty() ->
                        UiState.Content("已选择 ${imageSelection.size} 张图片，按顺序发送")
                    else -> it.imageAction
                },
            )
        }
    }

    fun removePickedImage(id: String) {
        if (imageSelection.remove(id)) syncImageSelection()
    }

    fun movePickedImageUp(id: String) {
        if (imageSelection.moveUp(id)) syncImageSelection()
    }

    fun movePickedImageDown(id: String) {
        if (imageSelection.moveDown(id)) syncImageSelection()
    }

    /** A file the intake layer refused (unsupported / too large / unreadable). */
    fun rejectPickedImage(message: String) {
        _state.update { it.copy(imageAction = UiState.Failure(message)) }
    }

    fun clearPickedImages() {
        imageSelection.clear()
        _state.update {
            it.copy(pickedImages = emptyList(), imageUploads = emptyMap(), imageAction = null)
        }
    }

    private fun syncImageSelection() {
        _state.update { it.copy(pickedImages = imageSelection.images) }
    }

    /**
     * Uploads the outbox strictly in order, then sends one media message per
     * image. Upload retries reuse the same idempotency key, so a retry cannot
     * create a duplicate asset.
     */
    fun sendPickedImages() {
        val (server, token) = context() ?: return
        val conversation = _state.value.chat ?: return
        if (_state.value.uploadingImages || _state.value.sending) return
        val prepared = imageSelection.images.mapNotNull { image ->
            val format = image.format ?: return@mapNotNull null
            PreparedImage(
                id = image.id,
                bytes = image.bytes,
                format = format,
                width = image.width,
                height = image.height,
            )
        }
        if (prepared.isEmpty()) {
            _state.update { it.copy(imageAction = UiState.Failure("请先选择图片")) }
            return
        }
        _state.update {
            it.copy(
                uploadingImages = true,
                imageAction = null,
                imageUploads = prepared.associate { image -> image.id to UploadState.Queued },
            )
        }
        scope.launch {
            val queue = ImageUploadQueue(
                gateway = object : MediaGateway {
                    override suspend fun requestUpload(
                        request: openchat.contracts.model.MediaUploadRequest,
                        idempotencyKey: String,
                    ) = api.requestMediaUpload(server.baseUrl, token, request, idempotencyKey)

                    override suspend fun uploadContent(
                        mediaId: String,
                        bytes: ByteArray,
                        idempotencyKey: String,
                    ) = api.uploadMediaContent(server.baseUrl, token, mediaId, bytes, idempotencyKey)
                },
                keyFactory = { id, phase -> "img-$id-$phase" },
                onState = { id, upload ->
                    _state.update { current ->
                        current.copy(imageUploads = current.imageUploads + (id to upload))
                    }
                },
            )
            val outcomes = queue.uploadAll(prepared)
            val steps = MediaSendPlanner.from(outcomes)
            var sendFailures = 0
            steps.forEach { step ->
                val pending = OutgoingMessage(
                    localId = UuidV7.newId(),
                    conversationId = conversation.conversationId,
                    content = "",
                    idempotencyKey = UuidV7.newId(),
                    delivery = OutgoingDelivery.SENDING,
                    mediaId = step.mediaId,
                )
                _state.update { it.copy(outgoing = it.outgoing + pending, sending = true) }
                when (
                    val sent = api.sendMessage(
                        server.baseUrl,
                        token,
                        conversation.conversationId,
                        step.toRequest(),
                        pending.idempotencyKey,
                    )
                ) {
                    is ApiResult.Success -> _state.update { current ->
                        current.copy(
                            sending = false,
                            outgoing = current.outgoing.map { row ->
                                if (row.localId == pending.localId) {
                                    row.copy(
                                        delivery = OutgoingDelivery.ACCEPTED,
                                        serverMessageId = sent.value.messageId,
                                    )
                                } else {
                                    row
                                }
                            },
                        )
                    }
                    is ApiResult.Failure -> {
                        sendFailures += 1
                        _state.update { current ->
                            current.copy(
                                sending = false,
                                outgoing = current.outgoing.map { row ->
                                    if (row.localId == pending.localId) {
                                        row.copy(delivery = OutgoingDelivery.FAILED)
                                    } else {
                                        row
                                    }
                                },
                            )
                        }
                    }
                }
            }
            // Images that became a message leave the outbox; failures stay for retry.
            val sentMediaIds = steps.map { it.mediaId }.toSet()
            outcomes.filterIsInstance<UploadOutcome.Success>()
                .filter { it.mediaId in sentMediaIds }
                .forEach { imageSelection.remove(it.id) }
            val failedCount = (prepared.size - steps.size) + sendFailures
            _state.update {
                it.copy(
                    uploadingImages = false,
                    sending = false,
                    pickedImages = imageSelection.images,
                    imageUploads = it.imageUploads.filterKeys { key ->
                        imageSelection.images.any { image -> image.id == key }
                    },
                    imageAction = if (failedCount > 0) {
                        UiState.Failure("$failedCount 张图片未发送成功，可重试")
                    } else {
                        UiState.Content("已发送 ${steps.size} 张图片")
                    },
                )
            }
            if (steps.isNotEmpty()) loadMessages()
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
                conversations = null,
                chat = null,
                messages = null,
                outgoing = emptyList(),
                chatDraft = "",
                chatAction = null,
                chatReadSeq = null,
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
                conversations = null,
                chat = null,
                messages = null,
                outgoing = emptyList(),
                chatDraft = "",
                chatAction = null,
                chatReadSeq = null,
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
