package openchat.client.android.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.client.android.core.DuplicateSubmitBlocked
import openchat.client.android.core.SubmitGuard
import openchat.client.android.core.UiState
import openchat.client.android.core.UuidV7
import openchat.client.android.core.toUiState
import openchat.client.android.data.AccountGateway
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.AuthGateway
import openchat.client.android.data.ConversationFeedGateway
import openchat.client.android.data.DraftStore
import openchat.client.android.data.GroupGateway
import openchat.client.android.data.HttpAccountGateway
import openchat.client.android.data.HttpAuthGateway
import openchat.client.android.data.HttpConversationFeedGateway
import openchat.client.android.data.HttpGroupGateway
import openchat.client.android.data.HttpMediaReadGateway
import openchat.client.android.data.HttpMessageHistoryGateway
import openchat.client.android.data.HttpMessageSendGateway
import openchat.client.android.data.HttpMomentFeedGateway
import openchat.client.android.data.HttpMomentGateway
import openchat.client.android.data.HttpPersonalSpaceGateway
import openchat.client.android.data.HttpProfileGateway
import openchat.client.android.data.HttpRelationGateway
import openchat.client.android.data.HttpServerCheckGateway
import openchat.client.android.data.KeyValueStore
import openchat.client.android.data.MediaReadGateway
import openchat.client.android.data.MessageHistoryGateway
import openchat.client.android.data.MessageSendGateway
import openchat.client.android.data.MomentDraftMemory
import openchat.client.android.data.ProfileGateway
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.MomentFeedGateway
import openchat.client.android.data.MomentGateway
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.PersonalSpaceGateway
import openchat.client.android.data.ProfileDraft
import openchat.client.android.data.Registry
import openchat.client.android.data.RelationGateway
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerCheckGateway
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.client.android.data.putStringBestEffort
import openchat.client.android.media.GalleryAccess
import openchat.client.android.media.GalleryAccessPolicy
import openchat.client.android.media.HttpMediaGateway
import openchat.client.android.media.ImagePickOutcome
import openchat.client.android.media.ImageUploadQueue
import openchat.client.android.media.MediaGateway
import openchat.client.android.media.MediaSendPlanner
import openchat.client.android.media.OrderedImageSelection
import openchat.client.android.media.PreparedImage
import openchat.client.android.media.PickedImage
import openchat.client.android.media.MicrophoneAccess
import openchat.client.android.media.MicrophoneAccessPolicy
import openchat.client.android.media.RecordedVoice
import openchat.client.android.media.UploadOutcome
import openchat.client.android.media.UploadState
import openchat.client.android.media.VoiceClipCache
import openchat.client.android.media.VoiceFailure
import openchat.client.android.media.VoicePlaybackController
import openchat.client.android.media.VoicePlaybackState
import openchat.client.android.media.VoicePlayerPort
import openchat.client.android.media.VoiceRecorderMachine
import openchat.client.android.media.VoiceRecorderPort
import openchat.client.android.media.VoiceRecordingState
import openchat.client.android.media.VoiceUploadOutcome
import openchat.client.android.media.VoiceUploader
import openchat.client.android.moments.MomentAudienceChoice
import openchat.client.android.moments.MomentComposerError
import openchat.client.android.moments.MomentComposerState
import openchat.client.android.moments.MomentFeed
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.MessageView
import openchat.contracts.model.ReadPosition
import openchat.contracts.model.MomentAudienceScope
import openchat.contracts.model.MomentView
import openchat.contracts.model.RelationRequestCreateRequest
import openchat.contracts.model.RelationView
import openchat.contracts.model.ServerMetadata
import openchat.contracts.model.UpdateAccountProfileRequest
import openchat.contracts.model.AccountDeletionRequest
import openchat.contracts.model.AccountDeletionView
import openchat.contracts.model.AccountStatusView
import openchat.contracts.model.GroupCreateRequest
import openchat.contracts.model.GroupInviteAcceptRequest
import openchat.contracts.model.GroupInviteRequest
import openchat.contracts.model.GroupMemberView
import openchat.contracts.model.GroupRenameRequest
import openchat.contracts.model.GroupRole
import openchat.contracts.model.GroupRoleChangeRequest
import openchat.contracts.model.GroupView
import openchat.contracts.model.UpdateAccountStatusRequest
import openchat.client.android.account.AccountDeletionConsole
import openchat.client.android.account.AccountStatusConsole
import openchat.client.android.account.DeletionFlow
import openchat.client.android.account.DeletionFlowState
import openchat.client.android.account.PresenceChoice
import openchat.client.android.data.ModePreferences
import openchat.client.android.groups.GroupConsole
import openchat.client.android.mode.AppRunMode
import openchat.client.android.mode.LoopbackEndpoint
import openchat.client.android.mode.ModeInitStatus
import openchat.client.android.mode.ModeRuntime
import openchat.client.android.mode.RunModePlan
import openchat.client.android.mode.plan

/** Top-level destinations. The back stack is deliberately flat for this task. */
sealed interface AppScreen {
    /** Startup page: choose client / server / combined mode (spec 9.2). */
    data object ModeSelection : AppScreen

    /** Phone-server management page: state, address, port, scope, last status. */
    data object ServerHost : AppScreen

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
    data object Moments : AppScreen
    data object MomentDetail : AppScreen
    data object MomentComposer : AppScreen
    data object PersonalSpace : AppScreen

    /** Display-only theme settings (T-P5-07 / spec 10.8). */
    data object Theme : AppScreen

    /** Group list and one group's management page (T-P6-10 / FR-GRP-003). */
    data object Groups : AppScreen
    data object GroupManagement : AppScreen

    /** Account presence and account deletion pages (T-P6-10 / FR-STS-001..004). */
    data object AccountStatus : AppScreen
    data object AccountDeletion : AppScreen
}

/**
 * One immutable snapshot rendered by every screen. Each page carries a
 * [UiState] so the six appendix-G states are reachable without fallback
 * blank screens.
 */
data class AppState(
    val screen: AppScreen = AppScreen.ModeSelection,
    /** Run-mode plan for this process (T-P7-03 / spec C31, C34). */
    val runModePlan: RunModePlan = AppRunMode.CLIENT_ONLY.plan(),
    /**
     * Whether this process has successfully started (or restarted) the local server.
     *
     * D-A-478: [runModePlan] is seeded from the persisted preference on cold start, but
     * no server is started in that constructor path. Only a confirmed start may be
     * reported as a listening state (AC-24).
     */
    val localServerRunning: Boolean = false,
    val modeInit: ModeInitStatus = ModeInitStatus.IDLE,
    val modeMetadata: ServerMetadata? = null,
    val modeMessage: UiState<String>? = null,
    /**
     * The exact service-failure page currently shown, if any.
     *
     * D-A-496: only the message the service itself published may be superseded by a
     * later successful bind; a probe failure while the service keeps listening must
     * stand. D-A-506: this lives in [AppState] so the "is the plan still serving"
     * guard and every related write commit as one atomic update, never check-then-act
     * across the collector and UI threads.
     */
    val serviceFailureMessage: String? = null,
    /** Last status persisted by the previous run ("查看上次状态", spec 9.2). */
    val lastModeStatus: String? = null,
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
    /** Voice recording state machine snapshot (T-P3-03, FR-AUD-001). */
    val voice: VoiceRecordingState = VoiceRecordingState.Idle,
    val voiceUpload: UploadState? = null,
    val voiceSending: Boolean = false,
    /** Inline microphone-permission notice; denial disables recording only. */
    val microphoneNotice: String? = null,
    val voiceAction: UiState<String>? = null,
    /** Playback of at most one voice clip; the controller enforces that. */
    val voicePlayback: VoicePlaybackState = VoicePlaybackState.Idle,
    /** Durations learned locally or from media metadata, keyed by media_id. */
    val voiceDurations: Map<String, Long> = emptyMap(),
    /** Moments feed (T-P4-06, FR-MOM-004); keyset pagination via envelope meta. */
    val moments: UiState<List<MomentView>>? = null,
    val momentCursor: String? = null,
    val momentHasMore: Boolean = false,
    val momentsLoadingMore: Boolean = false,
    /** Single-moment detail page (FR-MOM-013). */
    val openedMoment: UiState<MomentView>? = null,
    /** Where the detail page returns to (feed or personal space). */
    val momentDetailParent: AppScreen = AppScreen.Moments,
    /** Composer state: content, ordered image ids and audience choice. */
    val composer: MomentComposerState = MomentComposerState(),
    val composerBusy: Boolean = false,
    val composerError: String? = null,
    val composerNotice: UiState<String>? = null,
    /** Personal space of one account (FR-MOM-005). */
    val personalSpaceAccountId: String? = null,
    val personalSpace: UiState<List<MomentView>>? = null,
    val personalSpaceCursor: String? = null,
    val personalSpaceHasMore: Boolean = false,
    val personalSpaceLoadingMore: Boolean = false,
    val momentAction: UiState<String>? = null,
    /** Group list (FR-GRP-003) and the currently opened group's management page. */
    val groups: UiState<List<GroupView>>? = null,
    val openedGroup: UiState<GroupView>? = null,
    val groupMembers: UiState<List<GroupMemberView>>? = null,
    val groupIncludeInactive: Boolean = false,
    val groupBusy: Boolean = false,
    val groupAction: UiState<String>? = null,
    val groupRenameDraft: String = "",
    val groupInviteDraft: String = "",
    /** Conversation id typed on the group list to accept an invite (FR-GRP-008). */
    val groupJoinDraft: String = "",
    /** New-group form on the group list (POST /groups). */
    val groupNewNameDraft: String = "",
    val groupNewMembersDraft: String = "",
    /** Account presence page (FR-STS-001 / 002). */
    val accountStatus: UiState<AccountStatusView>? = null,
    val accountStatusBusy: Boolean = false,
    /** Account deletion page; the flow holds the one-time confirmation token. */
    val accountDeletion: UiState<AccountDeletionView>? = null,
    val deletionFlow: DeletionFlowState = DeletionFlowState.Idle,
    val deletionBusy: Boolean = false,
    val deletionAction: UiState<String>? = null,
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
    private val momentDrafts: MomentDraftStore,
    private val scope: CoroutineScope,
    /** Platform recorder; null in JVM tests, recording then reports unavailable. */
    private val voiceRecorder: VoiceRecorderPort? = null,
    /** Platform player; null means playback reports a clear failure. */
    private val voicePlayer: VoicePlayerPort? = null,
    /** Device-level mode choice; null in tests that do not exercise the mode pages. */
    private val modePreferences: ModePreferences? = null,
    /** Foreground-service seam; null means the mode page cannot start a local server. */
    private val modeRuntime: ModeRuntime? = null,
    /**
     * Binds the registered media routes to a server + session (D-A-360). The
     * default is the production HTTP binding; tests inject a gateway they can
     * block, so upload cancellation is observable without a network.
     */
    private val mediaGatewayFactory: (ServerProfile, String) -> MediaGateway =
        { server, token -> HttpMediaGateway(api, server.baseUrl, token) },
    /**
     * Message-history routes (D-A-361). Defaults to the production HTTP binding;
     * tests inject one that can hold a page open to prove a stale response is
     * never applied to the conversation the user has since opened.
     */
    private val messageHistory: MessageHistoryGateway = HttpMessageHistoryGateway(api),
    /**
     * Paged list routes (D-A-362). Defaults to the production HTTP binding; tests
     * inject a gateway they can hold open to prove a late page from the previous
     * account, or from an older refresh, is never applied to the current list.
     */
    private val conversationFeed: ConversationFeedGateway = HttpConversationFeedGateway(api),
    private val momentFeed: MomentFeedGateway = HttpMomentFeedGateway(api),
    /**
     * Relation-list route (D-A-363). Defaults to the production HTTP binding;
     * tests inject a gateway they can hold open to prove a late relation list
     * from the previous account, or from an older refresh, is never applied to
     * the current account.
     */
    private val relationFeed: RelationGateway = HttpRelationGateway(api),
    /**
     * Self-profile route (D-A-365). Defaults to the production HTTP binding;
     * tests inject one they can hold open to prove a late profile from the
     * previous account, or from an older refresh, is never applied.
     */
    private val profileFeed: ProfileGateway = HttpProfileGateway(api),
    /**
     * Personal-space read route (D-A-366, review handoff SUGGESTION-2). Defaults
     * to the production HTTP binding; tests inject a gateway they can hold open
     * to prove a late page from the previous account or target is never applied,
     * and that switching accounts drops the previous target context.
     */
    private val personalSpaceFeed: PersonalSpaceGateway = HttpPersonalSpaceGateway(api),
    /**
     * Moment detail and mutation routes (D-A-367, review handoff SUGGESTION-1).
     * Defaults to the production HTTP binding; tests inject a gateway they can
     * hold open to prove a late detail, audience, publish or delete result from
     * the previous account (or an older detail read) is never applied to the
     * current account's feed or detail page.
     */
    private val momentActions: MomentGateway = HttpMomentGateway(api),
    /**
     * Send-message route (D-A-368). Defaults to the production HTTP binding;
     * tests inject a gateway they can hold open to prove a late send result for
     * a conversation the user has since left (or an account they have since
     * switched away from) never flaps the new chat's `sending` flag or shows a
     * delivery banner in it.
     */
    private val messageSender: MessageSendGateway = HttpMessageSendGateway(api),
    /**
     * Group list, detail and mutation routes (D-A-369). Defaults to the
     * production HTTP binding; tests inject a gateway they can hold open to
     * prove a late group read or mutation from the previous account, or from a
     * group the user has since left, never writes into the current group UI.
     */
    private val groupActions: GroupGateway = HttpGroupGateway(api),
    /**
     * Presence and deletion routes (D-A-371). Defaults to the production HTTP
     * binding; tests inject a gateway they can hold open to prove a late
     * presence read or deletion mutation from the previous account never
     * writes into the account now signed in.
     */
    private val accountActions: AccountGateway = HttpAccountGateway(api),
    /**
     * Read-only media routes used by voice playback (D-A-373). Defaults to the
     * production HTTP binding; tests inject a gateway they can hold open to
     * prove a late failure from a clip the user has since replaced (or from an
     * account they have since switched away from) never writes into the clip
     * now playing.
     */
    private val mediaReader: MediaReadGateway = HttpMediaReadGateway(api),
    /**
     * Server metadata probe used by [addServer] (D-A-374). Defaults to the
     * production HTTP binding; tests inject one they can hold open to prove a
     * superseded probe never drags the UI back to the auth page.
     */
    private val serverChecks: ServerCheckGateway = HttpServerCheckGateway(api),
    /**
     * Human login / registration routes (D-A-376). Defaults to the production
     * HTTP binding; tests inject a gateway they can hold open to prove a late
     * success cannot register an account, activate a session or take over the
     * home screen for a server the user has since abandoned, and a late
     * failure cannot overwrite the newer attempt's success.
     */
    private val auth: AuthGateway = HttpAuthGateway(api),
) {
    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val profileSubmit = SubmitGuard()

    /** Monotonic id of the newest add-server probe (D-A-374). */
    private var serverCheckToken = 0

    /**
     * Monotonic id of the newest run-mode loopback probe (D-A-377). A result
     * may only select the loopback server and report READY while it is still
     * the newest probe; after a mode change or a stop request a late success
     * would revive a server the user has already given up, and a late failure
     * would overwrite the newer mode's state.
     */
    private var modeProbeToken = 0

    /**
     * Exact message produced by the service's start-failure signal (D-A-496). A retry
     * started from the ongoing notification never passes through [selectMode], so the
     * "starting" reset cannot clear the failure page. When the service later reports a
     * bound listener, only this remembered message describes the superseded attempt;
     * probe failures (D-A-491) and stop failures (D-A-470) are left untouched.
     *
     * D-A-506: stored in [AppState.serviceFailureMessage] rather than a bare field so
     * every guard/write pair below is one atomic state transition.
     */

    /**
     * Monotonic id of the newest login / registration attempt (D-A-376). An
     * auth response may register the account, activate the session, open the
     * live connection and take over the screen only if it is still the newest
     * attempt *and* its server is still the selected one; otherwise a late
     * success would sign the user into a server they have since abandoned, or
     * sign them back in after they ended the session.
     */
    private var authToken = 0

    /** Ordered image outbox; all ordering rules live in the tested pure class. */
    private val imageSelection = OrderedImageSelection()

    /** Voice take in progress; the machine owns all limits (T-P3-03). */
    private val voiceMachine = VoiceRecorderMachine()
    private val voicePlayback = VoicePlaybackController()
    /**
     * Serialises voice-playback transitions, player start/stop and stale-callback
     * checks across the main thread (user controls / account switch) and IO
     * download coroutines (D-A-522, same family as D-A-518's [voiceCaptureLock]).
     */
    private val voicePlaybackLock = Any()
    private var voiceTickJob: Job? = null
    /**
     * Serialises every mutation of one recording lifecycle (D-A-518). The 60 s
     * limit is detected on the tick coroutine (IO), while stop / cancel / the
     * account switch run on the main thread; the machine, the recorder port and
     * the take fields are not thread-safe on their own. A second finalize must
     * never consume the recorder again, and a stale limit must not touch the
     * next take.
     */
    private val voiceCaptureLock = Any()
    /** Newest take; a limit detection carrying an older token is ignored. */
    private var voiceCaptureToken = 0
    /**
     * Monotonic id of the newest voice-playback start (D-A-373). A media
     * metadata / content response is applied only if it still belongs to the
     * newest start, the requesting account is still active, and the clip is
     * still the one being played; otherwise a late failure from a replaced
     * clip would poison the clip now playing.
     */
    @Volatile
    private var voicePlaybackToken = 0
    /**
     * In-flight media send batches. A batch uploads on an IO coroutine, while a
     * conversation or account switch happens on the main thread; without a
     * handle the old batch keeps uploading and sends to the old conversation
     * (or, after a switch, writes into the new account's state) — D-A-360.
     */
    private var imageUploadJob: Job? = null
    private var voiceUploadJob: Job? = null
    /**
     * Monotonic id of the newest message-page request (D-A-361). A response is
     * applied only if it is still the newest request *and* the open conversation
     * is still the one it was fetched for; otherwise a slow page from the
     * previous chat would overwrite the current chat's history, cursor and read
     * position.
     */
    private var messageLoadToken = 0
    /**
     * Monotonic ids of the newest conversation-list / moments-feed request
     * (D-A-362). A response is applied only if it is still the newest request
     * *and* the active account is the one it was fetched for; otherwise a slow
     * page from the previous account would fill the new account's list, and an
     * older refresh could overwrite a newer one together with its cursor.
     */
    private var conversationLoadToken = 0
    private var momentLoadToken = 0
    /**
     * Monotonic id of the newest relation-list request (D-A-363). A response is
     * applied only if it is still the newest request *and* the active account is
     * the one it was fetched for; otherwise a slow relation list from the
     * previous account would fill the next account's list, and an older refresh
     * could overwrite a newer one.
     */
    private var relationLoadToken = 0
    /**
     * Monotonic id of the newest relation *action* (D-A-364). A send/accept result
     * is written to [AppState.relationAction] only if it is still the newest action
     * *and* the active account is the one it was started for; otherwise a late
     * banner from the previous account would appear in the next account's UI and
     * an accept could trigger a relation refresh the user never asked for.
     */
    private var relationActionToken = 0
    /**
     * Monotonic id of the newest profile refresh (D-A-365). The self-profile
     * belongs to one account; a late response from the previous account must not
     * overwrite the next account's profile (a cross-account leak of name/avatar/
     * signature), and an older refresh must not overwrite a newer one.
     */
    private var profileLoadToken = 0
    /**
     * Monotonic id of the newest profile save (D-A-372). A save started under
     * one account must not write its result into the account signed in
     * afterwards (nor clear that account's draft or leave the editor page).
     */
    private var profileSubmitToken = 0
    /**
     * Monotonic id of the newest personal-space page request (D-A-366). A page
     * belongs to one account *and* one target account; a late response from the
     * previous account, or from a target the user has already left, must not be
     * applied to the current personal space (nor revive its cursor).
     */
    private var personalSpaceLoadToken = 0
    /**
     * Monotonic ids of the newest moment-detail read and the newest moment
     * mutation (D-A-367, review handoff SUGGESTION-1). `moments` and
     * `openedMoment` are account-level state: a late detail, audience, publish
     * or delete result from the previous account must not write into the next
     * account's feed or detail page, and an older detail read must not overwrite
     * a newer one. [momentDetailTargetId] records which moment the newest detail
     * read was for, so a late read cannot replace a detail the user has since
     * opened on the same account.
     */
    private var momentDetailLoadToken = 0
    private var momentMutationToken = 0
    private var momentDetailTargetId: String? = null
    /**
     * Monotonic ids of the newest group-list read, group-detail read and group
     * mutation (D-A-369). Group state is account-level and the detail page is
     * also group-level: a late response from the previous account must not fill
     * the next account's list or detail page, an older detail read must not
     * overwrite a newer one, and a mutation for a group the user has since left
     * must not close or banner the group they are now looking at.
     */
    private var groupListLoadToken = 0
    private var groupDetailLoadToken = 0
    private var groupMutationToken = 0
    /** Which group the newest detail read targeted (D-A-369). */
    private var groupDetailTargetId: String? = null
    private var voiceTakeId: String? = null
    private var voiceTakeBytes: ByteArray? = null
    /**
     * Bytes of clips recorded or downloaded on this device, keyed by media_id.
     * Bounded (D-A-343, NIT-5): at most [VOICE_CLIP_CACHE_LIMIT] clips, least
     * recently used evicted first, so a long session cannot grow without limit.
     * All access goes through [VoiceClipCache]'s lock because IO coroutines and
     * the main thread touch it concurrently (D-A-347, SUGGESTION-3).
     */
    private val voiceClips = VoiceClipCache(VOICE_CLIP_CACHE_LIMIT)

    /**
     * Stable idempotency keys for the composer: a retry after a network error
     * must return the first result instead of publishing twice. Editing any
     * composer field starts a new intent and therefore a new key.
     */
    private var momentPublishKey: String? = null
    private var momentDraftKey: String? = null
    private var momentAudienceKey: String? = null

    /** True once the user typed in the composer; an in-flight draft fetch must not clobber it. */
    private var composerLocalEdited = false

    /**
     * D-A-370: the composer reads and saves its server draft asynchronously.
     * A result from an older open, or from the account the user has since left,
     * must not write into the composer now on screen.
     */
    private var composerDraftLoadToken = 0
    private var composerSaveToken = 0

    /**
     * D-A-371: presence and deletion are account state. A read or mutation
     * started for the account the user has since left must not write its
     * result into the account now signed in.
     */
    private var accountStatusLoadToken = 0
    private var accountStatusMutationToken = 0
    private var accountDeletionLoadToken = 0
    private var accountDeletionMutationToken = 0

    /** Cancels in-flight media batches when leaving a conversation or account (D-A-360). */
    private fun cancelMediaSendJobs() {
        imageUploadJob?.cancel()
        imageUploadJob = null
        voiceUploadJob?.cancel()
        voiceUploadJob = null
    }

    /**
     * D-A-418: a media batch adds its SENDING row before awaiting sendMessage.
     * Cancelling the batch at that suspension point skips both the success and
     * failure branches, leaving a row that no path can confirm, retry or clear
     * (`loadMessages` only drops confirmed rows, `retryMessage` only accepts
     * FAILED). Mark it FAILED so the existing retry can resend it under the
     * same idempotency key.
     */
    private fun markOutgoingFailed(localId: String) {
        _state.update { current ->
            current.copy(
                outgoing = current.outgoing.map { row ->
                    if (row.localId == localId) row.copy(delivery = OutgoingDelivery.FAILED) else row
                },
            )
        }
    }

    /**
     * D-A-413: navigating away from the chat abandons an in-flight recording.
     * `openChat` / `resetTransientState` already release the microphone when the
     * conversation or account changes, but `back()` / `go()` only swapped the
     * screen: the tick job kept running and the recorder stayed open on a screen
     * with no recording controls, then stored a take the user could not see.
     */
    private fun abandonVoiceCaptureIfLeavingChat(target: AppScreen) {
        if (_state.value.screen != AppScreen.Chat || target == AppScreen.Chat) return
        // D-A-415: playback belongs to the chat screen as well. Leaving it with
        // the player still running would keep audio going on a page that has no
        // pause / stop control, so stop it before the screen changes.
        val playback = _state.value.voicePlayback
        if (playback is VoicePlaybackState.Playing || playback is VoicePlaybackState.Paused) {
            stopVoicePlayback()
        }
        // D-A-416: a media send batch is conversation-scoped (D-A-360), so leaving
        // the chat is leaving its conversation. Without this, a voice / image
        // batch keeps uploading and sending into a chat the user no longer sees:
        // success and failure text land in voiceAction / imageAction on a screen
        // that cannot show them, and `sending` / `voiceSending` stay raised off
        // screen. openChat and resetTransientState already cancel here.
        cancelMediaSendJobs()
        _state.update {
            it.copy(
                uploadingImages = false,
                sending = false,
                voiceSending = false,
                voiceUpload = null,
            )
        }
        val voiceState = _state.value.voice
        synchronized(voiceCaptureLock) {
            // D-A-518: a limit finalize may be inside the recorder right now; the
            // leaving chat must wait for it and then invalidate its token.
            voiceCaptureToken++
            if (voiceState !is VoiceRecordingState.Recording) {
                // D-A-417: a stopped but unsent take (Ready / Failure / TooShort) is
                // unreachable once the chat screen is gone — Chat is only entered
                // through openChat, which discards it. Drop the cached audio bytes
                // now instead of holding private recording data until the next
                // conversation or account change (D-A-413 left this half open).
                if (voiceState is VoiceRecordingState.Idle) return
                voiceMachine.reset()
                voiceTakeId = null
                voiceTakeBytes = null
                _state.update { it.copy(voice = VoiceRecordingState.Idle) }
                return
            }
            voiceTickJob?.cancel()
            voiceTickJob = null
            voiceRecorder?.cancel()
            voiceMachine.reset()
            voiceTakeId = null
            voiceTakeBytes = null
            _state.update {
                it.copy(
                    voice = VoiceRecordingState.Idle,
                    voiceUpload = null,
                    microphoneNotice = null,
                )
            }
        }
    }

    /**
     * Drop everything tied to the account currently in use (D-A-343, code review
     * BLOCKER-1). Recording keeps the microphone open, the tick job keeps firing
     * after the switch, image outboxes and unpublished moment drafts are private
     * to one account, and the clip cache would otherwise stay visible to the next
     * account. Called by [signOut] before any network/storage work (so a slow
     * sign-out cannot leave the mic recording) and by [switchAccount] once the
     * target server is known to exist — a rejected switch must not destroy the
     * still-active account's recording or draft (D-A-347, SUGGESTION-2).
     */
    private fun resetTransientState() {
        // Invalidate paged-list requests started for the account being left, so
        // their late responses cannot refill the next account's lists (D-A-362).
        conversationLoadToken++
        // D-A-381: the open chat is cleared by both callers, so a late message
        // page is already dropped by its conversation guard today; invalidating
        // the token here keeps every page token in one reset cluster, so a
        // future caller that keeps a chat across a switch cannot receive the
        // previous account's page.
        messageLoadToken++
        momentLoadToken++
        relationLoadToken++
        relationActionToken++
        profileLoadToken++
        profileSubmitToken++
        // D-A-380: a profile save still in flight for the account being left must
        // not keep the submit guard closed for the next account. The stale
        // coroutine's finally only releases a guard it still owns (token check),
        // so this release can never double-unlock the new account's save.
        profileSubmit.end()
        personalSpaceLoadToken++
        // D-A-367: invalidate in-flight moment detail reads and mutations, and
        // forget which detail the newest read targeted.
        momentDetailLoadToken++
        momentMutationToken++
        momentDetailTargetId = null
        // D-A-369: invalidate in-flight group reads and mutations; group state
        // belongs to the account being left.
        groupListLoadToken++
        groupDetailLoadToken++
        groupMutationToken++
        groupDetailTargetId = null
        // D-A-370: invalidate in-flight composer draft reads/saves; a draft
        // belongs to the account being left.
        composerDraftLoadToken++
        composerSaveToken++
        // D-A-375: an add-server probe started for the account being left must
        // not re-open the auth page for the next account.
        serverCheckToken++
        // D-A-378: a loopback probe started before sign-out / an account switch
        // must not re-select the loopback server afterwards.
        modeProbeToken++
        // D-A-376: a login / registration attempt started before sign-out or
        // an account switch must not activate its account afterwards.
        authToken++
        // D-A-371: presence / deletion state belongs to the account being left.
        accountStatusLoadToken++
        accountStatusMutationToken++
        accountDeletionLoadToken++
        accountDeletionMutationToken++
        cancelMediaSendJobs()
        voiceTickJob?.cancel()
        voiceTickJob = null
        synchronized(voiceCaptureLock) {
            // D-A-518: an in-flight limit finalize owns the recorder; the switch
            // must wait for it, then drop the take it may have produced.
            voiceCaptureToken++
            voiceRecorder?.cancel()
            voiceMachine.reset()
            voiceTakeId = null
            voiceTakeBytes = null
        }
        synchronized(voicePlaybackLock) {
            // D-A-373 / D-A-522: playback state, player control and in-flight
            // download writebacks share one monitor so an account switch waits
            // for any in-flight startPlayer before stopping the player and
            // clearing cached clips / durations.
            voicePlaybackToken++
            voicePlayer?.stop()
            voicePlayback.stop()
            voiceClips.clear()
            _state.update {
                it.copy(
                    voicePlayback = VoicePlaybackState.Idle,
                    voiceDurations = emptyMap(),
                )
            }
        }
        imageSelection.clear()
        momentPublishKey = null
        momentDraftKey = null
        momentAudienceKey = null
        composerLocalEdited = false
        deletionFlow.reset()
        _state.update {
            it.copy(
                pickedImages = emptyList(),
                imageUploads = emptyMap(),
                uploadingImages = false,
                sending = false,
                pickerNotice = null,
                imageAction = null,
                voice = VoiceRecordingState.Idle,
                voiceUpload = null,
                voiceSending = false,
                microphoneNotice = null,
                voiceAction = null,
                voicePlayback = VoicePlaybackState.Idle,
                voiceDurations = emptyMap(),
                composer = MomentComposerState(),
                composerBusy = false,
                composerError = null,
                composerNotice = null,
                momentAction = null,
                relationAction = null,
                // D-A-366: a stale target context must not survive the
                // account switch — otherwise "load more" would combine the
                // next account's token with the previous target's accountId.
                personalSpace = null,
                personalSpaceAccountId = null,
                personalSpaceCursor = null,
                personalSpaceHasMore = false,
                personalSpaceLoadingMore = false,
                // D-A-367: moments / opened moment belong to the account being
                // left; their late responses are invalidated by the token bump.
                moments = null,
                openedMoment = null,
                // D-A-507: the paged lists belong to the account being left, and so do
                // their cursor / has-more / in-flight flags. Clearing only the visible
                // list left a previous account's cursor able to page the next account
                // (and a dropped in-flight response could leave "加载中" stuck).
                conversationCursor = null,
                conversationHasMore = false,
                conversationsLoadingMore = false,
                messageCursor = null,
                messageHasMore = false,
                messagesLoadingMore = false,
                momentCursor = null,
                momentHasMore = false,
                momentsLoadingMore = false,
                // D-A-369: group list / detail belong to the account being left.
                groups = null,
                openedGroup = null,
                groupMembers = null,
                groupBusy = false,
                groupAction = null,
                // D-A-507: group-form drafts and the inactive-member filter are
                // account-level text. Left in place they would appear — and be sent —
                // under the next account on a shared device.
                groupIncludeInactive = false,
                groupRenameDraft = "",
                groupInviteDraft = "",
                groupJoinDraft = "",
                groupNewNameDraft = "",
                groupNewMembersDraft = "",
                // D-A-505: the login banner shows `auth` on the auth screen, so a
                // successful login left in this account-level field would print
                // the previous account's key / display name / username on a
                // shared device after sign-out or switch.
                auth = null,
                // D-A-371: presence / deletion belong to the account being left.
                accountStatus = null,
                accountStatusBusy = false,
                accountDeletion = null,
                deletionBusy = false,
                deletionAction = null,
                deletionFlow = DeletionFlowState.Idle,
            )
        }
    }

    init {
        refreshServers()
        _state.update {
            it.copy(
                runModePlan = (modePreferences?.mode?.value ?: AppRunMode.CLIENT_ONLY).plan(),
                lastModeStatus = modePreferences?.lastStatus(),
            )
        }
        // D-A-483: the service is the only authority on whether a listener is bound.
        // Following its live fact retracts the address after the notification STOP or a
        // service-side bind failure, neither of which passes through this view model.
        modeRuntime?.localServerRunning?.let { live ->
            scope.launch {
                live.collect { running ->
                    if (running) {
                        // D-A-496: a retry issued from the notification bypasses
                        // selectMode, so a successful bind must also clear the failure
                        // page the service itself asked us to show. Only the exact
                        // message published by the failure stream is superseded; a
                        // probe failure with a live listener (D-A-491) still stands.
                        // D-A-506: decide and clear inside one update. The previous
                        // form remembered the stale message outside the state and then
                        // cleared it only if its own side-effecting lambda ran, which a
                        // CAS retry makes non-idempotent and which can clear the memory
                        // without clearing the page (or vice versa).
                        _state.update { state ->
                            val stale = state.serviceFailureMessage
                            val current = state.modeMessage
                            if (stale != null && current is UiState.Failure && current.message == stale) {
                                state.copy(
                                    localServerRunning = true,
                                    modeInit = ModeInitStatus.IDLE,
                                    modeMessage = null,
                                    serviceFailureMessage = null,
                                )
                            } else {
                                state.copy(localServerRunning = true)
                            }
                        }
                    } else {
                        _state.update { it.copy(localServerRunning = false) }
                    }
                }
            }
        }
        // D-A-494: SERVER_ONLY never runs the loopback probe, so a service-side bind
        // failure left this view model in STARTING forever and only the notification
        // named the failure. Follow the service's published reason instead.
        modeRuntime?.localServerFailure?.let { failures ->
            scope.launch {
                failures.collect { reason ->
                    if (reason != null) {
                        val message = "手机服务器启动失败：$reason"
                        // D-A-498 / D-A-506: a start attempt can fail on the service side
                        // just as the user switches to client-only. The stop that switch
                        // issues clears the service flow, but an already-dispatched reason
                        // may still be delivered after the plan no longer starts a server.
                        // The guard and every write it protects commit in one update, so a
                        // concurrent selectMode cannot slip between "plan still serves"
                        // and "paint the failure page". `applied` is reset per CAS attempt
                        // so a retry never reports a write it did not make.
                        var applied = false
                        _state.update { state ->
                            applied = false
                            if (state.runModePlan.startsLocalServer) {
                                applied = true
                                state.copy(
                                    modeInit = ModeInitStatus.FAILED,
                                    modeMessage = UiState.Failure(message),
                                    lastModeStatus = message,
                                    serviceFailureMessage = message,
                                )
                            } else {
                                state
                            }
                        }
                        if (applied) modePreferences?.recordStatus(message)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- navigation

    fun go(screen: AppScreen) {
        // D-A-414: the guard must run before every exit, including the
        // ProfileEdit early return, or that branch silently keeps the
        // microphone open while the screen has already changed.
        abandonVoiceCaptureIfLeavingChat(screen)
        if (screen == AppScreen.ProfileEdit) {
            openProfileEditor()
            return
        }
        _state.update {
            it.copy(
                screen = screen,
                lastModeStatus = if (screen == AppScreen.ModeSelection) {
                    modePreferences?.lastStatus()
                } else {
                    it.lastModeStatus
                },
            )
        }
        when (screen) {
            AppScreen.Profile -> loadProfile()
            AppScreen.AgentCredential -> loadCredential()
            AppScreen.RelationRequests -> loadRelations()
            AppScreen.AccountSwitch -> refreshAccounts()
            AppScreen.Conversations -> loadConversations()
            AppScreen.Moments -> loadMoments()
            AppScreen.Groups -> loadGroups()
            AppScreen.AccountStatus -> loadAccountStatus()
            AppScreen.AccountDeletion -> loadAccountDeletion()
            else -> Unit
        }
    }

    fun back(): AppScreen {
        val target = when (_state.value.screen) {
            AppScreen.ModeSelection -> AppScreen.ModeSelection
            AppScreen.ServerSelection -> AppScreen.ModeSelection
            AppScreen.ServerHost -> AppScreen.ModeSelection
            AppScreen.Auth, AppScreen.Home -> AppScreen.ServerSelection
            AppScreen.Chat -> AppScreen.Conversations
            AppScreen.Conversations -> AppScreen.Home
            AppScreen.MomentDetail -> _state.value.momentDetailParent
            AppScreen.Moments, AppScreen.MomentComposer, AppScreen.PersonalSpace -> AppScreen.Moments
            AppScreen.GroupManagement -> AppScreen.Groups
            AppScreen.Groups -> AppScreen.Home
            AppScreen.AccountStatus, AppScreen.AccountDeletion -> AppScreen.Home
            else -> AppScreen.Home
        }
        if (target == AppScreen.Home && _state.value.activeAccount == null) {
            return AppScreen.ServerSelection
        }
        abandonVoiceCaptureIfLeavingChat(target)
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
        val normalizedBaseUrl = normalizeServerBaseUrl(baseUrl)
        val checkToken = ++serverCheckToken
        _state.update { it.copy(serverAction = UiState.Loading) }
        scope.launch {
            when (val result = serverChecks.checkServer(normalizedBaseUrl)) {
                is ApiResult.Success -> {
                    val meta: ServerMetadata = result.value
                    val profile = ServerProfile(
                        serverId = meta.serverId,
                        displayName = displayName.ifBlank { meta.displayName },
                        // 必须保留客户端实测可达的地址（如公网穿透或局域网 IP），
                        // 不可用服务端自报的 127.0.0.1 默认值反手覆盖（D-A-559）。
                        baseUrl = normalizedBaseUrl.ifBlank { normalizeServerBaseUrl(meta.baseUrl) },
                    )
                    registry.addServer(profile)
                    refreshServers()
                    // A probe superseded by a newer add still registers the
                    // server it found, but must not steal the auth page from
                    // the newer submission (D-A-374).
                    if (checkToken != serverCheckToken) return@launch
                    // The newest probe now owns the auth target (D-A-376).
                    authToken++
                    // A combined-mode loopback probe may still be in flight; the
                    // server just added is the user's newer, explicit selection,
                    // so the late loopback success must not steal it (D-A-379).
                    modeProbeToken++
                    _state.update {
                        it.copy(
                            serverAction = UiState.Content(Unit),
                            selectedServer = profile,
                            screen = AppScreen.Auth,
                            actionMessage = UiState.Content("已连接 ${meta.displayName}"),
                        )
                    }
                }
                is ApiResult.Failure -> {
                    if (checkToken != serverCheckToken) return@launch
                    _state.update { it.copy(serverAction = result.error.toUiState()) }
                }
            }
        }
    }

    fun selectServer(server: ServerProfile) {
        // An explicit pick is newer and stronger than any probe still in
        // flight; the probe's late success must not rewrite the chosen server
        // or steal the auth page (D-A-375).
        serverCheckToken++
        // The auth target is now a different server: an attempt still in
        // flight for the previous selection must not take over (D-A-376).
        authToken++
        // A combined-mode loopback probe may still be in flight. An explicit
        // pick is newer and stronger, so its late success must not select the
        // loopback server or report READY over this choice (D-A-378).
        modeProbeToken++
        _state.update {
            it.copy(
                serverAction = UiState.Content(Unit),
                selectedServer = server,
                screen = AppScreen.Auth,
                // D-A-509: the token bump above abandons any in-flight login
                // attempt, but the attempt's Loading banner would otherwise stay
                // on the new server's auth page forever (its own write-back is
                // dropped by ownsAuth). An explicit server pick starts a fresh
                // authentication context, like sign-out does.
                auth = null,
            )
        }
    }

    /**
     * Forget a server. Removing the row that also carries the active account
     * must end that session: otherwise the UI keeps showing a signed-in
     * account whose next request still goes to a server the user just removed
     * (D-A-374). A removed selection is cleared so auth can never act on a
     * server that no longer exists.
     */
    fun removeServer(server: ServerProfile) {
        registry.removeServer(server.serverId)
        // A probe still in flight belongs to a flow the user has left; it must
        // not re-open the auth page after the server row is gone (D-A-374).
        serverCheckToken++
        // The same applies to a combined-mode loopback probe: it must not
        // re-select and re-register a server the user just removed (D-A-378).
        modeProbeToken++
        if (sessions.activeAccount?.key?.serverId == server.serverId) {
            signOut()
            _state.update {
                it.copy(
                    selectedServer = null,
                    screen = AppScreen.ServerSelection,
                    actionMessage = UiState.Content("已移除 ${server.displayName}，当前账号已退出"),
                )
            }
        } else {
            _state.update {
                val selectedRemoved = it.selectedServer?.serverId == server.serverId
                it.copy(
                    selectedServer = if (selectedRemoved) null else it.selectedServer,
                    screen = if (selectedRemoved &&
                        (it.screen == AppScreen.Auth || it.screen == AppScreen.ServerSelection)
                    ) {
                        AppScreen.ServerSelection
                    } else {
                        it.screen
                    },
                    actionMessage = if (selectedRemoved) {
                        UiState.Content("已移除 ${server.displayName}")
                    } else {
                        it.actionMessage
                    },
                )
            }
        }
        refreshServers()
    }

    /**
     * Server the auth page is talking to. The explicit selection wins; the
     * last-added server is only a fallback for a cold start with no pick yet.
     */
    fun currentServer(): ServerProfile? =
        _state.value.selectedServer ?: registry.servers().lastOrNull()

    /**
     * D-A-450: resume the last active account after a process restart, but only in
     * client-only mode. Combined / server-only modes must finish starting the phone
     * server and keep the host page visible before any navigation happens, so they
     * deliberately do not auto-restore.
     *
     * The stored session is re-checked by [SessionController.switchTo] (expired or
     * unparsable sessions are refused). A refusal leaves the namespace activated
     * with no live channel, so it is abandoned without wiping the stored data.
     */
    private fun restoreStoredSession() {
        if (_state.value.activeAccount != null) return
        val key = registry.lastActive() ?: return
        val account = registry.find(key) ?: return
        val server = registry.servers().firstOrNull { it.serverId == key.serverId } ?: return
        // D-A-519: restoring is a new navigation that supersedes any login attempt
        // still in flight from the auth page. Without advancing the token, that
        // attempt's `ownsAuth` still matches (same server, same account) and its
        // local-failure branch would close the freshly restored live channel and
        // bounce the user back to Auth with a stale error.
        authToken++
        val restored = runCatching { sessions.switchTo(key, server.baseUrl) }.getOrDefault(false)
        if (!restored) {
            runCatching { sessions.abandonActiveSession() }
            return
        }
        _state.update {
            it.copy(
                accounts = registry.accounts(),
                activeAccount = sessions.activeAccount ?: account,
                selectedServer = server,
                screen = AppScreen.Home,
                actionMessage = UiState.Content("已恢复上次登录"),
            )
        }
    }

    // ---------------------------------------------------------------- run mode

    /**
     * Applies one of the three single-APK modes (spec C31 / C34).
     *
     * Client-only leaves the device untouched. Server-only and combined request a
     * user-initiated foreground-service start; combined then proves the loopback path by
     * reading the registered metadata route and remembering the returned server id.
     */
    fun selectMode(mode: AppRunMode, port: Int = LoopbackEndpoint.DEFAULT_PORT) {
        val probeToken = ++modeProbeToken
        // D-A-496 / D-A-506: a new attempt explicitly supersedes the failure page; the
        // running collector must not later mistake this reset's absence for a stale
        // failure. Every write goes through the state so it cannot interleave a guard.
        _state.update { it.copy(serviceFailureMessage = null) }
        modePreferences?.choose(mode)
        val plan = mode.plan(port)
        val before = _state.value
        val previous = before.runModePlan
        val previousScreen = before.screen
        val previousMetadata = before.modeMetadata
        _state.update {
            it.copy(
                runModePlan = plan,
                modeInit = if (plan.startsLocalServer) ModeInitStatus.STARTING else ModeInitStatus.IDLE,
                modeMetadata = null,
                modeMessage = null,
                serviceFailureMessage = null,
                screen = if (plan.startsLocalServer) AppScreen.ServerHost else AppScreen.ServerSelection,
            )
        }
        if (!plan.startsLocalServer) {
            // D-A-468: client-only promises that this device listens on nothing. A server
            // requested by the previous mode keeps running (and in server-only mode is
            // reachable from the LAN) until it is explicitly stopped here.
            if (previous.startsLocalServer) {
                val error = modeRuntime?.stopLocalServer()
                if (error != null) {
                    // D-A-470: the stop failed, so the previous server is still listening
                    // (in server-only mode on the wildcard). Keep the old plan; otherwise
                    // the next switch to a serving mode would compare against the
                    // client-only plan and send a plain start the RUNNING service ignores,
                    // leaving the wildcard listener exposed.
                    // D-A-473: also restore the origin screen. The client-only target is
                    // the server-selection page, which renders no mode banner, so keeping
                    // it would hide this failure while a LAN-wide server keeps running.
                    rollbackMode(previous, previousScreen, previousMetadata)
                    failMode("停止前台服务失败：$error")
                    return
                }
                recordModeStatus("${mode.label}：已请求停止本地服务器")
            } else {
                recordModeStatus("${mode.label}：未启动本地服务器")
            }
            // D-A-478: confirmed client-only means nothing is listening in this process.
            _state.update { it.copy(localServerRunning = false) }
            restoreStoredSession()
            return
        }
        val runtime = modeRuntime ?: run {
            // D-A-471: no start was even attempted, so the plan must stay on the last
            // confirmed state; otherwise a later client-only switch would try to stop a
            // server that never started. D-A-473: restore the origin screen too, so the
            // failure lands on a page that renders it (and the server-host page never
            // shows a listen address derived from a rolled-back plan).
            rollbackMode(previous, previousScreen, previousMetadata)
            failMode("当前环境没有可用的前台服务运行时，无法启动手机服务器")
            return
        }
        val bindHost = plan.bindHost ?: LoopbackEndpoint.HOST
        // D-A-468: the service ignores a start while it is already RUNNING, so switching
        // between the two serving modes would keep the old bind host — leaving a wildcard
        // listener exposed after the UI says loopback-only. Restart on the new address.
        val error = if (previous.startsLocalServer && previous.bindHost != bindHost) {
            runtime.restartLocalServer(bindHost, port)
        } else {
            runtime.startLocalServer(bindHost, port)
        }
        if (error != null) {
            // D-A-471: the start/restart failed, so the service is not confirmed running on
            // this plan. Rolling the plan back keeps the next switch comparing against the
            // last confirmed state instead of treating a failed start as a live server.
            // D-A-473: restore the origin screen and its metadata with the plan.
            rollbackMode(previous, previousScreen, previousMetadata)
            failMode("启动前台服务失败：$error")
            return
        }
        // D-A-478: only a start/restart that returned no error may be reported as a
        // listening server; the seeded cold-start plan alone is not evidence.
        // D-A-486: when the service publishes a live fact, only its report may claim a
        // listener. An accepted start intent is not evidence, and a bind failure writes
        // the same `false` the StateFlow already held, so a pre-claimed `true` could
        // never be retracted. Without a live channel (JVM fakes) keep D-A-478.
        if (runtime.localServerRunning == null) {
            _state.update { it.copy(localServerRunning = true) }
        }
        recordModeStatus("${mode.label}：已请求启动手机服务器（$bindHost:$port）")
        val loopback = plan.loopbackBaseUrl
        if (plan.clientEnabled && loopback != null) {
            probeLoopback(loopback, probeToken)
        } else {
            _state.update {
                it.copy(
                    modeInit = ModeInitStatus.STARTING,
                    modeMessage = UiState.Content("已请求启动，请在常驻通知中确认运行状态"),
                )
            }
        }
    }

    /** Stops the local foreground service from the phone-server page. */
    fun stopLocalServer() {
        // D-A-496 / D-A-506: the failure page is replaced by the explicit stop message
        // below; the remembered service failure must not survive into a later attempt.
        _state.update { it.copy(serviceFailureMessage = null) }
        // D-A-377: a pending loopback probe must not report the server ready
        // again after the user has explicitly stopped it.
        modeProbeToken++
        val error = modeRuntime?.stopLocalServer()
        if (error != null) {
            failMode("停止前台服务失败：$error")
            return
        }
        // D-A-475: the stop succeeded, so nothing is listening any more. The confirmed
        // plan and the device-level choice fall back to client-only together; otherwise
        // the management page keeps claiming a serving mode (with a LAN address) that no
        // runtime backs, and the next process seeds a plan for a server the user stopped.
        modePreferences?.choose(AppRunMode.CLIENT_ONLY)
        recordModeStatus("已请求停止手机服务器")
        _state.update {
            it.copy(
                runModePlan = AppRunMode.CLIENT_ONLY.plan(),
                localServerRunning = false,
                modeInit = ModeInitStatus.IDLE,
                modeMetadata = null,
                modeMessage = UiState.Content("已请求停止手机服务器"),
                serviceFailureMessage = null,
            )
        }
    }

    fun dismissModeMessage() {
        _state.update { it.copy(modeMessage = null) }
    }

    /**
     * The foreground service needs a moment to bind the socket, so the probe retries a
     * few times. Success is only reported after the registered metadata route answers —
     * never from the fact that a start intent was sent.
     */
    private fun probeLoopback(baseUrl: String, probeToken: Int) {
        scope.launch {
            var lastFailure: String? = null
            repeat(PROBE_ATTEMPTS) { attempt ->
                if (!ownsModeProbe(probeToken)) return@launch
                when (val result = serverChecks.checkServer(baseUrl)) {
                    is ApiResult.Success -> {
                        // D-A-377: the user may have changed the mode or stopped
                        // the server while the probe was in flight.
                        if (!ownsModeProbe(probeToken)) return@launch
                        val meta = result.value
                        val profile = ServerProfile(
                            serverId = meta.serverId,
                            displayName = meta.displayName.ifBlank { "本机手机服务器" },
                            baseUrl = baseUrl,
                        )
                        registry.addServer(profile)
                        refreshServers()
                        recordModeStatus("组合模式：回环服务器 ${meta.serverId} 就绪")
                        _state.update {
                            it.copy(
                                modeInit = ModeInitStatus.READY,
                                modeMetadata = meta,
                                modeMessage = UiState.Content("回环连接成功：${meta.displayName}"),
                                selectedServer = profile,
                            )
                        }
                        return@launch
                    }
                    is ApiResult.Failure -> lastFailure = result.error.message
                }
                if (attempt < PROBE_ATTEMPTS - 1) delay(PROBE_DELAY_MS)
            }
            if (!ownsModeProbe(probeToken)) return@launch
            // D-A-487: with a live channel the service's report is the only authority on
            // whether a socket is listening. A probe that fails at the HTTP layer proves
            // the listener does not *answer*, not that it is gone; writing `false` here
            // could never be corrected (markRunning would republish a value StateFlow
            // already holds). Keep the fact untouched and report the failure via the mode
            // message. Only without a live channel (JVM fakes) does D-A-479 still apply.
            if (modeRuntime?.localServerRunning == null) {
                _state.update { it.copy(localServerRunning = false) }
            }
            failMode("回环探测失败：${lastFailure ?: "服务器未响应"}")
        }
    }

    private fun ownsModeProbe(probeToken: Int): Boolean = probeToken == modeProbeToken

    /**
     * D-A-473: a failed mode switch restores the whole confirmed view — plan, origin
     * screen and the still-live server's metadata — before the failure is reported.
     * The target screens do not all render [UiState.modeMessage]; restoring the origin
     * screen is what makes the failure visible where the user triggered it.
     */
    private fun rollbackMode(previous: RunModePlan, screen: AppScreen, metadata: ServerMetadata?) {
        // D-A-474: selectMode persists the user's target mode before the runtime answers.
        // A synchronous failure rolls the in-memory plan back, so the device-level choice
        // must follow it; otherwise the next process seeds a plan (and a "current mode")
        // that never took effect — e.g. client-only while a wildcard server keeps running.
        modePreferences?.choose(previous.mode)
        _state.update {
            it.copy(runModePlan = previous, screen = screen, modeMetadata = metadata)
        }
    }

    private fun failMode(message: String) {
        recordModeStatus(message)
        _state.update {
            it.copy(modeInit = ModeInitStatus.FAILED, modeMessage = UiState.Failure(message))
        }
    }

    private fun recordModeStatus(status: String) {
        modePreferences?.recordStatus(status)
        _state.update { it.copy(lastModeStatus = status) }
    }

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
        val attemptToken = ++authToken
        val targetServerId = server.serverId
        _state.update { it.copy(auth = UiState.Loading) }
        scope.launch {
            when (
                val result = auth.login(
                    server.baseUrl,
                    HumanLoginRequest(username, password, deviceId()),
                )
            ) {
                is ApiResult.Success -> {
                    // A late success for a server the user has since replaced
                    // (or after sign-out) must not register the account,
                    // activate the session or take the home screen (D-A-376).
                    if (!ownsAuth(attemptToken, targetServerId)) return@launch
                    val view = result.value
                    val key = ServerAccountKey(server.serverId, view.accountId)
                    // The registry write is best effort (D-A-350) and fail-closed
                    // on a corrupt index (D-A-409), so the entry may be missing
                    // after addAccount; saveSession is strict (D-A-347) and
                    // throws when the commit fails. Neither may escape the
                    // coroutine and kill the process (D-A-410).
                    val persisted = runCatching {
                        registry.addAccount(AccountSummary(key, view.accountId, username))
                        check(registry.find(key) != null) { "account index unavailable" }
                        sessions.activate(key)
                        sessions.saveSession(
                            StoredDeviceSession(
                                sessionId = view.sessionId,
                                accessToken = view.accessToken,
                                refreshToken = view.refreshToken,
                                expiresAt = view.expiresAt,
                            ),
                        )
                    }.isSuccess
                    if (!persisted) {
                        failLocalAuth(attemptToken, key, targetServerId, "登录成功，但本地会话保存失败，请检查存储空间后重试")
                        return@launch
                    }
                    // The server-issued session can still be unusable — e.g.
                    // clock skew or a past `expiresAt` — and D-A-411 makes
                    // currentSession() treat it as absent. Entering Home would
                    // then open a dead end that no business call survives and
                    // Home offers no login entry (D-A-404 family, D-A-412).
                    // Check before opening the live channel so no doomed
                    // connection is ever created.
                    if (sessions.currentSession() == null) {
                        failLocalAuth(attemptToken, key, targetServerId, "登录成功，但服务器签发的会话已失效，请重新登录")
                        return@launch
                    }
                    val connected = runCatching {
                        sessions.openLive(server.baseUrl, view.accessToken)
                    }.isSuccess
                    if (!connected) {
                        failLocalAuth(attemptToken, key, targetServerId, "登录成功，但实时连接建立失败，请检查存储空间后重试")
                        return@launch
                    }
                    // D-A-508: the first ownsAuth ran before the suspending
                    // registry / session / live-channel work above. If the user
                    // signed out or picked another server while it ran, this
                    // late success must not activate the account or take Home
                    // (the old path even dereferenced a null activeAccount).
                    // Drop the session this attempt stored before returning.
                    if (!ownsAuth(attemptToken, targetServerId)) {
                        abandonLateAuth(key, view.sessionId)
                        return@launch
                    }
                    val active = sessions.activeAccount ?: run {
                        abandonLateAuth(key, view.sessionId)
                        return@launch
                    }
                    _state.update {
                        it.copy(
                            auth = UiState.Content(active),
                            accounts = registry.accounts(),
                            activeAccount = active,
                            screen = AppScreen.Home,
                            actionMessage = UiState.Content("登录成功"),
                        )
                    }
                }
                is ApiResult.Failure -> {
                    if (!ownsAuth(attemptToken, targetServerId)) return@launch
                    _state.update { it.copy(auth = result.error.toUiState()) }
                }
            }
        }
    }

    /**
     * True only while [attemptToken] is still the newest auth attempt and the
     * attempt's server is still the one selected (D-A-376). [selectServer],
     * [addServer], [resetTransientState] (sign-out / account switch) and a new
     * login each advance the token, so an abandoned attempt can never write
     * account, session or screen state.
     */
    private fun ownsAuth(attemptToken: Int, serverId: String): Boolean =
        attemptToken == authToken && currentServer()?.serverId == serverId

    /**
     * D-A-508: undo the session an auth attempt stored before it noticed it had
     * been superseded. Only this attempt's own save is removed: the namespace
     * must still be the attempt's account and the stored session id must be the
     * one the server returned to this attempt. A newer login may already own the
     * same account (a different session id), and wiping it would log that user
     * out. A registration without a device session only cleans up when nothing
     * else has been stored.
     */
    private fun abandonLateAuth(key: ServerAccountKey, sessionId: String?) {
        // D-A-512: the ownership check and the wipe are one SessionController
        // operation. Doing them as separate calls left a window in which a
        // concurrent account switch could activate a fresh namespace that the
        // late sign-out then wiped.
        runCatching { sessions.signOutIf(key, sessionId) }
    }

    /**
     * The server-side login / registration succeeded but the local session
     * could not be persisted (full disk, read-only storage, corrupt index).
     * Never claim success or leave the UI on [UiState.Loading] (D-A-410).
     * `signOut()` is deliberately not used: its atomic wipe goes through the
     * same failing storage and could throw before clearing the session.
     */
    private fun failLocalAuth(
        attemptToken: Int,
        attemptKey: ServerAccountKey,
        targetServerId: String,
        message: String,
    ) {
        // D-A-511: the local write-back above can block on disk / live-channel
        // setup. If sign-out or an account switch superseded this attempt while
        // it ran, its Failure banner and `screen = Auth` must not replace the new
        // account's Home, and closing the single live channel would kill that
        // account's connection (D-A-376 / D-A-508 family).
        if (!ownsAuth(attemptToken, targetServerId)) return
        // D-A-512: only the attempt's own channel may be closed. A concurrent
        // switch to another account may already have opened a new live channel
        // between ownsAuth and here; the unconditional close killed it.
        runCatching { sessions.closeLiveIf(attemptKey) }
        _state.update {
            it.copy(
                auth = UiState.Failure(message),
                accounts = registry.accounts(),
                activeAccount = sessions.activeAccount,
                screen = AppScreen.Auth,
            )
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
        val attemptToken = ++authToken
        val targetServerId = server.serverId
        _state.update { it.copy(auth = UiState.Loading) }
        scope.launch {
            val request = HumanRegistrationRequest(
                displayName = displayName,
                username = username,
                password = password,
                deviceId = deviceId(),
            )
            when (val result = auth.register(server.baseUrl, request, UuidV7.newId())) {
                is ApiResult.Success -> {
                    if (!ownsAuth(attemptToken, targetServerId)) return@launch
                    val view = result.value
                    val key = ServerAccountKey(server.serverId, view.accountId)
                    // Same local-persistence guard as login (D-A-410): the
                    // registry may fail closed and activate() throws when the
                    // entry is absent; saveSession is strict and may throw.
                    val activated = runCatching {
                        registry.addAccount(AccountSummary(key, view.displayName, username))
                        check(registry.find(key) != null) { "account index unavailable" }
                        sessions.activate(key)
                    }.isSuccess
                    if (!activated) {
                        failLocalAuth(attemptToken, key, targetServerId, "注册成功，但本地账号索引保存失败，请检查存储空间后重试")
                        return@launch
                    }
                    val session = view.deviceSession
                    if (session != null) {
                        val stored = runCatching {
                            sessions.saveSession(
                                StoredDeviceSession(
                                    sessionId = session.sessionId,
                                    accessToken = session.accessToken,
                                    refreshToken = session.refreshToken,
                                    expiresAt = session.expiresAt,
                                ),
                            )
                        }.isSuccess
                        if (!stored) {
                            failLocalAuth(attemptToken, key, targetServerId, "注册成功，但本地会话保存失败，请检查存储空间后重试")
                            return@launch
                        }
                        // Same unusable-session guard as login (D-A-412); no
                        // live channel is opened for a session that is already
                        // unusable.
                        if (sessions.currentSession() == null) {
                            failLocalAuth(attemptToken, key, targetServerId, "注册成功，但服务器签发的会话已失效，请登录后继续")
                            return@launch
                        }
                        val connected = runCatching {
                            sessions.openLive(server.baseUrl, session.accessToken)
                        }.isSuccess
                        if (!connected) {
                            failLocalAuth(attemptToken, key, targetServerId, "注册成功，但实时连接建立失败，请检查存储空间后重试")
                            return@launch
                        }
                    }
                    // The contract allows device_session to be null (D-A-408).
                    // Without a session every business call would fail, and Home
                    // has no login entry once activeAccount is set (D-A-404), so
                    // stay on the auth page and ask the user to sign in instead.
                    // D-A-508: same late-ownership re-check as login — a
                    // sign-out or server change during the suspending work above
                    // supersedes this attempt.
                    if (!ownsAuth(attemptToken, targetServerId)) {
                        abandonLateAuth(key, session?.sessionId)
                        return@launch
                    }
                    val active = sessions.activeAccount
                    if (session != null && active == null) {
                        abandonLateAuth(key, session.sessionId)
                        return@launch
                    }
                    _state.update {
                        if (session != null && active != null) {
                            it.copy(
                                auth = UiState.Content(active),
                                accounts = registry.accounts(),
                                activeAccount = active,
                                screen = AppScreen.Home,
                                actionMessage = UiState.Content("注册成功"),
                            )
                        } else {
                            it.copy(
                                auth = UiState.Failure("服务器未签发设备会话，请登录后继续"),
                                accounts = registry.accounts(),
                                activeAccount = active,
                                screen = AppScreen.Auth,
                                actionMessage = UiState.Content("注册成功，请登录"),
                            )
                        }
                    }
                }
                is ApiResult.Failure -> {
                    if (!ownsAuth(attemptToken, targetServerId)) return@launch
                    _state.update { it.copy(auth = result.error.toUiState()) }
                }
            }
        }
    }

    // ---------------------------------------------------------------- profile

    fun loadProfile() {
        val (server, token) = context() ?: return
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++profileLoadToken
        _state.update { it.copy(profile = UiState.Loading) }
        scope.launch {
            when (val result = profileFeed.profile(server.baseUrl, token)) {
                is ApiResult.Success -> {
                    if (!ownsProfile(loadToken, accountKey)) return@launch
                    _state.update { it.copy(profile = UiState.Content(result.value)) }
                }
                is ApiResult.Failure -> {
                    if (!ownsProfile(loadToken, accountKey)) return@launch
                    _state.update { it.copy(profile = result.error.toUiState()) }
                }
            }
        }
    }

    /**
     * A profile response may be written only if it belongs to the newest refresh
     * *and* the active account is the one it was requested for (D-A-365).
     */
    private fun ownsProfile(loadToken: Int, accountKey: ServerAccountKey?): Boolean =
        loadToken == profileLoadToken && _state.value.activeAccount?.key == accountKey

    /**
     * A profile save may be applied only if it is the newest submit, the active
     * account is the one that started it, and the user is still in the editor
     * for that account (D-A-372). Otherwise the late result must not overwrite
     * the new account's profile, clear its draft, or navigate its screen.
     */
    private fun ownsProfileSubmit(submitToken: Int, accountKey: ServerAccountKey?): Boolean =
        submitToken == profileSubmitToken &&
            _state.value.activeAccount?.key == accountKey &&
            _state.value.screen == AppScreen.ProfileEdit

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
        val accountKey = _state.value.activeAccount?.key
        val submitToken = ++profileSubmitToken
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
                when (val result = profileFeed.updateProfile(server.baseUrl, token, request, UuidV7.newId())) {
                    is ApiResult.Success -> {
                        if (!ownsProfileSubmit(submitToken, accountKey)) return@launch
                        // D-A-523: scope draft deletion to accountKey inside the
                        // store monitor so a concurrent account switch cannot
                        // wipe the next account's draft, and re-verify inside
                        // the state CAS before applying UI state.
                        var applied = false
                        _state.update { current ->
                            applied = false
                            if (submitToken != profileSubmitToken ||
                                current.activeAccount?.key != accountKey ||
                                current.screen != AppScreen.ProfileEdit
                            ) {
                                return@update current
                            }
                            applied = true
                            current.copy(
                                submitting = false,
                                profile = UiState.Content(result.value),
                                screen = AppScreen.Profile,
                                actionMessage = UiState.Content("资料已保存"),
                                draftRecovered = false,
                            )
                        }
                        if (applied && accountKey != null) drafts.clearIfActive(accountKey)
                    }
                    is ApiResult.Failure -> {
                        if (!ownsProfileSubmit(submitToken, accountKey)) return@launch
                        _state.update { current ->
                            if (submitToken != profileSubmitToken ||
                                current.activeAccount?.key != accountKey ||
                                current.screen != AppScreen.ProfileEdit
                            ) {
                                return@update current
                            }
                            current.copy(
                                submitting = false,
                                actionMessage = result.error.toUiState(),
                            )
                        }
                    }
                }
            } catch (duplicate: DuplicateSubmitBlocked) {
                _state.update { it.copy(submitting = false, actionMessage = UiState.Failure("提交进行中，请勿重复提交")) }
            } finally {
                // D-A-380: after an account switch the guard may already belong to
                // the new account, so a stale save may only release its own guard.
                if (submitToken == profileSubmitToken) profileSubmit.end()
            }
        }
    }

    /** Explicitly throw the draft away (back navigation keeps it). */
    fun discardDraft() {
        drafts.clear()
        // D-A-372: leaving the editor abandons the visible submit indicator; the
        // in-flight save is still rejected by ownsProfileSubmit when it returns.
        _state.update {
            it.copy(
                submitting = false,
                profileDraft = ProfileDraft(),
                draftRecovered = false,
                screen = AppScreen.Profile,
            )
        }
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
        val loadToken = ++relationLoadToken
        val accountKey = _state.value.activeAccount?.key
        _state.update { it.copy(relations = UiState.Loading) }
        scope.launch {
            when (val result = relationFeed.relations(server.baseUrl, token)) {
                is ApiResult.Success -> {
                    if (!ownsRelations(loadToken, accountKey)) return@launch
                    _state.update {
                        it.copy(
                            relations = if (result.value.items.isEmpty()) {
                                UiState.Empty
                            } else {
                                UiState.Content(result.value.items)
                            },
                        )
                    }
                }
                is ApiResult.Failure -> {
                    if (!ownsRelations(loadToken, accountKey)) return@launch
                    _state.update { it.copy(relations = result.error.toUiState()) }
                }
            }
        }
    }

    private fun ownsRelations(loadToken: Int, accountKey: ServerAccountKey?): Boolean =
        loadToken == relationLoadToken && _state.value.activeAccount?.key == accountKey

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
        val actionToken = ++relationActionToken
        val accountKey = _state.value.activeAccount?.key
        _state.update { it.copy(relationAction = UiState.Loading) }
        scope.launch {
            val request = RelationRequestCreateRequest(
                recipientAccountId = recipientAccountId,
                message = message.ifBlank { null },
            )
            when (val result = relationFeed.sendRequest(server.baseUrl, token, request, UuidV7.newId())) {
                is ApiResult.Success -> {
                    if (!ownsRelationAction(actionToken, accountKey)) return@launch
                    _state.update { it.copy(relationAction = UiState.Content("申请已发送")) }
                }
                is ApiResult.Failure -> {
                    if (!ownsRelationAction(actionToken, accountKey)) return@launch
                    _state.update { it.copy(relationAction = result.error.toUiState()) }
                }
            }
        }
    }

    fun acceptRelationRequest(requestId: String) {
        val (server, token) = context() ?: return
        if (requestId.isBlank()) {
            _state.update { it.copy(relationAction = UiState.Failure("请输入申请 ID")) }
            return
        }
        val actionToken = ++relationActionToken
        val accountKey = _state.value.activeAccount?.key
        _state.update { it.copy(relationAction = UiState.Loading) }
        scope.launch {
            when (val result = relationFeed.acceptRequest(server.baseUrl, token, requestId, UuidV7.newId())) {
                is ApiResult.Success -> {
                    if (!ownsRelationAction(actionToken, accountKey)) return@launch
                    _state.update { it.copy(relationAction = UiState.Content("已接受申请")) }
                    loadRelations()
                }
                is ApiResult.Failure -> {
                    if (!ownsRelationAction(actionToken, accountKey)) return@launch
                    _state.update { it.copy(relationAction = result.error.toUiState()) }
                }
            }
        }
    }

    private fun ownsRelationAction(actionToken: Int, accountKey: ServerAccountKey?): Boolean =
        actionToken == relationActionToken && _state.value.activeAccount?.key == accountKey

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
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++conversationLoadToken
        _state.update {
            it.copy(
                conversations = if (loadMore) it.conversations else UiState.Loading,
                conversationsLoadingMore = loadMore,
            )
        }
        scope.launch {
            when (val result = conversationFeed.conversations(server.baseUrl, token, cursor)) {
                is ApiResult.Success -> {
                    if (!ownsConversationList(loadToken, accountKey)) return@launch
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
                is ApiResult.Failure -> {
                    if (!ownsConversationList(loadToken, accountKey)) return@launch
                    _state.update {
                        it.copy(
                            conversations = if (loadMore) it.conversations else result.error.toUiState(),
                            conversationsLoadingMore = false,
                        )
                    }
                }
            }
        }
    }

    /** True only for the newest conversation-list request of the still-active account (D-A-362). */
    private fun ownsConversationList(loadToken: Int, accountKey: ServerAccountKey?): Boolean =
        loadToken == conversationLoadToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey

    /** Open a conversation, load its newest page and advance the read cursor. */
    fun openChat(conversation: ConversationSummary) {
        // A batch started in the previous conversation must not keep uploading
        // and sending into it after the user moved on (D-A-360).
        cancelMediaSendJobs()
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
                sending = false,
                pickerNotice = null,
                imageAction = null,
                voice = VoiceRecordingState.Idle,
                voiceUpload = null,
                voiceSending = false,
                microphoneNotice = null,
                voiceAction = null,
                voicePlayback = VoicePlaybackState.Idle,
            )
        }
        imageSelection.clear()
        synchronized(voiceCaptureLock) {
            // D-A-518: opening a chat drops any previous take; a limit finalize in
            // flight must not resurrect it.
            voiceCaptureToken++
            voiceTickJob?.cancel()
            voiceTickJob = null
            voiceRecorder?.cancel()
            voiceMachine.reset()
            voiceTakeId = null
            voiceTakeBytes = null
        }
        synchronized(voicePlaybackLock) {
            // D-A-522: invalidate in-flight downloads and player callbacks for
            // the chat being left before stopping the player.
            voicePlaybackToken++
            voicePlayer?.stop()
            voicePlayback.stop()
            _state.update { it.copy(voicePlayback = VoicePlaybackState.Idle) }
        }
        loadMessages()
    }

    fun loadMessages(loadMore: Boolean = false) {
        val (server, token) = context() ?: return
        val conversation = _state.value.chat ?: return
        if (loadMore && (!_state.value.messageHasMore || _state.value.messagesLoadingMore)) return
        val existing = (_state.value.messages as? UiState.Content)?.value.orEmpty()
        val cursor = if (loadMore) _state.value.messageCursor else null
        val loadToken = ++messageLoadToken
        _state.update {
            it.copy(
                messages = if (loadMore) it.messages else UiState.Loading,
                messagesLoadingMore = loadMore,
            )
        }
        scope.launch {
            when (val result = messageHistory.page(server.baseUrl, token, conversation.conversationId, cursor)) {
                is ApiResult.Success -> {
                    if (!ownsMessagePage(loadToken, conversation.conversationId)) return@launch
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
                is ApiResult.Failure -> {
                    if (!ownsMessagePage(loadToken, conversation.conversationId)) return@launch
                    _state.update {
                        it.copy(
                            messages = if (loadMore) it.messages else result.error.toUiState(),
                            messagesLoadingMore = false,
                        )
                    }
                }
            }
        }
    }

    /** True only for the newest page request of the still-open conversation (D-A-361). */
    private fun ownsMessagePage(loadToken: Int, conversationId: String): Boolean =
        loadToken == messageLoadToken && _state.value.chat?.conversationId == conversationId

    /** Best-effort, monotonic read cursor. Failure never blocks reading. */
    private fun markRead(conversation: ConversationSummary, messages: List<MessageView>) {
        val (server, token) = context() ?: return
        // D-A-383: a read confirmation belongs to the account that asked for it.
        // Two accounts on one server can share a conversation (group chat), so
        // the conversation id alone cannot prove whose confirmation this is.
        val accountKey = _state.value.activeAccount?.key
        val newest = messages.maxOfOrNull { it.serverSeq } ?: conversation.lastSeq ?: return
        val previous = _state.value.chatReadSeq
        val target = advanceReadPosition(previous, newest) ?: return
        if (previous != null && target <= previous) return
        _state.update { it.copy(chatReadSeq = target) }
        scope.launch {
            when (val result = messageHistory.markRead(server.baseUrl, token, conversation.conversationId, target, UuidV7.newId())) {
                is ApiResult.Success -> {
                    val confirmed = result.value
                    if (!ownsReadConfirmation(confirmed, accountKey)) return@launch
                    _state.update {
                        it.copy(
                            // A late confirmation for a chat the user already left must
                            // not move the open chat's read position (D-A-361).
                            chatReadSeq = if (it.chat?.conversationId == confirmed.conversationId) {
                                advanceReadPosition(it.chatReadSeq, confirmed.lastReadSeq)
                            } else {
                                it.chatReadSeq
                            },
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

    /**
     * True only when the read confirmation names the account that started the
     * request and that account is still active (D-A-383). The conversation check
     * stays inside the state update (D-A-361): a confirmation for another
     * conversation of the same account may still settle the list row, but never
     * the open chat.
     */
    private fun ownsReadConfirmation(confirmed: ReadPosition, accountKey: ServerAccountKey?): Boolean =
        accountKey != null &&
            confirmed.accountId == accountKey.accountId &&
            _state.value.activeAccount?.key == accountKey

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
        val accountKey = _state.value.activeAccount?.key
        scope.launch {
            val request = if (pending.mediaId != null) {
                // A media message carries the asset id and no body text (FR-MED-004).
                ConversationSendMessageRequest(mediaId = pending.mediaId)
            } else {
                ConversationSendMessageRequest(content = pending.content)
            }
            when (
                val result = messageSender.sendMessage(
                    server.baseUrl,
                    token,
                    pending.conversationId,
                    request,
                    pending.idempotencyKey,
                )
            ) {
                is ApiResult.Success -> {
                    if (!ownsMessageDelivery(pending, accountKey)) return@launch
                    _state.update {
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
                }
                is ApiResult.Failure -> {
                    if (!ownsMessageDelivery(pending, accountKey)) return@launch
                    _state.update {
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
    }

    /**
     * True only while the send result still belongs to the open chat and active
     * account it was started for (D-A-368). Leaving the conversation drops its
     * pending rows; switching account drops every row and invalidates the
     * account key. Without this check a late success from conversation A could
     * clear the `sending` flag of a newer send in B, or show a delivery banner
     * in a chat the user never sent to — and after an account switch it would
     * write the previous account's outcome into the next account's UI.
     */
    private fun ownsMessageDelivery(pending: OutgoingMessage, accountKey: ServerAccountKey?): Boolean =
        accountKey != null &&
            _state.value.activeAccount?.key == accountKey &&
            _state.value.chat?.conversationId == pending.conversationId &&
            _state.value.outgoing.any { it.localId == pending.localId }

    /**
     * D-A-510: a media send batch belongs to the account and conversation it
     * was started in. Cancelling the batch is cooperative, so a response that
     * committed just before the cancel took effect can still resume its
     * coroutine; without this check it would write the previous account's /
     * conversation's upload progress, outbox row and "sent" banner into the
     * context the user has since opened.
     */
    private fun ownsMediaBatch(accountKey: ServerAccountKey?, conversationId: String): Boolean =
        ownsMediaBatch(_state.value, accountKey, conversationId)

    private fun ownsMediaBatch(
        state: AppState,
        accountKey: ServerAccountKey?,
        conversationId: String,
    ): Boolean =
        accountKey != null &&
            state.activeAccount?.key == accountKey &&
            state.chat?.conversationId == conversationId

    /**
     * D-A-521: check media-batch ownership and mutate [AppState] in the same
     * `_state.update` CAS step (D-A-506 family). Resets `applied` on every CAS
     * attempt so a concurrent account/chat switch between check and write can
     * never leave a stale SENDING row, banner or cleared sending flag in the
     * new context.
     */
    private inline fun updateIfMediaBatchOwned(
        accountKey: ServerAccountKey?,
        conversationId: String,
        crossinline transform: (AppState) -> AppState,
    ): Boolean {
        var applied = false
        _state.update { current ->
            if (ownsMediaBatch(current, accountKey, conversationId)) {
                applied = true
                transform(current)
            } else {
                applied = false
                current
            }
        }
        return applied
    }

    private fun voiceClipKey(accountKey: ServerAccountKey?, mediaId: String): String =
        VoiceClipCache.scopedKey(
            accountKey?.let { "${it.serverId}:${it.accountId}" },
            mediaId,
        )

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
        // D-A-510: remember whose batch this is; every write-back below must
        // prove it still belongs to this account and conversation.
        val accountKey = _state.value.activeAccount?.key
        if (_state.value.uploadingImages || _state.value.sending) return
        if (imageUploadJob?.isActive == true) return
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
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                runImageUploadBatch(prepared, conversation, server, token, accountKey)
            } finally {
                if (imageUploadJob === coroutineContext[Job]) imageUploadJob = null
            }
        }
        imageUploadJob = job
        job.start()
    }

    /**
     * One upload batch, strictly in selection order. Runs as [imageUploadJob];
     * cancellation is cooperative, so nothing is sent after a conversation or
     * account switch (D-A-360).
     */
    private suspend fun runImageUploadBatch(
        prepared: List<PreparedImage>,
        conversation: ConversationSummary,
        server: ServerProfile,
        token: String,
        accountKey: ServerAccountKey?,
    ) {
            val queue = ImageUploadQueue(
                gateway = mediaGatewayFactory(server, token),
                keyFactory = { id, phase -> "img-$id-$phase" },
                onState = { id, upload ->
                    // D-A-510 / D-A-521: an upload progress row belongs to the
                    // batch's account and conversation; check and write inside
                    // one CAS step.
                    updateIfMediaBatchOwned(accountKey, conversation.conversationId) { current ->
                        current.copy(imageUploads = current.imageUploads + (id to upload))
                    }
                },
            )
            val outcomes = queue.uploadAll(prepared)
            currentCoroutineContext().ensureActive()
            val steps = MediaSendPlanner.from(outcomes)
            var sendFailures = 0
            steps.forEach { step ->
                currentCoroutineContext().ensureActive()
                val pending = OutgoingMessage(
                    localId = UuidV7.newId(),
                    conversationId = conversation.conversationId,
                    content = "",
                    idempotencyKey = UuidV7.newId(),
                    delivery = OutgoingDelivery.SENDING,
                    mediaId = step.mediaId,
                )
                // D-A-510 / D-A-521: cancellation is cooperative. Check
                // ownership and enqueue the SENDING row inside one CAS step so
                // a concurrent switch cannot receive a stale SENDING row.
                if (!updateIfMediaBatchOwned(accountKey, conversation.conversationId) {
                        it.copy(outgoing = it.outgoing + pending, sending = true)
                    }
                ) {
                    return
                }
                val sent = try {
                    messageSender.sendMessage(
                        server.baseUrl,
                        token,
                        conversation.conversationId,
                        step.toRequest(),
                        pending.idempotencyKey,
                    )
                } catch (cancelled: CancellationException) {
                    markOutgoingFailed(pending.localId)
                    throw cancelled
                }
                // D-A-510 / D-A-521: the response may have committed just before
                // the cancel took effect; check ownership and write in one CAS.
                when (sent) {
                    is ApiResult.Success -> {
                        val updated = updateIfMediaBatchOwned(accountKey, conversation.conversationId) { current ->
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
                        if (!updated) return
                    }
                    is ApiResult.Failure -> {
                        sendFailures += 1
                        val updated = updateIfMediaBatchOwned(accountKey, conversation.conversationId) { current ->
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
                        if (!updated) return
                    }
                }
            }
            // D-A-510 / D-A-521: images that became a message leave the outbox;
            // failures stay for retry. Check ownership and publish the final
            // summary inside one CAS step before mutating selection or reloading.
            val sentMediaIds = steps.map { it.mediaId }.toSet()
            val sentImageIds = outcomes.filterIsInstance<UploadOutcome.Success>()
                .filter { it.mediaId in sentMediaIds }
                .map { it.id }
                .toSet()
            val failedCount = (prepared.size - steps.size) + sendFailures
            val finished = updateIfMediaBatchOwned(accountKey, conversation.conversationId) { current ->
                val remainingImages = current.pickedImages.filterNot { it.id in sentImageIds }
                current.copy(
                    uploadingImages = false,
                    sending = false,
                    pickedImages = remainingImages,
                    imageUploads = current.imageUploads.filterKeys { key ->
                        remainingImages.any { image -> image.id == key }
                    },
                    imageAction = if (failedCount > 0) {
                        UiState.Failure("$failedCount 张图片未发送成功，可重试")
                    } else {
                        UiState.Content("已发送 ${steps.size} 张图片")
                    },
                )
            }
            if (!finished) return
            sentImageIds.forEach { imageSelection.remove(it) }
            if (steps.isNotEmpty()) loadMessages()
    }

    // ---------------------------------------------------------------- voice (T-P3-03)

    /**
     * Microphone is requested when the user taps record. A denial only
     * disables recording and explains why; text and images stay usable
     * (FR-AUD-001, AC-14).
     */
    fun onMicrophoneAccess(access: MicrophoneAccess) {
        val plan = MicrophoneAccessPolicy.plan(access)
        _state.update { it.copy(microphoneNotice = plan.notice) }
    }

    fun startVoiceRecording() {
        if (_state.value.chat == null) return
        if (_state.value.voice is VoiceRecordingState.Recording) return
        if (_state.value.voiceSending) return
        val port = voiceRecorder ?: run {
            _state.update { it.copy(voiceAction = UiState.Failure("录音组件不可用")) }
            return
        }
        var takeToken = 0
        synchronized(voiceCaptureLock) {
            // A fresh take invalidates any limit detection still in flight.
            voiceCaptureToken++
            takeToken = voiceCaptureToken
            voiceMachine.reset()
            if (!voiceMachine.start(System.currentTimeMillis())) return
            val error = port.start()
            if (error != null) {
                voiceMachine.fail(VoiceFailure.RECORDER_ERROR)
                _state.update {
                    it.copy(voice = voiceMachine.state, voiceAction = UiState.Failure(error))
                }
                return
            }
            voiceTakeId = UuidV7.newId()
            voiceTakeBytes = null
            _state.update {
                it.copy(
                    voice = VoiceRecordingState.Recording(0),
                    voiceAction = null,
                    voiceUpload = null,
                    microphoneNotice = null,
                )
            }
        }
        voiceTickJob?.cancel()
        voiceTickJob = scope.launch {
            while (isActive) {
                delay(100)
                val limitReached = synchronized(voiceCaptureLock) {
                    // A stop / cancel / new take may have replaced this one.
                    if (takeToken != voiceCaptureToken) return@launch
                    if (voiceMachine.tick(System.currentTimeMillis()).limitReached) {
                        // The 60 s limit stops capture by itself; nothing is trimmed.
                        finalizeVoiceTakeLocked()
                        true
                    } else {
                        _state.update { it.copy(voice = voiceMachine.state) }
                        false
                    }
                }
                if (limitReached) break
            }
        }
    }

    fun stopVoiceRecording() {
        synchronized(voiceCaptureLock) {
            if (_state.value.voice !is VoiceRecordingState.Recording) return
            voiceMachine.stop(System.currentTimeMillis())
            finalizeVoiceTakeLocked()
        }
    }

    /** Cancel drops the take locally; no upload request is ever sent. */
    fun cancelVoiceRecording() {
        voiceTickJob?.cancel()
        voiceTickJob = null
        synchronized(voiceCaptureLock) {
            voiceCaptureToken++
            voiceRecorder?.cancel()
            voiceMachine.reset()
            voiceTakeId = null
            voiceTakeBytes = null
            _state.update {
                it.copy(
                    voice = VoiceRecordingState.Idle,
                    voiceUpload = null,
                    voiceAction = UiState.Content("已取消录音"),
                )
            }
        }
    }

    /** Acknowledge a failed / too-short result so the controls return to idle. */
    fun resetVoiceResult() {
        synchronized(voiceCaptureLock) {
            voiceCaptureToken++
            voiceMachine.reset()
            voiceTakeId = null
            voiceTakeBytes = null
            _state.update {
                it.copy(voice = VoiceRecordingState.Idle, voiceAction = null)
            }
        }
    }

    /** Finalises at most once per take; concurrent callers serialise (D-A-518). */
    private fun finalizeVoiceTakeLocked() {
        voiceTickJob?.cancel()
        voiceTickJob = null
        when (val state = voiceMachine.state) {
            is VoiceRecordingState.Ready -> {
                if (voiceTakeBytes != null) {
                    // The limit tick and an explicit stop raced; the recorder was
                    // already consumed, so never call stop() twice or report a
                    // spurious "录音未能保存".
                    _state.update { it.copy(voice = state) }
                    return
                }
                val bytes = voiceRecorder?.stop()
                if (bytes == null || bytes.isEmpty()) {
                    voiceMachine.fail(VoiceFailure.RECORDER_ERROR)
                    _state.update {
                        it.copy(
                            voice = voiceMachine.state,
                            voiceAction = UiState.Failure("录音未能保存，请重试"),
                        )
                    }
                } else {
                    voiceTakeBytes = bytes
                    _state.update { it.copy(voice = state) }
                }
            }
            is VoiceRecordingState.TooShort -> {
                voiceRecorder?.cancel()
                _state.update {
                    it.copy(
                        voice = state,
                        voiceAction = UiState.Failure("录音过短（不足 1 秒），已丢弃"),
                    )
                }
            }
            else -> {
                voiceRecorder?.cancel()
                _state.update { it.copy(voice = state) }
            }
        }
    }

    /** Upload the current take, then send exactly one voice message. */
    fun sendRecordedVoice() {
        val (server, token) = context() ?: return
        val conversation = _state.value.chat ?: return
        val ready = _state.value.voice as? VoiceRecordingState.Ready ?: return
        if (_state.value.voiceSending || _state.value.sending) return
        // D-A-510: remember whose batch this is; every write-back below must
        // prove it still belongs to this account and conversation.
        val accountKey = _state.value.activeAccount?.key
        if (voiceUploadJob?.isActive == true) return
        val id = voiceTakeId ?: return
        val bytes = voiceTakeBytes ?: return
        val voice = RecordedVoice(id = id, bytes = bytes, durationMs = ready.durationMs)
        _state.update {
            it.copy(voiceSending = true, voiceUpload = UploadState.Queued, voiceAction = null)
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                runVoiceSendBatch(voice, conversation, server, token, bytes, accountKey)
            } finally {
                if (voiceUploadJob === self) voiceUploadJob = null
            }
        }
        voiceUploadJob = job
        job.start()
    }

    /** One voice send batch; cancelled with [voiceUploadJob] (D-A-360). */
    private suspend fun runVoiceSendBatch(
        voice: RecordedVoice,
        conversation: ConversationSummary,
        server: ServerProfile,
        token: String,
        bytes: ByteArray,
        accountKey: ServerAccountKey?,
    ) {
            val uploader = VoiceUploader(
                gateway = mediaGatewayFactory(server, token),
                keyFactory = { takeId, phase -> "voice-$takeId-$phase" },
                onState = { upload ->
                    // D-A-510 / D-A-521: upload progress belongs to the batch's
                    // account and conversation; check and write inside one CAS.
                    updateIfMediaBatchOwned(accountKey, conversation.conversationId) { current ->
                        current.copy(voiceUpload = upload)
                    }
                },
            )
            when (val outcome = uploader.upload(voice)) {
                is VoiceUploadOutcome.Failure -> {
                    updateIfMediaBatchOwned(accountKey, conversation.conversationId) {
                        it.copy(
                            voiceSending = false,
                            voiceAction = UiState.Failure(
                                outcome.code?.let { code -> "${outcome.message}（$code）" } ?: outcome.message,
                            ),
                        )
                    }
                }
                is VoiceUploadOutcome.Success -> {
                    currentCoroutineContext().ensureActive()
                    val pending = OutgoingMessage(
                        localId = UuidV7.newId(),
                        conversationId = conversation.conversationId,
                        content = "",
                        idempotencyKey = UuidV7.newId(),
                        delivery = OutgoingDelivery.SENDING,
                        mediaId = outcome.mediaId,
                        mediaKind = "voice",
                    )
                    // D-A-510 / D-A-521: check ownership and enqueue the SENDING
                    // row + duration atomically before caching the clip bytes.
                    if (!updateIfMediaBatchOwned(accountKey, conversation.conversationId) {
                            it.copy(
                                outgoing = it.outgoing + pending,
                                sending = true,
                                voiceDurations = it.voiceDurations + (outcome.mediaId to outcome.durationMs),
                            )
                        }
                    ) {
                        return
                    }
                    voiceClips.put(voiceClipKey(accountKey, outcome.mediaId), bytes)
                    val sent = try {
                        messageSender.sendMessage(
                            server.baseUrl,
                            token,
                            conversation.conversationId,
                            ConversationSendMessageRequest(mediaId = outcome.mediaId),
                            pending.idempotencyKey,
                        )
                    } catch (cancelled: CancellationException) {
                        markOutgoingFailed(pending.localId)
                        throw cancelled
                    }
                    // D-A-510 / D-A-521: the response may have committed just
                    // before cancel took effect; check ownership and write back
                    // inside one CAS step before touching capture state.
                    when (sent) {
                        is ApiResult.Success -> {
                            val updated = updateIfMediaBatchOwned(accountKey, conversation.conversationId) {
                                it.copy(
                                    sending = false,
                                    voiceSending = false,
                                    voice = VoiceRecordingState.Idle,
                                    voiceUpload = null,
                                    voiceAction = UiState.Content("语音已发送"),
                                    outgoing = it.outgoing.map { row ->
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
                            if (!updated) return
                            synchronized(voiceCaptureLock) {
                                // D-A-518 / D-A-521: only consume the take that
                                // belongs to this accepted send.
                                if (voiceTakeId == voice.id) {
                                    voiceCaptureToken++
                                    voiceTakeId = null
                                    voiceTakeBytes = null
                                    voiceMachine.reset()
                                }
                            }
                            loadMessages()
                        }
                        is ApiResult.Failure -> {
                            // The asset is uploaded and the accepted row is kept as FAILED:
                            // the only retry path is retryMessage(), which reuses the same
                            // idempotency key. Clearing the take stops "send" from creating
                            // a second pending row under a fresh key (D-A-343, SUGGESTION-3).
                            val updated = updateIfMediaBatchOwned(accountKey, conversation.conversationId) {
                                it.copy(
                                    sending = false,
                                    voiceSending = false,
                                    voice = VoiceRecordingState.Idle,
                                    voiceUpload = null,
                                    voiceAction = sent.error.toUiState(),
                                    outgoing = it.outgoing.map { row ->
                                        if (row.localId == pending.localId) {
                                            row.copy(delivery = OutgoingDelivery.FAILED)
                                        } else {
                                            row
                                        }
                                    },
                                )
                            }
                            if (!updated) return
                            synchronized(voiceCaptureLock) {
                                // D-A-518 / D-A-521: only consume this take.
                                if (voiceTakeId == voice.id) {
                                    voiceCaptureToken++
                                    voiceTakeId = null
                                    voiceTakeBytes = null
                                    voiceMachine.reset()
                                }
                            }
                        }
                    }
                }
            }
    }

    // ------------------------------------------------------------ voice playback

    /** Play / pause / resume one clip; starting another stops the previous. */
    fun toggleVoicePlayback(mediaId: String) {
        synchronized(voicePlaybackLock) {
            val current = _state.value.voicePlayback
            when {
                current is VoicePlaybackState.Playing && current.mediaId == mediaId -> {
                    voicePlayer?.pause()
                    _state.update { it.copy(voicePlayback = voicePlayback.pause(current.positionMs)) }
                    return
                }
                current is VoicePlaybackState.Paused && current.mediaId == mediaId -> {
                    voicePlayer?.resume()
                    _state.update { it.copy(voicePlayback = voicePlayback.resume(current.positionMs).state) }
                    return
                }
            }
        }
        startVoicePlayback(mediaId)
    }

    fun stopVoicePlayback() {
        synchronized(voicePlaybackLock) {
            voicePlaybackToken++
            voicePlayer?.stop()
            voicePlayback.stop()
            _state.update { it.copy(voicePlayback = VoicePlaybackState.Idle) }
        }
    }

    private fun startVoicePlayback(mediaId: String) {
        val accountKey: ServerAccountKey?
        val playbackToken: Int
        val port: VoicePlayerPort
        synchronized(voicePlaybackLock) {
            accountKey = _state.value.activeAccount?.key
            playbackToken = ++voicePlaybackToken
            val transition = voicePlayback.play(mediaId, _state.value.voiceDurations[mediaId] ?: 0L)
            transition.stopPreviousMediaId?.let { voicePlayer?.stop() }
            _state.update { it.copy(voicePlayback = transition.state) }
            val currentPort = voicePlayer ?: run {
                failPlayback(mediaId, "播放组件不可用", playbackToken, accountKey)
                return
            }
            port = currentPort
            val cached = voiceClips[voiceClipKey(accountKey, mediaId)]
            if (cached != null) {
                startPlayerLocked(port, playbackToken, accountKey, mediaId, cached)
                return
            }
        }
        val (server, token) = context() ?: run {
            failPlayback(mediaId, "会话已失效", playbackToken, accountKey)
            return
        }
        scope.launch {
            val meta = mediaReader.getMedia(server.baseUrl, token, mediaId)
            if (!ownsVoicePlayback(playbackToken, accountKey, mediaId)) return@launch
            val asset = when (meta) {
                is ApiResult.Failure -> {
                    failPlayback(mediaId, meta.error.message, playbackToken, accountKey)
                    return@launch
                }
                is ApiResult.Success -> meta.value
            }
            if (asset.mediaType != openchat.contracts.model.MediaType.VOICE) {
                failPlayback(mediaId, "该媒体不是语音", playbackToken, accountKey)
                return@launch
            }
            val content = mediaReader.downloadMediaContent(server.baseUrl, token, mediaId)
            when (content) {
                is ApiResult.Failure -> failPlayback(mediaId, content.error.message, playbackToken, accountKey)
                is ApiResult.Success -> {
                    val bytes = content.value
                    synchronized(voicePlaybackLock) {
                        var applied = false
                        var shouldStart = false
                        _state.update { current ->
                            applied = false
                            shouldStart = false
                            if (!ownsVoicePlayback(current, playbackToken, accountKey, mediaId)) {
                                current
                            } else {
                                applied = true
                                val active = current.voicePlayback
                                shouldStart = active is VoicePlaybackState.Playing && active.mediaId == mediaId
                                val duration = asset.durationMs
                                if (duration != null) {
                                    current.copy(voiceDurations = current.voiceDurations + (mediaId to duration))
                                } else {
                                    current
                                }
                            }
                        }
                        if (!applied) return@launch
                        voiceClips.put(voiceClipKey(accountKey, mediaId), bytes)
                        if (shouldStart) {
                            startPlayerLocked(port, playbackToken, accountKey, mediaId, bytes)
                        }
                    }
                }
            }
        }
    }

    /**
     * True when a playback read may still write its result (D-A-373 / D-A-522):
     * it is the newest start, the account that started it is still active, and
     * the clip is still the one shown as playing / paused / just finished.
     */
    private fun ownsVoicePlayback(
        state: AppState,
        token: Int,
        accountKey: ServerAccountKey?,
        mediaId: String,
    ): Boolean {
        if (token != voicePlaybackToken) return false
        if (state.activeAccount?.key != accountKey) return false
        return when (val active = state.voicePlayback) {
            is VoicePlaybackState.Playing -> active.mediaId == mediaId
            is VoicePlaybackState.Paused -> active.mediaId == mediaId
            is VoicePlaybackState.Finished -> active.mediaId == mediaId
            else -> false
        }
    }

    private fun ownsVoicePlayback(token: Int, accountKey: ServerAccountKey?, mediaId: String): Boolean =
        ownsVoicePlayback(_state.value, token, accountKey, mediaId)

    private fun startPlayerLocked(
        port: VoicePlayerPort,
        playbackToken: Int,
        accountKey: ServerAccountKey?,
        mediaId: String,
        bytes: ByteArray,
    ) {
        val ok = port.play(
            bytes = bytes,
            onProgress = { position, duration ->
                synchronized(voicePlaybackLock) {
                    _state.update { current ->
                        val playing = current.voicePlayback
                        if (
                            playbackToken == voicePlaybackToken &&
                            current.activeAccount?.key == accountKey &&
                            playing is VoicePlaybackState.Playing &&
                            playing.mediaId == mediaId
                        ) {
                            current.copy(
                                voicePlayback = VoicePlaybackState.Playing(
                                    mediaId = mediaId,
                                    positionMs = position,
                                    durationMs = if (duration > 0) duration else playing.durationMs,
                                ),
                                voiceDurations = if (duration > 0) {
                                    current.voiceDurations + (mediaId to duration)
                                } else {
                                    current.voiceDurations
                                },
                            )
                        } else {
                            current
                        }
                    }
                }
            },
            onCompleted = {
                synchronized(voicePlaybackLock) {
                    var completed = false
                    _state.update { current ->
                        completed = false
                        val active = current.voicePlayback
                        val same = playbackToken == voicePlaybackToken &&
                            current.activeAccount?.key == accountKey &&
                            active is VoicePlaybackState.Playing &&
                            active.mediaId == mediaId
                        if (same) {
                            completed = true
                            current.copy(voicePlayback = VoicePlaybackState.Finished(mediaId))
                        } else {
                            current
                        }
                    }
                    if (completed) {
                        voicePlayback.finished()
                    }
                }
            },
            onError = { message -> failPlayback(mediaId, message, playbackToken, accountKey) },
        )
        if (!ok) failPlayback(mediaId, "录音播放失败", playbackToken, accountKey)
    }

    private fun failPlayback(
        mediaId: String,
        message: String,
        playbackToken: Int,
        accountKey: ServerAccountKey?,
    ) {
        // A failure belongs to the playback attempt and account that produced it
        // (D-A-373 / D-A-522). Check ownership and publish failure under the
        // playback monitor + CAS so a late failure for the same mediaId after an
        // account switch or replay cannot poison the active playback.
        synchronized(voicePlaybackLock) {
            var applied = false
            _state.update { current ->
                applied = false
                if (ownsVoicePlayback(current, playbackToken, accountKey, mediaId)) {
                    applied = true
                    current.copy(voicePlayback = VoicePlaybackState.Failed(mediaId, message))
                } else {
                    current
                }
            }
            if (applied) {
                voicePlayback.fail(mediaId, message)
            }
        }
    }

    // ---------------------------------------------------------------- accounts / switching

    fun refreshAccounts() {
        _state.update { it.copy(accounts = registry.accounts(), activeAccount = sessions.activeAccount) }
    }

    /** Switch server + account; only the new account keeps a live connection. */
    fun switchAccount(account: AccountSummary) {
        // Validate before touching transient state: a switch that cannot happen
        // must not cancel an in-progress recording or drop an unpublished draft
        // for the account that stays active (D-A-347, SUGGESTION-2).
        val server = registry.servers().firstOrNull { it.serverId == account.key.serverId } ?: run {
            _state.update { it.copy(actionMessage = UiState.Failure("服务器记录缺失，请重新添加")) }
            return
        }
        resetTransientState()
        _state.update { it.copy(submitting = true, actionMessage = null) }
        val previousKey = sessions.activeAccount?.key
        val switched = runCatching { sessions.switchTo(account.key, server.baseUrl) }
        val restored = switched.getOrDefault(false)
        val failure = switched.exceptionOrNull()
        // switchTo activates the namespace before it can read the stored
        // session, so a refused restore leaves that empty namespace active with
        // no live channel (D-A-476, same family as D-A-450). Abandon it and put
        // the last-active marker back on the account that still has a usable
        // session; otherwise a cold start would try this dead account first and
        // give up while another account could have been restored.
        val refusedTarget = !restored && sessions.activeAccount?.key == account.key
        if (refusedTarget) {
            runCatching { sessions.abandonActiveSession() }
            if (previousKey != null) runCatching { registry.setLastActive(previousKey) }
        }
        _state.update {
            it.copy(
                submitting = false,
                selectedServer = server,
                activeAccount = sessions.activeAccount,
                // An account whose stored session is missing or unreadable
                // cannot work: every later request would fail with "please log
                // in again" while the home screen offers no way to do so
                // (D-A-404). Land on the auth page for the same server instead
                // of a dead home screen.
                screen = if (restored) AppScreen.Home else AppScreen.Auth,
                // D-A-505: `auth` is account-level; the login banner must not
                // keep the account being left.
                auth = null,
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
                personalSpace = null,
                personalSpaceAccountId = null,
                personalSpaceCursor = null,
                personalSpaceHasMore = false,
                personalSpaceLoadingMore = false,
                moments = null,
                openedMoment = null,
                groups = null,
                openedGroup = null,
                groupMembers = null,
                groupBusy = false,
                groupAction = null,
                actionMessage = when {
                    failure != null -> UiState.Failure(
                        "切换账号失败：${failure.message ?: "本地会话不可用"}",
                    )
                    restored -> UiState.Content("已切换到 ${account.displayName}")
                    else -> UiState.Failure("该账号需要重新登录")
                },
            )
        }
        if (restored) loadProfile() else Unit
    }

    fun signOut() {
        resetTransientState()
        val failure = runCatching { sessions.signOut() }.exceptionOrNull()
        _state.update {
            it.copy(
                activeAccount = null,
                accounts = registry.accounts(),
                // D-A-505: the login page must not show the signed-out account.
                auth = null,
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
                personalSpace = null,
                personalSpaceAccountId = null,
                personalSpaceCursor = null,
                personalSpaceHasMore = false,
                personalSpaceLoadingMore = false,
                moments = null,
                openedMoment = null,
                groups = null,
                openedGroup = null,
                groupMembers = null,
                groupBusy = false,
                groupAction = null,
                screen = AppScreen.Auth,
                actionMessage = if (failure == null) {
                    UiState.Content("已退出当前账号")
                } else {
                    UiState.Failure("本地会话清理失败：${failure.message ?: "请重试"}")
                },
            )
        }
    }

    // ---------------------------------------------------------------- moments (T-P4-06)

    fun openMoments() {
        _state.update { it.copy(screen = AppScreen.Moments, momentAction = null) }
        loadMoments()
    }

    fun loadMoments(loadMore: Boolean = false) {
        val (server, token) = context() ?: return
        if (loadMore && (!_state.value.momentHasMore || _state.value.momentsLoadingMore)) return
        val existing = (_state.value.moments as? UiState.Content)?.value.orEmpty()
        val cursor = if (loadMore) _state.value.momentCursor else null
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++momentLoadToken
        _state.update {
            it.copy(
                moments = if (loadMore) it.moments else UiState.Loading,
                momentsLoadingMore = loadMore,
            )
        }
        scope.launch {
            when (val result = momentFeed.moments(server.baseUrl, token, cursor)) {
                is ApiResult.Success -> {
                    if (!ownsMomentFeed(loadToken, accountKey)) return@launch
                    val merged = if (loadMore) {
                        MomentFeed.merge(existing, result.value.value.items)
                    } else {
                        MomentFeed.sort(result.value.value.items)
                    }
                    _state.update {
                        it.copy(
                            moments = if (merged.isEmpty()) UiState.Empty else UiState.Content(merged),
                            momentCursor = result.value.nextCursor,
                            momentHasMore = result.value.hasMore,
                            momentsLoadingMore = false,
                        )
                    }
                }
                is ApiResult.Failure -> {
                    if (!ownsMomentFeed(loadToken, accountKey)) return@launch
                    _state.update {
                        it.copy(
                            moments = if (loadMore) it.moments else result.error.toUiState(),
                            momentsLoadingMore = false,
                        )
                    }
                }
            }
        }
    }

    /** True only for the newest moments-feed request of the still-active account (D-A-362). */
    private fun ownsMomentFeed(loadToken: Int, accountKey: ServerAccountKey?): Boolean =
        loadToken == momentLoadToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey

    fun openMomentDetail(moment: MomentView) {
        val parent = _state.value.screen
        momentAudienceKey = null
        _state.update {
            it.copy(
                screen = AppScreen.MomentDetail,
                openedMoment = UiState.Loading,
                momentDetailParent = if (parent == AppScreen.MomentDetail) it.momentDetailParent else parent,
                momentAction = null,
            )
        }
        loadMomentDetail(moment.momentId)
    }

    fun loadMomentDetail(momentId: String? = null) {
        val (server, token) = context() ?: return
        val id = momentId ?: (_state.value.openedMoment as? UiState.Content)?.value?.momentId ?: return
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++momentDetailLoadToken
        momentDetailTargetId = id
        _state.update { it.copy(openedMoment = UiState.Loading) }
        scope.launch {
            val result = momentActions.momentDetail(server.baseUrl, token, id)
            // D-A-367: only the newest detail read for the moment still open
            // under the same account may write back. A late read from the
            // previous account, or from a detail the user has since replaced,
            // is dropped instead of overwriting the current page and feed.
            if (!ownsMomentDetail(loadToken, accountKey, id)) return@launch
            when (result) {
                is ApiResult.Success -> _state.update {
                    it.copy(
                        openedMoment = UiState.Content(result.value),
                        moments = upsertFeed(it.moments, result.value),
                        personalSpace = upsertFeed(it.personalSpace, result.value),
                    )
                }
                is ApiResult.Failure -> _state.update { it.copy(openedMoment = result.error.toUiState()) }
            }
        }
    }

    /** True only for the newest detail read of the still-active account (D-A-367). */
    private fun ownsMomentDetail(
        loadToken: Int,
        accountKey: ServerAccountKey?,
        momentId: String,
    ): Boolean =
        loadToken == momentDetailLoadToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey &&
            momentDetailTargetId == momentId

    /** Opens the composer and restores the server draft plus the locally kept audience. */
    fun openMomentComposer() {
        val (server, token) = context() ?: return
        val local = momentDrafts.load()
        val localAudience = local?.let {
            MomentAudienceChoice(it.audienceScope, it.targetAccountIds)
        } ?: MomentAudienceChoice()
        val restored = local?.let {
            MomentComposerState.restore(it.content, it.mediaIds, localAudience)
        } ?: MomentComposerState(audience = localAudience)
        composerLocalEdited = false
        momentPublishKey = null
        momentDraftKey = null
        _state.update {
            it.copy(
                screen = AppScreen.MomentComposer,
                composer = restored,
                composerBusy = false,
                composerError = null,
                composerNotice = if (restored.isEmpty) null else UiState.Content("已恢复未发布的草稿"),
            )
        }
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++composerDraftLoadToken
        scope.launch {
            when (val result = momentActions.momentDraft(server.baseUrl, token)) {
                is ApiResult.Success -> {
                    val draft = result.value ?: return@launch
                    // D-A-370: a draft fetched for an older composer open, or
                    // for the account the user has since left, is dropped
                    // instead of overwriting the composer now on screen.
                    if (!ownsComposerDraft(loadToken, accountKey)) return@launch
                    _state.update { current ->
                        if (composerLocalEdited ||
                            loadToken != composerDraftLoadToken ||
                            accountKey == null ||
                            current.activeAccount?.key != accountKey ||
                            current.screen != AppScreen.MomentComposer
                        ) {
                            return@update current
                        }
                        val audienceNow = momentDrafts.loadIfActive(accountKey)?.let {
                            MomentAudienceChoice(it.audienceScope, it.targetAccountIds)
                        } ?: current.composer.audience
                        current.copy(
                            composer = MomentComposerState.restore(draft.content, draft.mediaIds, audienceNow),
                            composerNotice = UiState.Content("已恢复未发布的草稿"),
                        )
                    }
                }
                is ApiResult.Failure -> {
                    if (!ownsComposerDraft(loadToken, accountKey)) return@launch
                    _state.update {
                        if (composerLocalEdited) it else it.copy(composerNotice = result.error.toUiState())
                    }
                }
            }
        }
    }

    /** True only for the newest composer open of the still-active account (D-A-370). */
    private fun ownsComposerDraft(
        loadToken: Int,
        accountKey: ServerAccountKey?,
    ): Boolean =
        loadToken == composerDraftLoadToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey &&
            _state.value.screen == AppScreen.MomentComposer

    /** True only for the newest draft save of the still-active composer account (D-A-370). */
    private fun ownsComposerSave(
        saveToken: Int,
        accountKey: ServerAccountKey?,
    ): Boolean =
        saveToken == composerSaveToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey &&
            _state.value.screen == AppScreen.MomentComposer

    fun editMomentContent(text: String) {
        composerLocalEdited = true
        momentPublishKey = null
        momentDraftKey = null
        _state.update {
            it.copy(composer = it.composer.withContent(text), composerError = null)
        }
        persistComposerDraft()
    }

    fun chooseMomentAudience(scope: MomentAudienceScope) {
        composerLocalEdited = true
        momentPublishKey = null
        val choice = _state.value.composer.audience.copy(scope = scope)
        _state.update {
            it.copy(composer = it.composer.withAudience(choice), composerError = null)
        }
        persistComposerDraft()
    }

    fun setMomentAudienceTargets(ids: List<String>) {
        composerLocalEdited = true
        momentPublishKey = null
        val choice = MomentAudienceChoice(MomentAudienceScope.SPECIFIED, ids)
        _state.update {
            it.copy(composer = it.composer.withAudience(choice), composerError = null)
        }
        persistComposerDraft()
    }

    fun addMomentImage(mediaId: String) {
        composerLocalEdited = true
        momentPublishKey = null
        _state.update { it.copy(composer = it.composer.addImage(mediaId).first, composerError = null) }
        persistComposerDraft()
    }

    fun removeMomentImage(mediaId: String) {
        composerLocalEdited = true
        momentPublishKey = null
        _state.update { it.copy(composer = it.composer.removeImage(mediaId)) }
        persistComposerDraft()
    }

    fun moveMomentImageUp(mediaId: String) {
        composerLocalEdited = true
        _state.update { it.copy(composer = it.composer.moveImageUp(mediaId)) }
        persistComposerDraft()
    }

    fun moveMomentImageDown(mediaId: String) {
        composerLocalEdited = true
        _state.update { it.copy(composer = it.composer.moveImageDown(mediaId)) }
        persistComposerDraft()
    }

    fun saveMomentDraft() {
        val error = _state.value.composer.validationError()
        if (error != null) {
            _state.update { it.copy(composerError = error.message) }
            return
        }
        val (server, token) = context() ?: return
        if (_state.value.composerBusy) return
        val key = momentDraftKey ?: UuidV7.newId().also { momentDraftKey = it }
        val accountKey = _state.value.activeAccount?.key
        val saveToken = ++composerSaveToken
        persistComposerDraft()
        _state.update { it.copy(composerBusy = true, composerError = null, composerNotice = UiState.Loading) }
        scope.launch {
            when (
                val result = momentActions.saveMomentDraft(
                    server.baseUrl,
                    token,
                    _state.value.composer.toDraftRequest(),
                    key,
                )
            ) {
                is ApiResult.Success -> {
                    if (!ownsComposerSave(saveToken, accountKey)) return@launch
                    _state.update { it.copy(composerBusy = false, composerNotice = UiState.Content("草稿已保存")) }
                }
                is ApiResult.Failure -> {
                    if (!ownsComposerSave(saveToken, accountKey)) return@launch
                    _state.update { it.copy(composerBusy = false, composerNotice = result.error.toUiState()) }
                }
            }
        }
    }

    fun publishMoment() {
        val composer = _state.value.composer
        val error = composer.validationError()
        if (error != null) {
            _state.update { it.copy(composerError = error.message) }
            return
        }
        val (server, token) = context() ?: return
        if (_state.value.composerBusy) return
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++momentMutationToken
        val key = momentPublishKey ?: UuidV7.newId().also { momentPublishKey = it }
        persistComposerDraft()
        _state.update { it.copy(composerBusy = true, composerError = null, composerNotice = UiState.Loading) }
        scope.launch {
            val result = momentActions.publishMoment(server.baseUrl, token, composer.toPublishRequest(), key)
            // D-A-367: a publish that completes after the user switched accounts
            // must not touch the next account's composer, draft keys or feed.
            if (!ownsMomentMutation(mutationToken, accountKey)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    momentPublishKey = null
                    momentDraftKey = null
                    // D-A-523: clear only if accountKey is still active inside
                    // AccountScopedStore's monitor, never wiping another account.
                    if (accountKey != null) momentDrafts.clearIfActive(accountKey)
                    // A published moment supersedes the server draft; best effort, not a user-visible step.
                    runCatching { api.deleteMomentDraft(server.baseUrl, token, UuidV7.newId()) }
                    // D-A-523: deleteMomentDraft is a suspension point; re-verify
                    // ownership inside CAS so a switch during cleanup never
                    // hijacks the new account's screen or injects Alice's moment.
                    _state.update { current ->
                        if (mutationToken != momentMutationToken ||
                            accountKey == null ||
                            current.activeAccount?.key != accountKey
                        ) {
                            return@update current
                        }
                        current.copy(
                            screen = AppScreen.Moments,
                            composer = MomentComposerState(),
                            composerBusy = false,
                            composerNotice = null,
                            moments = upsertFeed(current.moments ?: UiState.Empty, result.value),
                            momentAction = UiState.Content("动态已发布"),
                        )
                    }
                }
                is ApiResult.Failure -> {
                    // FR-MOM-008: a failed publish keeps a recoverable draft on both sides.
                    runCatching {
                        api.saveMomentDraft(server.baseUrl, token, composer.toDraftRequest(), momentDraftKey ?: UuidV7.newId())
                    }
                    _state.update { current ->
                        if (mutationToken != momentMutationToken ||
                            accountKey == null ||
                            current.activeAccount?.key != accountKey
                        ) {
                            return@update current
                        }
                        current.copy(composerBusy = false, composerNotice = result.error.toUiState())
                    }
                }
            }
        }
    }

    fun discardMomentDraft() {
        val (server, token) = context() ?: return
        momentDrafts.clear()
        momentPublishKey = null
        momentDraftKey = null
        _state.update {
            it.copy(composer = MomentComposerState(), composerError = null, composerNotice = null)
        }
        scope.launch { runCatching { api.deleteMomentDraft(server.baseUrl, token, UuidV7.newId()) } }
    }

    /** Author-only audience change (FR-MOM-014); resets the detail page to the new snapshot. */
    fun updateMomentAudience(audienceScope: MomentAudienceScope, targetAccountIds: List<String> = emptyList()) {
        val (server, token) = context() ?: return
        val moment = (_state.value.openedMoment as? UiState.Content)?.value ?: return
        val choice = MomentAudienceChoice(audienceScope, targetAccountIds).normalized()
        if (choice.scope == MomentAudienceScope.SPECIFIED && choice.targetAccountIds.isEmpty()) {
            _state.update {
                it.copy(momentAction = UiState.Failure(MomentComposerError.SPECIFIED_NEEDS_TARGET.message))
            }
            return
        }
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++momentMutationToken
        val key = momentAudienceKey ?: UuidV7.newId().also { momentAudienceKey = it }
        _state.update { it.copy(momentAction = UiState.Loading) }
        scope.launch {
            val result = momentActions.updateMomentAudience(
                server.baseUrl,
                token,
                moment.momentId,
                choice.toSpec(),
                key,
            )
            // D-A-367: a late audience result from the previous account must not
            // rewrite the next account's detail page or banner.
            if (!ownsMomentMutation(mutationToken, accountKey)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    momentAudienceKey = null
                    _state.update {
                        it.copy(
                            openedMoment = UiState.Content(result.value),
                            moments = upsertFeed(it.moments, result.value),
                            personalSpace = upsertFeed(it.personalSpace, result.value),
                            momentAction = UiState.Content("受众已更新：${MomentFeed.audienceLabel(result.value)}"),
                        )
                    }
                }
                is ApiResult.Failure -> _state.update { it.copy(momentAction = result.error.toUiState()) }
            }
        }
    }

    fun deleteMoment(momentId: String) {
        val (server, token) = context() ?: return
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++momentMutationToken
        _state.update { it.copy(momentAction = UiState.Loading) }
        scope.launch {
            val result = momentActions.deleteMoment(server.baseUrl, token, momentId, UuidV7.newId())
            // D-A-367: a late delete result from the previous account must not
            // remove an identically keyed moment from the next account's feed.
            if (!ownsMomentMutation(mutationToken, accountKey)) return@launch
            when (result) {
                is ApiResult.Success -> _state.update {
                    it.copy(
                        screen = it.momentDetailParent,
                        openedMoment = null,
                        moments = removeFromFeed(it.moments, momentId),
                        personalSpace = removeFromFeed(it.personalSpace, momentId),
                        momentAction = UiState.Content("动态已删除"),
                    )
                }
                is ApiResult.Failure -> _state.update { it.copy(momentAction = result.error.toUiState()) }
            }
        }
    }

    /** True only for the newest moment mutation of the still-active account (D-A-367). */
    private fun ownsMomentMutation(actionToken: Int, accountKey: ServerAccountKey?): Boolean =
        actionToken == momentMutationToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey

    fun openPersonalSpace(accountId: String) {
        _state.update {
            it.copy(
                screen = AppScreen.PersonalSpace,
                personalSpaceAccountId = accountId,
                personalSpace = UiState.Loading,
                personalSpaceCursor = null,
                personalSpaceHasMore = false,
                momentAction = null,
            )
        }
        loadPersonalSpace()
    }

    fun loadPersonalSpace(loadMore: Boolean = false) {
        val (server, token) = context() ?: return
        val accountId = _state.value.personalSpaceAccountId ?: return
        if (loadMore && (!_state.value.personalSpaceHasMore || _state.value.personalSpaceLoadingMore)) return
        val existing = (_state.value.personalSpace as? UiState.Content)?.value.orEmpty()
        val cursor = if (loadMore) _state.value.personalSpaceCursor else null
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++personalSpaceLoadToken
        _state.update {
            it.copy(
                personalSpace = if (loadMore) it.personalSpace else UiState.Loading,
                personalSpaceLoadingMore = loadMore,
            )
        }
        scope.launch {
            val result = personalSpaceFeed.personalSpace(
                server.baseUrl,
                token,
                accountId,
                cursor,
                OpenchatApiClient.DEFAULT_PAGE_SIZE,
            )
            // D-A-366: only the newest request for the target still open under
            // the same account may write back. Late pages from the previous
            // account/target are dropped rather than merged into the next one.
            if (!ownsPersonalSpace(loadToken, accountKey, accountId)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    val merged = if (loadMore) {
                        MomentFeed.merge(existing, result.value.value.items)
                    } else {
                        MomentFeed.sort(result.value.value.items)
                    }
                    _state.update {
                        it.copy(
                            personalSpace = if (merged.isEmpty()) UiState.Empty else UiState.Content(merged),
                            personalSpaceCursor = result.value.nextCursor,
                            personalSpaceHasMore = result.value.hasMore,
                            personalSpaceLoadingMore = false,
                        )
                    }
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(
                        personalSpace = if (loadMore) it.personalSpace else result.error.toUiState(),
                        personalSpaceLoadingMore = false,
                    )
                }
            }
        }
    }

    /**
     * A personal-space page may be written only if it belongs to the newest
     * request, the active account is the one it was requested for, and the
     * target account is still the one the user has open (D-A-366).
     */
    private fun ownsPersonalSpace(
        loadToken: Int,
        accountKey: ServerAccountKey?,
        targetAccountId: String,
    ): Boolean =
        loadToken == personalSpaceLoadToken &&
            _state.value.activeAccount?.key == accountKey &&
            _state.value.personalSpaceAccountId == targetAccountId

    fun dismissMomentAction() {
        _state.update { it.copy(momentAction = null) }
    }

    private fun persistComposerDraft() {
        val composer = _state.value.composer
        if (composer.isEmpty) {
            momentDrafts.clear()
            return
        }
        val audience = composer.audience.normalized()
        momentDrafts.save(
            MomentDraftMemory(
                content = composer.content,
                mediaIds = composer.mediaIds,
                audienceScope = audience.scope,
                targetAccountIds = audience.targetAccountIds,
            ),
        )
    }

    private fun upsertFeed(
        state: UiState<List<MomentView>>?,
        moment: MomentView,
    ): UiState<List<MomentView>>? = when (state) {
        is UiState.Content -> UiState.Content(MomentFeed.upsert(state.value, moment))
        UiState.Empty -> UiState.Content(listOf(moment))
        else -> state
    }

    private fun removeFromFeed(
        state: UiState<List<MomentView>>?,
        momentId: String,
    ): UiState<List<MomentView>>? {
        if (state !is UiState.Content) return state
        val remaining = MomentFeed.remove(state.value, momentId)
        return if (remaining.isEmpty()) UiState.Empty else UiState.Content(remaining)
    }

    // ---------------------------------------------------------------- helpers

    // ---------------------------------------------------------------- groups (T-P6-10)

    private val deletionFlow = DeletionFlow()

    fun openGroups() {
        // Leaving the detail page invalidates any in-flight detail read, so a
        // late response cannot silently repopulate the page just left (D-A-369).
        groupDetailLoadToken++
        groupDetailTargetId = null
        _state.update {
            it.copy(
                screen = AppScreen.Groups,
                openedGroup = null,
                groupMembers = null,
                groupBusy = false,
                groupAction = null,
            )
        }
        loadGroups()
    }

    fun loadGroups() {
        val (server, token) = context() ?: return
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++groupListLoadToken
        _state.update { it.copy(groups = UiState.Loading) }
        scope.launch {
            when (val result = groupActions.groups(server.baseUrl, token)) {
                is ApiResult.Success -> {
                    if (!ownsGroupList(loadToken, accountKey)) return@launch
                    _state.update {
                        it.copy(
                            groups = if (result.value.items.isEmpty()) {
                                UiState.Empty
                            } else {
                                UiState.Content(result.value.items)
                            },
                        )
                    }
                }
                is ApiResult.Failure -> {
                    if (!ownsGroupList(loadToken, accountKey)) return@launch
                    _state.update { it.copy(groups = result.error.toUiState()) }
                }
            }
        }
    }

    fun onGroupNewNameChange(value: String) {
        _state.update { it.copy(groupNewNameDraft = value) }
    }

    fun onGroupNewMembersChange(value: String) {
        _state.update { it.copy(groupNewMembersDraft = value) }
    }

    /** Splits the comma/space separated account ids and drops duplicates. */
    fun createGroup() {
        val (server, token) = context() ?: return
        if (_state.value.groupBusy) return
        val name = GroupConsole.normalizeName(_state.value.groupNewNameDraft)
        GroupConsole.nameError(name)?.let { message ->
            _state.update { it.copy(groupAction = UiState.Failure(message)) }
            return
        }
        val members = _state.value.groupNewMembersDraft
            .split(',', '，', ' ', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++groupMutationToken
        _state.update { it.copy(groupBusy = true, groupAction = null) }
        scope.launch {
            val result = groupActions.createGroup(
                server.baseUrl,
                token,
                GroupCreateRequest(name, members),
                UuidV7.newId(),
            )
            if (!ownsGroupMutation(mutationToken, accountKey)) return@launch
            _state.update { current ->
                when (result) {
                    is ApiResult.Success -> current.copy(
                        groupBusy = false,
                        groupNewNameDraft = "",
                        groupNewMembersDraft = "",
                        groupAction = UiState.Content("群「${result.value.name}」已创建"),
                    )
                    is ApiResult.Failure -> current.copy(
                        groupBusy = false,
                        groupAction = result.error.toUiState(),
                    )
                }
            }
            if (result is ApiResult.Success) loadGroups()
        }
    }

    fun onGroupJoinDraftChange(value: String) {
        _state.update { it.copy(groupJoinDraft = value) }
    }

    /** Accepts an invite for the active account; the invite row is created by another member. */
    fun acceptGroupInvite() {
        val (server, token) = context() ?: return
        if (_state.value.groupBusy) return
        val accountId = _state.value.activeAccount?.key?.accountId
        if (accountId == null) {
            _state.update { it.copy(groupAction = UiState.Failure("当前没有活动账号")) }
            return
        }
        val conversationId = _state.value.groupJoinDraft.trim()
        if (conversationId.isEmpty()) {
            _state.update { it.copy(groupAction = UiState.Failure("请输入群会话 ID")) }
            return
        }
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++groupMutationToken
        _state.update { it.copy(groupBusy = true, groupAction = null) }
        scope.launch {
            val result = groupActions.acceptGroupInvite(
                server.baseUrl,
                token,
                conversationId,
                GroupInviteAcceptRequest(accountId),
                UuidV7.newId(),
            )
            if (!ownsGroupMutation(mutationToken, accountKey)) return@launch
            _state.update { current ->
                when (result) {
                    is ApiResult.Success -> current.copy(
                        groupBusy = false,
                        groupJoinDraft = "",
                        groupAction = UiState.Content("已加入该群"),
                    )
                    is ApiResult.Failure -> current.copy(
                        groupBusy = false,
                        groupAction = result.error.toUiState(),
                    )
                }
            }
            if (result is ApiResult.Success) loadGroups()
        }
    }

    fun openGroup(group: GroupView) {
        _state.update {
            it.copy(
                screen = AppScreen.GroupManagement,
                openedGroup = UiState.Content(group),
                groupMembers = UiState.Loading,
                groupRenameDraft = group.name,
                groupInviteDraft = "",
                groupAction = null,
                groupBusy = false,
            )
        }
        loadGroupDetail(group.conversationId)
    }

    fun loadGroupDetail(conversationId: String? = null) {
        val (server, token) = context() ?: return
        val id = conversationId
            ?: (_state.value.openedGroup as? UiState.Content)?.value?.conversationId
            ?: return
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++groupDetailLoadToken
        groupDetailTargetId = id
        _state.update { it.copy(openedGroup = UiState.Loading, groupMembers = UiState.Loading) }
        scope.launch {
            when (val groupResult = groupActions.group(server.baseUrl, token, id)) {
                is ApiResult.Success -> {
                    if (!ownsGroupDetail(loadToken, accountKey, id)) return@launch
                    _state.update {
                        it.copy(openedGroup = UiState.Content(groupResult.value))
                    }
                }
                is ApiResult.Failure -> {
                    if (!ownsGroupDetail(loadToken, accountKey, id)) return@launch
                    _state.update {
                        it.copy(
                            openedGroup = groupResult.error.toUiState(),
                            groupMembers = groupResult.error.toUiState(),
                        )
                    }
                    return@launch
                }
            }
            when (
                val membersResult = groupActions.groupMembers(
                    server.baseUrl,
                    token,
                    id,
                    includeInactive = _state.value.groupIncludeInactive,
                )
            ) {
                is ApiResult.Success -> {
                    if (!ownsGroupDetail(loadToken, accountKey, id)) return@launch
                    _state.update {
                        it.copy(
                            groupMembers = if (membersResult.value.items.isEmpty()) {
                                UiState.Empty
                            } else {
                                UiState.Content(membersResult.value.items)
                            },
                        )
                    }
                }
                is ApiResult.Failure -> {
                    if (!ownsGroupDetail(loadToken, accountKey, id)) return@launch
                    _state.update {
                        it.copy(groupMembers = membersResult.error.toUiState())
                    }
                }
            }
        }
    }

    /** A group list may be written only for the newest read of the same account (D-A-369). */
    private fun ownsGroupList(loadToken: Int, accountKey: ServerAccountKey?): Boolean =
        accountKey != null &&
            loadToken == groupListLoadToken &&
            _state.value.activeAccount?.key == accountKey

    /**
     * A group detail / member list may be written only for the newest read,
     * the same account, and the group still open on screen (D-A-369).
     */
    private fun ownsGroupDetail(
        loadToken: Int,
        accountKey: ServerAccountKey?,
        conversationId: String,
    ): Boolean =
        accountKey != null &&
            loadToken == groupDetailLoadToken &&
            _state.value.activeAccount?.key == accountKey &&
            groupDetailTargetId == conversationId

    /**
     * A group mutation result may be written only for the newest mutation, the
     * same account, and — for mutations scoped to one group — the group still
     * open on screen (D-A-369).
     */
    private fun ownsGroupMutation(
        mutationToken: Int,
        accountKey: ServerAccountKey?,
        conversationId: String? = null,
    ): Boolean =
        accountKey != null &&
            mutationToken == groupMutationToken &&
            _state.value.activeAccount?.key == accountKey &&
            (
                conversationId == null ||
                    (_state.value.openedGroup as? UiState.Content)?.value?.conversationId == conversationId
                )

    fun toggleGroupInactive() {
        _state.update { it.copy(groupIncludeInactive = !it.groupIncludeInactive) }
        loadGroupDetail()
    }

    fun onGroupRenameDraftChange(value: String) {
        _state.update { it.copy(groupRenameDraft = value) }
    }

    fun onGroupInviteDraftChange(value: String) {
        _state.update { it.copy(groupInviteDraft = value) }
    }

    private fun currentViewer(): openchat.client.android.groups.GroupViewer? {
        val group = (_state.value.openedGroup as? UiState.Content)?.value ?: return null
        val members = (_state.value.groupMembers as? UiState.Content)?.value ?: return null
        val accountId = _state.value.activeAccount?.key?.accountId ?: return null
        return GroupConsole.viewer(group, members, accountId)
    }

    fun renameOpenedGroup() {
        val (server, token) = context() ?: return
        val group = (_state.value.openedGroup as? UiState.Content)?.value ?: return
        if (_state.value.groupBusy) return
        if (!GroupConsole.canRename(currentViewer())) {
            _state.update { it.copy(groupAction = UiState.Failure("当前角色不能修改群名称")) }
            return
        }
        val name = GroupConsole.normalizeName(_state.value.groupRenameDraft)
        GroupConsole.nameError(name)?.let { message ->
            _state.update { it.copy(groupAction = UiState.Failure(message)) }
            return
        }
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++groupMutationToken
        _state.update { it.copy(groupBusy = true, groupAction = null) }
        scope.launch {
            val result = groupActions.renameGroup(
                server.baseUrl,
                token,
                group.conversationId,
                GroupRenameRequest(name),
                UuidV7.newId(),
            )
            if (!ownsGroupMutation(mutationToken, accountKey, group.conversationId)) return@launch
            _state.update { current ->
                when (result) {
                    is ApiResult.Success -> current.copy(
                        groupBusy = false,
                        openedGroup = UiState.Content(result.value),
                        groupRenameDraft = result.value.name,
                        groupAction = UiState.Content("群名称已更新"),
                    )
                    is ApiResult.Failure -> current.copy(
                        groupBusy = false,
                        groupAction = result.error.toUiState(),
                    )
                }
            }
        }
    }

    fun inviteGroupMember() {
        val (server, token) = context() ?: return
        val group = (_state.value.openedGroup as? UiState.Content)?.value ?: return
        if (_state.value.groupBusy) return
        if (!GroupConsole.canInvite(currentViewer())) {
            _state.update { it.copy(groupAction = UiState.Failure("当前角色不能邀请成员")) }
            return
        }
        val accountId = _state.value.groupInviteDraft.trim()
        if (accountId.isEmpty()) {
            _state.update { it.copy(groupAction = UiState.Failure("请输入要邀请的账号 ID")) }
            return
        }
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++groupMutationToken
        _state.update { it.copy(groupBusy = true, groupAction = null) }
        scope.launch {
            val result = groupActions.inviteGroupMember(
                server.baseUrl,
                token,
                group.conversationId,
                GroupInviteRequest(accountId),
                UuidV7.newId(),
            )
            if (!ownsGroupMutation(mutationToken, accountKey, group.conversationId)) return@launch
            _state.update { current ->
                when (result) {
                    is ApiResult.Success -> current.copy(
                        groupBusy = false,
                        groupInviteDraft = "",
                        groupAction = UiState.Content("邀请已提交"),
                    )
                    is ApiResult.Failure -> current.copy(
                        groupBusy = false,
                        groupAction = result.error.toUiState(),
                    )
                }
            }
            if (result is ApiResult.Success) loadGroupDetail()
        }
    }

    fun changeGroupMemberRole(accountId: String, role: GroupRole) {
        val (server, token) = context() ?: return
        val group = (_state.value.openedGroup as? UiState.Content)?.value ?: return
        val target = (_state.value.groupMembers as? UiState.Content)?.value
            ?.firstOrNull { it.accountId == accountId } ?: return
        if (_state.value.groupBusy) return
        if (!GroupConsole.canChangeRole(currentViewer(), target, role)) {
            _state.update { it.copy(groupAction = UiState.Failure("当前角色不能修改该成员的角色")) }
            return
        }
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++groupMutationToken
        _state.update { it.copy(groupBusy = true, groupAction = null) }
        scope.launch {
            val result = groupActions.changeGroupMemberRole(
                server.baseUrl,
                token,
                group.conversationId,
                accountId,
                GroupRoleChangeRequest(role),
                UuidV7.newId(),
            )
            if (!ownsGroupMutation(mutationToken, accountKey, group.conversationId)) return@launch
            _state.update { current ->
                when (result) {
                    is ApiResult.Success -> current.copy(
                        groupBusy = false,
                        groupAction = UiState.Content("角色已更新"),
                    )
                    is ApiResult.Failure -> current.copy(
                        groupBusy = false,
                        groupAction = result.error.toUiState(),
                    )
                }
            }
            if (result is ApiResult.Success) loadGroupDetail()
        }
    }

    fun removeGroupMember(accountId: String) {
        val (server, token) = context() ?: return
        val group = (_state.value.openedGroup as? UiState.Content)?.value ?: return
        val target = (_state.value.groupMembers as? UiState.Content)?.value
            ?.firstOrNull { it.accountId == accountId } ?: return
        if (_state.value.groupBusy) return
        if (!GroupConsole.canRemove(currentViewer(), target)) {
            _state.update { it.copy(groupAction = UiState.Failure("当前角色不能移除该成员")) }
            return
        }
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++groupMutationToken
        _state.update { it.copy(groupBusy = true, groupAction = null) }
        scope.launch {
            val result = groupActions.removeGroupMember(
                server.baseUrl,
                token,
                group.conversationId,
                accountId,
                UuidV7.newId(),
            )
            if (!ownsGroupMutation(mutationToken, accountKey, group.conversationId)) return@launch
            _state.update { current ->
                when (result) {
                    is ApiResult.Success -> current.copy(
                        groupBusy = false,
                        groupAction = UiState.Content("成员已移除"),
                    )
                    is ApiResult.Failure -> current.copy(
                        groupBusy = false,
                        groupAction = result.error.toUiState(),
                    )
                }
            }
            if (result is ApiResult.Success) loadGroupDetail()
        }
    }

    fun leaveOpenedGroup() {
        val (server, token) = context() ?: return
        val group = (_state.value.openedGroup as? UiState.Content)?.value ?: return
        if (_state.value.groupBusy) return
        if (!GroupConsole.canLeave(currentViewer())) {
            _state.update { it.copy(groupAction = UiState.Failure("群主不能直接退群，请解散群")) }
            return
        }
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++groupMutationToken
        _state.update { it.copy(groupBusy = true, groupAction = null) }
        scope.launch {
            when (
                val result = groupActions.leaveGroup(
                    server.baseUrl,
                    token,
                    group.conversationId,
                    UuidV7.newId(),
                )
            ) {
                is ApiResult.Success -> {
                    if (!ownsGroupMutation(mutationToken, accountKey, group.conversationId)) {
                        return@launch
                    }
                    _state.update {
                        it.copy(
                            groupBusy = false,
                            screen = AppScreen.Groups,
                            openedGroup = null,
                            groupMembers = null,
                            groupAction = UiState.Content("已退出该群"),
                        )
                    }
                    loadGroups()
                }
                is ApiResult.Failure -> {
                    if (!ownsGroupMutation(mutationToken, accountKey, group.conversationId)) {
                        return@launch
                    }
                    _state.update {
                        it.copy(groupBusy = false, groupAction = result.error.toUiState())
                    }
                }
            }
        }
    }

    fun dissolveOpenedGroup() {
        val (server, token) = context() ?: return
        val group = (_state.value.openedGroup as? UiState.Content)?.value ?: return
        if (_state.value.groupBusy) return
        if (!GroupConsole.canDissolve(currentViewer())) {
            _state.update { it.copy(groupAction = UiState.Failure("只有群主可以解散群")) }
            return
        }
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++groupMutationToken
        _state.update { it.copy(groupBusy = true, groupAction = null) }
        scope.launch {
            when (
                val result = groupActions.dissolveGroup(
                    server.baseUrl,
                    token,
                    group.conversationId,
                    UuidV7.newId(),
                )
            ) {
                is ApiResult.Success -> {
                    if (!ownsGroupMutation(mutationToken, accountKey, group.conversationId)) {
                        return@launch
                    }
                    _state.update {
                        it.copy(
                            groupBusy = false,
                            screen = AppScreen.Groups,
                            openedGroup = null,
                            groupMembers = null,
                            groupAction = UiState.Content("群已解散"),
                        )
                    }
                    loadGroups()
                }
                is ApiResult.Failure -> {
                    if (!ownsGroupMutation(mutationToken, accountKey, group.conversationId)) {
                        return@launch
                    }
                    _state.update {
                        it.copy(groupBusy = false, groupAction = result.error.toUiState())
                    }
                }
            }
        }
    }

    /** Reuses the normal chat screen; group messages are the same message routes (H09). */
    fun openGroupChat(group: GroupView) {
        val members = (_state.value.groupMembers as? UiState.Content)?.value.orEmpty()
        val accountId = _state.value.activeAccount?.key?.accountId
        val viewer = accountId?.let { GroupConsole.viewer(group, members, it) }
        if (!GroupConsole.canOpenChat(viewer)) {
            _state.update { it.copy(groupAction = UiState.Failure("当前账号不是该群的有效成员")) }
            return
        }
        val summary = ConversationSummary(
            conversationId = group.conversationId,
            type = "group",
            counterpartAccountId = "",
            lastSeq = group.lastSeq,
            lastMessageAt = null,
            lastMessageSenderAccountId = null,
            lastMessageContent = null,
            unreadCount = 0,
            readPosition = null,
            createdAt = group.createdAt,
        )
        openChat(summary)
    }

    // ---------------------------------------------------------------- account status (T-P6-10)

    fun openAccountStatus() {
        _state.update { it.copy(screen = AppScreen.AccountStatus, actionMessage = null) }
        loadAccountStatus()
    }

    /** True only for the newest presence read of the still-active account (D-A-371). */
    private fun ownsAccountStatusLoad(
        loadToken: Int,
        accountKey: ServerAccountKey?,
    ): Boolean =
        loadToken == accountStatusLoadToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey

    /** True only for the newest presence mutation of the still-active account (D-A-371). */
    private fun ownsAccountStatusMutation(
        mutationToken: Int,
        accountKey: ServerAccountKey?,
    ): Boolean =
        mutationToken == accountStatusMutationToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey

    fun loadAccountStatus() {
        val (server, token) = context() ?: return
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++accountStatusLoadToken
        _state.update { it.copy(accountStatus = UiState.Loading) }
        scope.launch {
            val result = accountActions.accountStatus(server.baseUrl, token)
            if (!ownsAccountStatusLoad(loadToken, accountKey)) return@launch
            when (result) {
                is ApiResult.Success -> _state.update {
                    it.copy(accountStatus = UiState.Content(result.value))
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(accountStatus = result.error.toUiState())
                }
            }
        }
    }

    fun setPresence(choice: PresenceChoice) {
        val (server, token) = context() ?: return
        val current = (_state.value.accountStatus as? UiState.Content)?.value ?: return
        if (_state.value.accountStatusBusy) return
        if (!AccountStatusConsole.controlsEnabled(current)) {
            _state.update { it.copy(actionMessage = UiState.Failure("注销冷却期内不能手动修改在线状态")) }
            return
        }
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++accountStatusMutationToken
        _state.update { it.copy(accountStatusBusy = true, actionMessage = null) }
        scope.launch {
            val result = accountActions.updateAccountStatus(
                server.baseUrl,
                token,
                UpdateAccountStatusRequest(choice.wire),
                UuidV7.newId(),
            )
            if (!ownsAccountStatusMutation(mutationToken, accountKey)) return@launch
            _state.update { state ->
                when (result) {
                    is ApiResult.Success -> state.copy(
                        accountStatusBusy = false,
                        accountStatus = UiState.Content(result.value),
                        actionMessage = UiState.Content("在线状态已更新为${choice.label}"),
                    )
                    is ApiResult.Failure -> state.copy(
                        accountStatusBusy = false,
                        actionMessage = result.error.toUiState(),
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- account deletion (T-P6-10)

    fun openAccountDeletion() {
        _state.update { it.copy(screen = AppScreen.AccountDeletion, deletionAction = null) }
        loadAccountDeletion()
    }

    /** True only for the newest deletion read of the still-active account (D-A-371). */
    private fun ownsAccountDeletionLoad(
        loadToken: Int,
        accountKey: ServerAccountKey?,
    ): Boolean =
        loadToken == accountDeletionLoadToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey &&
            _state.value.screen == AppScreen.AccountDeletion

    /** True only for the newest deletion mutation of the still-active account (D-A-371). */
    private fun ownsAccountDeletionMutation(
        mutationToken: Int,
        accountKey: ServerAccountKey?,
    ): Boolean =
        mutationToken == accountDeletionMutationToken &&
            accountKey != null &&
            _state.value.activeAccount?.key == accountKey &&
            _state.value.screen == AppScreen.AccountDeletion

    fun loadAccountDeletion() {
        val (server, token) = context() ?: return
        val accountKey = _state.value.activeAccount?.key
        val loadToken = ++accountDeletionLoadToken
        _state.update { it.copy(accountDeletion = UiState.Loading) }
        scope.launch {
            val result = accountActions.accountDeletion(server.baseUrl, token)
            if (!ownsAccountDeletionLoad(loadToken, accountKey)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    val view = result.value
                    deletionFlow.reset()
                    val flowState = when (view.status) {
                        openchat.contracts.model.DeletionStatus.COOLING ->
                            DeletionFlowState.Cooling(view.remainingSeconds, view.cooldownEndsAt)
                        openchat.contracts.model.DeletionStatus.COMPLETED ->
                            DeletionFlowState.Completed
                        openchat.contracts.model.DeletionStatus.NONE -> DeletionFlowState.Idle
                    }
                    deletionFlow.restore(flowState)
                    _state.update {
                        it.copy(
                            accountDeletion = UiState.Content(view),
                            deletionFlow = flowState,
                        )
                    }
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(accountDeletion = result.error.toUiState())
                }
            }
        }
    }

    /**
     * Step one: the server's notice is shown, then a one-time confirmation
     * token is requested. The token never leaves this view model.
     */
    fun startDeletion() {
        val (server, token) = context() ?: return
        val view = (_state.value.accountDeletion as? UiState.Content)?.value ?: return
        if (_state.value.deletionBusy) return
        if (view.status != openchat.contracts.model.DeletionStatus.NONE) return
        val notice = view.irreversibleNotice?.takeIf { it.isNotBlank() }
            ?: AccountDeletionConsole.FALLBACK_NOTICE
        deletionFlow.reset()
        deletionFlow.showNotice(notice)
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++accountDeletionMutationToken
        _state.update {
            it.copy(
                deletionBusy = true,
                deletionFlow = deletionFlow.state,
                deletionAction = null,
            )
        }
        scope.launch {
            val result = accountActions.requestDeletionConfirmation(server.baseUrl, token, UuidV7.newId())
            if (!ownsAccountDeletionMutation(mutationToken, accountKey)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    deletionFlow.issue(result.value)
                    _state.update {
                        it.copy(
                            deletionBusy = false,
                            deletionFlow = deletionFlow.state,
                            deletionAction = UiState.Content("确认凭证已签发，请核对影响范围后在有效期内确认"),
                        )
                    }
                }
                is ApiResult.Failure -> {
                    deletionFlow.fail((result.error.toUiState() as? UiState.Failure)?.message ?: "注销确认凭证签发失败")
                    _state.update {
                        it.copy(
                            deletionBusy = false,
                            deletionFlow = deletionFlow.state,
                            deletionAction = result.error.toUiState(),
                        )
                    }
                }
            }
        }
    }

    /** Step two: submits the held token; without one the route is never called. */
    fun confirmDeletion() {
        val (server, token) = context() ?: return
        if (_state.value.deletionBusy) return
        val confirmation = deletionFlow.token
        if (confirmation == null) {
            _state.update { it.copy(deletionAction = UiState.Failure("确认凭证缺失，请重新获取")) }
            return
        }
        if (!deletionFlow.markSubmitting()) return
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++accountDeletionMutationToken
        _state.update {
            it.copy(deletionBusy = true, deletionFlow = deletionFlow.state, deletionAction = null)
        }
        scope.launch {
            val result = accountActions.requestAccountDeletion(
                server.baseUrl,
                token,
                AccountDeletionRequest(confirmation),
                UuidV7.newId(),
            )
            if (!ownsAccountDeletionMutation(mutationToken, accountKey)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    deletionFlow.settle(result.value)
                    _state.update {
                        it.copy(
                            deletionBusy = false,
                            deletionFlow = deletionFlow.state,
                            accountDeletion = UiState.Content(result.value),
                            deletionAction = UiState.Content("注销已进入冷却期，可在冷却结束前撤销"),
                        )
                    }
                }
                is ApiResult.Failure -> {
                    val message = (result.error.toUiState() as? UiState.Failure)?.message ?: "注销请求失败"
                    deletionFlow.fail(message)
                    _state.update {
                        it.copy(
                            deletionBusy = false,
                            deletionFlow = deletionFlow.state,
                            deletionAction = result.error.toUiState(),
                        )
                    }
                }
            }
        }
    }

    fun cancelDeletion() {
        val (server, token) = context() ?: return
        if (_state.value.deletionBusy) return
        val accountKey = _state.value.activeAccount?.key
        val mutationToken = ++accountDeletionMutationToken
        _state.update { it.copy(deletionBusy = true, deletionAction = null) }
        scope.launch {
            val result = accountActions.cancelAccountDeletion(server.baseUrl, token, UuidV7.newId())
            if (!ownsAccountDeletionMutation(mutationToken, accountKey)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    deletionFlow.reset()
                    _state.update {
                        it.copy(
                            deletionBusy = false,
                            deletionFlow = deletionFlow.state,
                            accountDeletion = UiState.Content(result.value),
                            deletionAction = UiState.Content("注销申请已撤销，账号数据保留"),
                        )
                    }
                }
                is ApiResult.Failure -> _state.update {
                    it.copy(deletionBusy = false, deletionAction = result.error.toUiState())
                }
            }
        }
    }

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
        // Device id is device-level metadata (D-A-350): a failed commit must
        // not crash login / registration. The id still serves this request;
        // it is simply regenerated next launch if it never reached disk.
        store.putStringBestEffort(DEVICE_ID_KEY, created)
        return created
    }

    private companion object {
        const val DEVICE_ID_KEY = "openchat.device.id"

        /** Loopback probe: 10 attempts x 300 ms covers engine startup without a long UI stall. */
        const val PROBE_ATTEMPTS = 10
        const val PROBE_DELAY_MS = 300L

        /** In-memory voice clip cache bound (D-A-343, NIT-5). */
        const val VOICE_CLIP_CACHE_LIMIT = 20
    }
}

internal fun normalizeServerBaseUrl(raw: String): String {
    var s = raw.trim().trimEnd('/')
    when {
        s.endsWith("/console/app") -> s = s.removeSuffix("/console/app").trimEnd('/')
        s.endsWith("/console") -> s = s.removeSuffix("/console").trimEnd('/')
    }
    return s
}
