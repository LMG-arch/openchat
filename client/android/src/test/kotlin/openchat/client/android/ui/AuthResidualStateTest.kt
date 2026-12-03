package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import openchat.client.android.core.ApiResult
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.AuthGateway
import openchat.client.android.data.ConversationFeedGateway
import openchat.client.android.data.DraftStore
import openchat.client.android.data.HttpConversationFeedGateway
import openchat.client.android.data.HttpMessageSendGateway
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.KeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MessageSendGateway
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Paged
import openchat.client.android.data.PersistenceException
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.client.android.media.HttpMediaGateway
import openchat.client.android.media.ImagePickOutcome
import openchat.client.android.media.MediaGateway
import openchat.client.android.media.PickedImage
import openchat.client.android.media.VoiceClipCache
import openchat.client.android.media.VoiceRecorderPort
import openchat.client.android.media.VoiceRecordingState
import openchat.client.android.mode.AppRunMode
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.ConversationListPage
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaStatus
import openchat.contracts.model.MediaType
import openchat.contracts.model.MediaUploadRequest
import openchat.contracts.model.MessageStatus
import openchat.contracts.model.MessageView
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-505 (code review SUGGESTION-1).
 *
 * `auth` is account-level UI state: after a successful login it holds
 * `UiState.Content(AccountSummary)`, and `AuthScreen` renders it through
 * `MessageBanner`, which prints the data-class `toString()`. Sign-out and
 * account switch used to clear every other account-level field but leave
 * `auth` behind, so the login page of a shared device displayed the previous
 * account's key, display name and username.
 */
class AuthResidualStateTest {
    private val server = ServerProfile(
        "0190a000-0000-7000-8000-00000000000a",
        "本地",
        "http://127.0.0.1:1",
    )
    private val otherServer = ServerProfile(
        "0190a000-0000-7000-8000-00000000000b",
        "另一个服务器",
        "http://127.0.0.1:2",
    )
    private val aliceKey = ServerAccountKey(server.serverId, "0190a000-0000-7000-8000-0000000000a1")
    private val bobKey = ServerAccountKey(server.serverId, "0190a000-0000-7000-8000-0000000000b1")
    private val bob = AccountSummary(bobKey, "Bob", "bob")
    private val conversation = ConversationSummary(
        conversationId = "0190a000-0000-7000-8000-0000000000c1",
        type = "direct",
        counterpartAccountId = bobKey.accountId,
        unreadCount = 0,
        createdAt = "2026-01-01T00:00:00Z",
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var sessionsRef: SessionController? = null

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `signing out clears the login banner of the previous account`(): Unit = runBlocking {
        val vm = viewModel()
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.signOut()

        vm.state.value.auth shouldBe null
        vm.state.value.screen shouldBe AppScreen.Auth
    }

    @Test
    fun `switching accounts clears the login banner of the previous account`(): Unit = runBlocking {
        val vm = viewModel()
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.switchAccount(bob)

        vm.state.value.auth shouldBe null
        vm.state.value.screen shouldBe AppScreen.Home
    }

    @Test
    fun `signing out clears group drafts and the inactive-member filter`(): Unit = runBlocking {
        // D-A-507: group-form drafts are account-level text. The group list clears its
        // loaded data on switch but used to keep the previous account's typed group
        // name / member ids / invite id and its inactive-member filter.
        val vm = viewModel()
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.onGroupNewNameChange("前账号群名")
        vm.onGroupNewMembersChange("alice-id, bob-id")
        vm.onGroupJoinDraftChange("conv-previous")
        vm.toggleGroupInactive()
        vm.state.value.groupIncludeInactive shouldBe true

        vm.signOut()

        vm.state.value.groupNewNameDraft shouldBe ""
        vm.state.value.groupNewMembersDraft shouldBe ""
        vm.state.value.groupJoinDraft shouldBe ""
        vm.state.value.groupIncludeInactive shouldBe false
    }

    @Test
    fun `switching accounts clears the previous list paging context`(): Unit = runBlocking {
        // D-A-507: the visible lists were cleared but their cursor / has-more /
        // in-flight flag were not. A dropped page (token bumped by the switch) left
        // `conversationsLoadingMore` stuck true, and the previous cursor could page
        // the next account before its first refresh answered.
        val vm = viewModel(conversationFeed = FirstPageThenHangFeed())
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.openConversations()
        withTimeout(5_000) { while (vm.state.value.conversationCursor == null) delay(10) }
        vm.state.value.conversationHasMore shouldBe true
        vm.loadConversations(loadMore = true)
        withTimeout(5_000) { while (!vm.state.value.conversationsLoadingMore) delay(10) }

        vm.switchAccount(bob)

        vm.state.value.conversationCursor shouldBe null
        vm.state.value.conversationHasMore shouldBe false
        vm.state.value.conversationsLoadingMore shouldBe false
    }

    @Test
    fun `a login success superseded by a server switch neither homes nor keeps its session`(): Unit = runBlocking {
        // D-A-508: ownsAuth used to run only before the suspending registry /
        // session / live-channel work. Picking another server in that window let
        // the old attempt land Home as the old server's account.
        val factory = BlockingConnectionFactory()
        val vm = viewModel(connectionFactory = factory)
        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (!factory.entered.await(10, TimeUnit.MILLISECONDS)) delay(10) }

        vm.selectServer(otherServer)
        factory.release.countDown()
        val sessions = requireNotNull(sessionsRef)
        withTimeout(5_000) {
            while (vm.state.value.screen != AppScreen.Home && sessions.activeAccount != null) delay(10)
        }
        delay(100)

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.auth !is UiState.Content<AccountSummary>
        // signOut() deactivates the namespace, so the late attempt's stored
        // session is gone with it (currentSession() requires an active account).
        sessions.activeAccount shouldBe null
    }

    @Test
    fun `switching servers abandons the previous login attempt instead of leaving Loading`(): Unit = runBlocking {
        // D-A-509: selectServer bumps authToken so the in-flight attempt can no
        // longer write back, but the Loading banner it put on screen survived on
        // the new server's auth page. An explicit pick starts fresh.
        val vm = viewModel(auth = HangingAuth())
        vm.selectServer(server)
        vm.login("alice", "pw")
        vm.state.value.auth shouldBe UiState.Loading

        vm.selectServer(otherServer)

        vm.state.value.auth shouldBe null
        vm.state.value.screen shouldBe AppScreen.Auth
    }

    @Test
    fun `an image batch that returns after an account switch does not banner the new account`(): Unit = runBlocking {
        // D-A-510: cancelMediaSendJobs is cooperative. A send response that had
        // already committed when the user switched accounts used to resume the
        // old batch anyway, and its final write-back printed "已发送 1 张图片"
        // into the new account's UI (and could clear its sending flag).
        val sender = LateCompletingSender()
        val vm = viewModel(
            messageSender = sender,
            mediaGatewayFactory = { _, _ -> InlineMediaGateway() },
        )
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)
        vm.openChat(conversation)
        vm.applyImagePick(
            ImagePickOutcome.Picked(
                listOf(PickedImage("img-1", ByteArray(4) { 1 }, "image/png", 2, 2)),
            ),
        )
        vm.state.value.pickedImages.size shouldBe 1

        vm.sendPickedImages()
        withTimeout(5_000) { while (!sender.entered.await(10, TimeUnit.MILLISECONDS)) delay(10) }
        vm.switchAccount(bob)
        sender.release.countDown()
        delay(300)

        vm.state.value.activeAccount?.key shouldBe bobKey
        vm.state.value.chat shouldBe null
        vm.state.value.imageAction shouldBe null
        vm.state.value.outgoing shouldBe emptyList()
        vm.state.value.sending shouldBe false
        vm.state.value.uploadingImages shouldBe false
    }

    @Test
    fun `a voice batch that returns after an account switch does not banner or mutate the new account`(): Unit = runBlocking {
        // D-A-510 / D-A-521: voice send batches run on IO and cancellation is
        // cooperative. When `sendMessage` commits after an account switch, the
        // atomic CAS ownership guard drops the late result so the new account
        // never receives "语音已发送", a SENDING/ACCEPTED row or a cleared flag.
        val sender = LateCompletingSender()
        val vm = viewModel(
            messageSender = sender,
            mediaGatewayFactory = { _, _ -> InlineVoiceMediaGateway() },
            voiceRecorder = ImmediateMp4Recorder(),
        )
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)
        vm.openChat(conversation)
        vm.startVoiceRecording()
        delay(1_150)
        vm.stopVoiceRecording()
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Ready>()

        vm.sendRecordedVoice()
        withTimeout(5_000) { while (!sender.entered.await(10, TimeUnit.MILLISECONDS)) delay(10) }
        vm.switchAccount(bob)
        sender.release.countDown()
        delay(300)

        vm.state.value.activeAccount?.key shouldBe bobKey
        vm.state.value.chat shouldBe null
        vm.state.value.voiceAction shouldBe null
        vm.state.value.outgoing shouldBe emptyList()
        vm.state.value.sending shouldBe false
        vm.state.value.voiceSending shouldBe false
        vm.state.value.voiceDurations shouldBe emptyMap()
    }

    @Test
    fun `a voice upload finishing after an account switch neither queues a SENDING row nor sends`(): Unit = runBlocking {
        // D-A-521: if the upload finishes in a non-cancellable callback right
        // after an account switch, `updateIfMediaBatchOwned` rejects the pending
        // enqueue inside the CAS step so no SENDING row, voice duration or
        // sendMessage call leaks into the new account.
        val uploadGateway = LateCompletingVoiceMediaGateway()
        val sender = LateCompletingSender()
        val vm = viewModel(
            messageSender = sender,
            mediaGatewayFactory = { _, _ -> uploadGateway },
            voiceRecorder = ImmediateMp4Recorder(),
        )
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)
        vm.openChat(conversation)
        vm.startVoiceRecording()
        delay(1_150)
        vm.stopVoiceRecording()
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Ready>()

        vm.sendRecordedVoice()
        withTimeout(5_000) { while (!uploadGateway.entered.await(10, TimeUnit.MILLISECONDS)) delay(10) }
        vm.switchAccount(bob)
        uploadGateway.release.countDown()
        delay(300)

        sender.calls.get() shouldBe 0
        vm.state.value.activeAccount?.key shouldBe bobKey
        vm.state.value.outgoing shouldBe emptyList()
        vm.state.value.voiceDurations shouldBe emptyMap()
        vm.state.value.sending shouldBe false
        vm.state.value.voiceSending shouldBe false
        vm.state.value.voiceAction shouldBe null
    }

    @Test
    fun `VoiceClipCache scopedKey isolates identical media ids across accounts`() {
        // D-A-521: even if a late upload/playback write races with `clear()` on
        // account switch, scoping cache keys by account prevents one account
        // from ever reading audio bytes cached by another account.
        val cache = VoiceClipCache(limit = 4)
        val mediaId = "0190a000-0000-7000-8000-0000000000d2"
        val aliceScope = "${aliceKey.serverId}:${aliceKey.accountId}"
        val bobScope = "${bobKey.serverId}:${bobKey.accountId}"
        val aliceBytes = byteArrayOf(1, 2, 3, 4)

        cache.put(VoiceClipCache.scopedKey(aliceScope, mediaId), aliceBytes)

        cache[VoiceClipCache.scopedKey(aliceScope, mediaId)] shouldBe aliceBytes
        cache[VoiceClipCache.scopedKey(bobScope, mediaId)] shouldBe null
        cache[mediaId] shouldBe null
    }

    @Test
    fun `a login local failure after an account switch leaves the new live channel and Home intact`(): Unit = runBlocking {
        // D-A-511 / D-A-520: `failLocalAuth` (seven login / registration branches)
        // used to close the single live channel and paint `screen = Auth` without
        // an ownership check. The pause happens inside `registry.addAccount` (no
        // SessionController monitor held), so `switchAccount(bob)` finishes and
        // opens Bob's live channel *before* Alice's local persistence failure
        // enters `failLocalAuth` — eliminating the old 20s monitor deadlock where
        // the switch waited until `openLive`'s latch timed out.
        val bobLive = RecordingLive(bobKey)
        val store = GatedFailingAccountsStore()
        val vm = viewModel(
            connectionFactory = { key, _, _ -> if (key == bobKey) bobLive else IdleConnection(key) },
            store = store,
            registerAlice = false,
        )
        store.arm()
        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (!store.entered.await(10, TimeUnit.MILLISECONDS)) delay(10) }

        vm.switchAccount(bob)
        bobLive.isOpen shouldBe true
        vm.state.value.screen shouldBe AppScreen.Home

        store.release.countDown()
        delay(200)

        store.timedOut shouldBe false
        bobLive.isOpen shouldBe true
        vm.state.value.activeAccount?.key shouldBe bobKey
        vm.state.value.screen shouldBe AppScreen.Home
        (vm.state.value.auth is UiState.Failure) shouldBe false
    }

    @Test
    fun `an openLive failure after a server switch does not overwrite the new auth page`(): Unit = runBlocking {
        // D-A-511 / D-A-520: covers the `openLive` local-failure branch without
        // blocking on SessionController's monitor — `selectServer` does not enter
        // SessionController, so it supersedes the in-flight login deterministically
        // before `openLive` fails and enters `failLocalAuth`.
        val factory = SupersededFailingConnectionFactory(aliceKey.accountId)
        val vm = viewModel(connectionFactory = factory)
        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (!factory.entered.await(10, TimeUnit.MILLISECONDS)) delay(10) }

        vm.selectServer(otherServer)
        factory.release.countDown()
        delay(200)

        factory.timedOut shouldBe false
        vm.state.value.selectedServer shouldBe otherServer
        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.auth shouldBe null
    }

    @Test
    fun `restoring a stored session supersedes a login attempt still in flight`(): Unit = runBlocking {
        // D-A-519: restoreStoredSession did not advance `authToken`, so a login
        // attempt already in flight for the same account kept passing `ownsAuth`.
        // Its local-failure branch then closed the restored live channel and threw
        // the user back to Auth, even though the restore had taken them Home.
        val live = RecordingLive(aliceKey)
        val auth = GatedExpiredAuth()
        val vm = viewModel(
            connectionFactory = { key, _, _ -> if (key == aliceKey) live else IdleConnection(key) },
            auth = auth,
            storedKey = aliceKey,
            // A cold start has no active namespace yet: the stored session and the
            // last-active marker exist, but `sessions.activeAccount` is null, so
            // selecting client-only is what actually triggers the restore.
            coldStart = true,
        )
        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (!auth.entered.await(10, TimeUnit.MILLISECONDS)) delay(10) }

        vm.selectMode(AppRunMode.CLIENT_ONLY)
        vm.state.value.screen shouldBe AppScreen.Home
        live.isOpen shouldBe true

        auth.release.countDown()
        delay(300)

        live.isOpen shouldBe true
        sessionsRef!!.liveConnectionCount shouldBe 1
        vm.state.value.screen shouldBe AppScreen.Home
        (vm.state.value.auth is UiState.Failure) shouldBe false
    }

    private suspend fun awaitAuthContent(vm: AppViewModel) {
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Content) delay(10) }
        vm.state.value.auth.shouldBeInstanceOf<UiState.Content<AccountSummary>>()
    }

    private fun viewModel(
        conversationFeed: ConversationFeedGateway? = null,
        connectionFactory: (ServerAccountKey, String, String) -> LiveConnection =
            { key, _, _ -> IdleConnection(key) },
        auth: AuthGateway = SucceedingAuth(),
        messageSender: MessageSendGateway? = null,
        mediaGatewayFactory: ((ServerProfile, String) -> MediaGateway)? = null,
        storedKey: ServerAccountKey = bobKey,
        coldStart: Boolean = false,
        store: KeyValueStore = InMemoryKeyValueStore(),
        registerAlice: Boolean = true,
        voiceRecorder: VoiceRecorderPort? = null,
    ): AppViewModel {
        val registry = Registry(store)
        registry.addServer(server)
        registry.addServer(otherServer)
        if (registerAlice) registry.addAccount(AccountSummary(aliceKey, "Alice", "alice"))
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = connectionFactory,
        )
        sessionsRef = sessions
        // The stored account must have a readable session so a restore / switch
        // really lands home. Defaults to Bob for the account-switch scenarios.
        sessions.activate(storedKey)
        sessions.saveSession(
            StoredDeviceSession(
                "session-${storedKey.accountId}",
                "token-${storedKey.accountId}",
                "refresh-${storedKey.accountId}",
                "2030-01-01T00:00:00Z",
            ),
        )
        // Emulate a cold process: the session and last-active marker are stored,
        // but no namespace is active and the view model therefore has no account.
        if (coldStart) sessions.abandonActiveSession()
        val api = OpenchatApiClient(HttpClient(CIO))
        return AppViewModel(
            api = api,
            sessions = sessions,
            registry = registry,
            drafts = DraftStore(scoped),
            credentials = AgentCredentialStore(scoped),
            network = object : NetworkMonitor {
                override fun isOnline(): Boolean = true
            },
            store = store,
            momentDrafts = MomentDraftStore(scoped),
            scope = scope,
            auth = auth,
            conversationFeed = conversationFeed ?: HttpConversationFeedGateway(api),
            messageSender = messageSender ?: HttpMessageSendGateway(api),
            mediaGatewayFactory = mediaGatewayFactory
                ?: { probeServer, probeToken -> HttpMediaGateway(api, probeServer.baseUrl, probeToken) },
            voiceRecorder = voiceRecorder,
        )
    }

    /** Serves one page with a server cursor, then holds the more-page open (D-A-507). */
    private class FirstPageThenHangFeed : ConversationFeedGateway {
        private val calls = AtomicInteger()

        override suspend fun conversations(
            baseUrl: String,
            token: String,
            cursor: String?,
        ): ApiResult<Paged<ConversationListPage>> =
            if (calls.getAndIncrement() == 0) {
                ApiResult.Success(
                    Paged(
                        value = ConversationListPage(items = emptyList()),
                        nextCursor = "cursor-alice",
                        hasMore = true,
                    ),
                )
            } else {
                awaitCancellation()
            }
    }

    private class SucceedingAuth : AuthGateway {
        override suspend fun login(
            baseUrl: String,
            request: HumanLoginRequest,
        ): ApiResult<HumanLoginView> = ApiResult.Success(
            HumanLoginView(
                accountId = "0190a000-0000-7000-8000-0000000000a1",
                sessionId = "session-alice",
                accessToken = "token-alice",
                refreshToken = "refresh-alice",
                expiresAt = "2030-01-01T00:00:00Z",
            ),
        )

        override suspend fun register(
            baseUrl: String,
            request: HumanRegistrationRequest,
            idempotencyKey: String,
        ): ApiResult<AccountRegistrationView> = error("register is not used in this test")
    }

    /**
     * D-A-520: pauses Alice's `registry.addAccount` write outside SessionController's
     * monitor so `switchAccount(bob)` completes deterministically before the write
     * fails and routes Alice into `failLocalAuth`.
     */
    private class GatedFailingAccountsStore(
        private val delegate: InMemoryKeyValueStore = InMemoryKeyValueStore(),
    ) : KeyValueStore by delegate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile private var armed = false
        @Volatile var timedOut = false
            private set

        fun arm() {
            armed = true
        }

        override fun putString(key: String, value: String) {
            if (armed && key == "openchat.registry.accounts") {
                armed = false
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) timedOut = true
                throw PersistenceException("account index write failed")
            }
            delegate.putString(key, value)
        }
    }

    /**
     * D-A-511 / D-A-520: holds Alice's `openLive` until released, then throws
     * IOException so the login enters the `openLive` `failLocalAuth` branch.
     */
    private class SupersededFailingConnectionFactory(
        private val aliceAccountId: String,
    ) : (ServerAccountKey, String, String) -> LiveConnection {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var timedOut = false
            private set

        override fun invoke(serverKey: ServerAccountKey, baseUrl: String, token: String): LiveConnection =
            if (serverKey.accountId == aliceAccountId) {
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) timedOut = true
                object : LiveConnection {
                    override val key: ServerAccountKey = serverKey
                    override val isOpen: Boolean = false
                    override fun open() {
                        throw java.io.IOException("live channel unavailable")
                    }

                    override fun close() = Unit
                }
            } else {
                IdleConnection(serverKey)
            }
    }

    private class RecordingLive(override val key: ServerAccountKey) : LiveConnection {
        private var opened = false
        override val isOpen: Boolean get() = opened
        override fun open() {
            opened = true
        }

        override fun close() {
            opened = false
        }
    }

    /** D-A-508: holds the login coroutine at `openLive` so a switch can interleave. */
    private class BlockingConnectionFactory : (ServerAccountKey, String, String) -> LiveConnection {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun invoke(key: ServerAccountKey, baseUrl: String, token: String): LiveConnection {
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            return IdleConnection(key)
        }
    }

    /** D-A-509: keeps the login request pending so the Loading banner is observable. */
    private class HangingAuth : AuthGateway {
        override suspend fun login(
            baseUrl: String,
            request: HumanLoginRequest,
        ): ApiResult<HumanLoginView> = awaitCancellation()

        override suspend fun register(
            baseUrl: String,
            request: HumanRegistrationRequest,
            idempotencyKey: String,
        ): ApiResult<AccountRegistrationView> = awaitCancellation()
    }

    /**
     * D-A-519: keeps the login response pending until released, then returns a
     * session the server considers expired. That routes the late attempt into the
     * `failLocalAuth` branch, which is the one that used to close the restored
     * live channel.
     */
    private class GatedExpiredAuth : AuthGateway {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override suspend fun login(
            baseUrl: String,
            request: HumanLoginRequest,
        ): ApiResult<HumanLoginView> {
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            return ApiResult.Success(
                HumanLoginView(
                    accountId = "0190a000-0000-7000-8000-0000000000a1",
                    sessionId = "session-late",
                    accessToken = "token-late",
                    refreshToken = "refresh-late",
                    expiresAt = "2020-01-01T00:00:00Z",
                ),
            )
        }

        override suspend fun register(
            baseUrl: String,
            request: HumanRegistrationRequest,
            idempotencyKey: String,
        ): ApiResult<AccountRegistrationView> = error("register is not used in this test")
    }

    /** D-A-510: completes uploads immediately so the batch reaches sendMessage. */
    private class InlineMediaGateway : MediaGateway {
        override suspend fun requestUpload(
            request: MediaUploadRequest,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> = ApiResult.Success(asset(MediaStatus.PENDING))

        override suspend fun uploadContent(
            mediaId: String,
            bytes: ByteArray,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> =
            ApiResult.Success(asset(MediaStatus.AVAILABLE).copy(byteSize = bytes.size.toLong()))

        private fun asset(status: MediaStatus): MediaAssetView = MediaAssetView(
            mediaId = "0190a000-0000-7000-8000-0000000000d1",
            mediaType = MediaType.IMAGE,
            format = MediaFormat.PNG,
            byteSize = 4,
            status = status,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
        )
    }

    /** D-A-521: produces a valid minimal MP4 header so VoiceValidator accepts it. */
    private class ImmediateMp4Recorder : VoiceRecorderPort {
        override fun start(): String? = null
        override fun stop(): ByteArray = byteArrayOf(
            0, 0, 0, 16,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            0, 0, 0, 0, 0, 0, 0, 0,
        )
        override fun cancel() = Unit
    }

    /** D-A-521: completes voice uploads immediately so the batch reaches sendMessage. */
    private class InlineVoiceMediaGateway : MediaGateway {
        override suspend fun requestUpload(
            request: MediaUploadRequest,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> = ApiResult.Success(asset(MediaStatus.PENDING))

        override suspend fun uploadContent(
            mediaId: String,
            bytes: ByteArray,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> =
            ApiResult.Success(asset(MediaStatus.AVAILABLE).copy(byteSize = bytes.size.toLong()))

        private fun asset(status: MediaStatus): MediaAssetView = MediaAssetView(
            mediaId = "0190a000-0000-7000-8000-0000000000d2",
            mediaType = MediaType.VOICE,
            format = MediaFormat.MP4,
            byteSize = 16,
            status = status,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            durationMs = 1_200,
        )
    }

    /**
     * D-A-521: holds `uploadContent` in a non-cancellable `suspendCoroutine` so
     * an account switch can complete before the upload returns.
     */
    private class LateCompletingVoiceMediaGateway : MediaGateway {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override suspend fun requestUpload(
            request: MediaUploadRequest,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> = ApiResult.Success(asset(MediaStatus.PENDING))

        override suspend fun uploadContent(
            mediaId: String,
            bytes: ByteArray,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> {
            entered.countDown()
            return suspendCoroutine { continuation ->
                Thread {
                    release.await(5, TimeUnit.SECONDS)
                    continuation.resume(
                        ApiResult.Success(asset(MediaStatus.AVAILABLE).copy(byteSize = bytes.size.toLong())),
                    )
                }.start()
            }
        }

        private fun asset(status: MediaStatus): MediaAssetView = MediaAssetView(
            mediaId = "0190a000-0000-7000-8000-0000000000d3",
            mediaType = MediaType.VOICE,
            format = MediaFormat.MP4,
            byteSize = 16,
            status = status,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            durationMs = 1_200,
        )
    }

    /**
     * D-A-510: resumes with success from a plain thread even after the batch was
     * cancelled. `suspendCoroutine` is not cancellable, so this models the race
     * where the response had already committed when the user switched accounts —
     * the batch coroutine resumes instead of observing the cancellation.
     */
    private class LateCompletingSender : MessageSendGateway {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()

        override suspend fun sendMessage(
            baseUrl: String,
            token: String,
            conversationId: String,
            request: ConversationSendMessageRequest,
            idempotencyKey: String,
        ): ApiResult<MessageView> {
            calls.incrementAndGet()
            entered.countDown()
            return suspendCoroutine { continuation ->
                Thread {
                    release.await(20, TimeUnit.SECONDS)
                    continuation.resume(
                        ApiResult.Success(
                            MessageView(
                                messageId = "0190a000-0000-7000-8000-0000000000e1",
                                conversationId = conversationId,
                                senderAccountId = "0190a000-0000-7000-8000-0000000000a1",
                                type = "image",
                                content = "",
                                serverSeq = 1,
                                status = MessageStatus.SENT,
                                createdAt = "2026-01-01T00:00:00Z",
                            ),
                        ),
                    )
                }.start()
            }
        }
    }

    private class IdleConnection(override val key: ServerAccountKey) : LiveConnection {
        override var isOpen: Boolean = false
            private set

        override fun open() {
            isOpen = true
        }

        override fun close() {
            isOpen = false
        }
    }
}