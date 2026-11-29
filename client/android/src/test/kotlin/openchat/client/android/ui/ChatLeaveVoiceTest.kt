package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.core.ApiResult
import openchat.client.android.data.DraftStore
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MediaReadGateway
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.client.android.media.VoicePlaybackState
import openchat.client.android.media.VoicePlayerPort
import openchat.client.android.media.VoiceRecorderPort
import openchat.client.android.media.VoiceRecordingState
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaStatus
import openchat.contracts.model.MediaType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * D-A-413: leaving the chat must abandon an in-flight recording.
 *
 * `openChat` / account switch already release the microphone, but `back()` and
 * `go()` used to only swap the screen: the tick job kept running and the
 * recorder stayed open on a page without recording controls, which could
 * persist a take the user never saw.
 */
class ChatLeaveVoiceTest {
    private val server = ServerProfile("01H8ZY0A0A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B0B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val conversation = ConversationSummary(
        conversationId = "conv-1",
        type = "direct",
        counterpartAccountId = "acc-2",
        unreadCount = 0,
        createdAt = "2026-11-20T00:00:00.000Z",
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val recorder = FakeRecorder()

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `back from the chat abandons the recording and releases the microphone`() = runBlocking {
        val vm = activeViewModel()
        vm.openChat(conversation)
        vm.startVoiceRecording()
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Recording>()

        val cancelsBefore = recorder.cancels
        val target = vm.back()

        target shouldBe AppScreen.Conversations
        vm.state.value.screen shouldBe AppScreen.Conversations
        recorder.cancels shouldBe cancelsBefore + 1
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        vm.state.value.voiceUpload shouldBe null
        // The tick job must be gone: no late update may resurrect the recording.
        delay(150)
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        Unit
    }

    @Test
    fun `navigating home abandons the recording instead of keeping the microphone open`() = runBlocking {
        val vm = activeViewModel()
        vm.openChat(conversation)
        vm.startVoiceRecording()

        val cancelsBefore = recorder.cancels
        vm.go(AppScreen.Home)

        vm.state.value.screen shouldBe AppScreen.Home
        recorder.cancels shouldBe cancelsBefore + 1
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        vm.state.value.voiceUpload shouldBe null
        delay(150)
    }

    @Test
    fun `opening the profile editor abandons the recording on the early-return path`() = runBlocking {
        val vm = activeViewModel()
        vm.openChat(conversation)
        vm.startVoiceRecording()

        val cancelsBefore = recorder.cancels
        vm.go(AppScreen.ProfileEdit)

        vm.state.value.screen shouldBe AppScreen.ProfileEdit
        recorder.cancels shouldBe cancelsBefore + 1
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        vm.state.value.voiceUpload shouldBe null
        delay(150)
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        Unit
    }

    @Test
    fun `staying on the chat keeps the recording running`() = runBlocking {
        val vm = activeViewModel()
        vm.openChat(conversation)
        vm.startVoiceRecording()

        val cancelsBefore = recorder.cancels
        vm.go(AppScreen.Chat)

        recorder.cancels shouldBe cancelsBefore
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Recording>()
        Unit
    }

    @Test
    fun `after leaving the chat a fresh recording can still be started`() = runBlocking {
        val vm = activeViewModel()
        vm.openChat(conversation)
        vm.startVoiceRecording()
        recorder.starts shouldBe 1

        vm.back()
        vm.openChat(conversation)
        vm.startVoiceRecording()

        recorder.starts shouldBe 2
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Recording>()
        delay(150)
    }

    @Test
    fun `back from the chat stops voice playback instead of leaving it running`() = runBlocking {
        val player = FakePlayer()
        val vm = activeViewModel(player)
        vm.openChat(conversation)
        vm.toggleVoicePlayback("media-1")
        (vm.state.value.voicePlayback as VoicePlaybackState.Playing).mediaId shouldBe "media-1"
        val stopsBefore = player.stops

        vm.back()

        vm.state.value.screen shouldBe AppScreen.Conversations
        vm.state.value.voicePlayback shouldBe VoicePlaybackState.Idle
        player.stops shouldBe stopsBefore + 1
        Unit
    }

    @Test
    fun `navigating home stops voice playback instead of leaving it running`() = runBlocking {
        val player = FakePlayer()
        val vm = activeViewModel(player)
        vm.openChat(conversation)
        vm.toggleVoicePlayback("media-1")
        val stopsBefore = player.stops

        vm.go(AppScreen.Home)

        vm.state.value.screen shouldBe AppScreen.Home
        vm.state.value.voicePlayback shouldBe VoicePlaybackState.Idle
        player.stops shouldBe stopsBefore + 1
        Unit
    }

    @Test
    fun `staying on the chat keeps voice playback running`() = runBlocking {
        val player = FakePlayer()
        val vm = activeViewModel(player)
        vm.openChat(conversation)
        vm.toggleVoicePlayback("media-1")
        val stopsBefore = player.stops

        vm.go(AppScreen.Chat)

        (vm.state.value.voicePlayback as VoicePlaybackState.Playing).mediaId shouldBe "media-1"
        player.stops shouldBe stopsBefore
        Unit
    }

    @Test
    fun `leaving the chat stops playback and an in-flight recording together`() = runBlocking {
        val player = FakePlayer()
        val vm = activeViewModel(player)
        vm.openChat(conversation)
        vm.startVoiceRecording()
        vm.toggleVoicePlayback("media-1")

        val cancelsBefore = recorder.cancels
        val stopsBefore = player.stops
        vm.back()

        recorder.cancels shouldBe cancelsBefore + 1
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        vm.state.value.voicePlayback shouldBe VoicePlaybackState.Idle
        player.stops shouldBe stopsBefore + 1
        Unit
    }

    @Test
    fun `back from the chat drops an unsent ready take`() = runBlocking {
        val vm = activeViewModel()
        vm.openChat(conversation)
        recordReadyTake(vm)

        vm.back()

        vm.state.value.screen shouldBe AppScreen.Conversations
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        // The cached audio must be gone, so the send entry point cannot start.
        vm.sendRecordedVoice()
        vm.state.value.voiceSending shouldBe false
        Unit
    }

    @Test
    fun `navigating home drops an unsent ready take`() = runBlocking {
        val vm = activeViewModel()
        vm.openChat(conversation)
        recordReadyTake(vm)

        vm.go(AppScreen.Home)

        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        vm.sendRecordedVoice()
        vm.state.value.voiceSending shouldBe false
        Unit
    }

    @Test
    fun `staying on the chat keeps an unsent ready take`() = runBlocking {
        val vm = activeViewModel()
        vm.openChat(conversation)
        recordReadyTake(vm)

        vm.go(AppScreen.Chat)

        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Ready>()
        Unit
    }

    private suspend fun recordReadyTake(vm: AppViewModel) {
        vm.startVoiceRecording()
        // Ready only appears after stop (or the 60 s cap); stop past 1 s.
        delay(1_200)
        vm.stopVoiceRecording()
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Ready>()
    }

    private fun activeViewModel(player: FakePlayer = FakePlayer()): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> ChatLeaveInertConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))
        val vm = AppViewModel(
            api = OpenchatApiClient(HttpClient(CIO)),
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
            voiceRecorder = recorder,
            voicePlayer = player,
            mediaReader = ImmediateMediaReader,
        )
        vm.switchAccount(alice)
        return vm
    }

    private class FakeRecorder : VoiceRecorderPort {
        var starts = 0
            private set
        var cancels = 0
            private set

        override fun start(): String? {
            starts++
            return null
        }

        override fun stop(): ByteArray = ByteArray(64) { 1 }

        override fun cancel() {
            cancels++
        }
    }

    private class FakePlayer : VoicePlayerPort {
        var stops = 0
            private set

        override fun play(
            bytes: ByteArray,
            onProgress: (Long, Long) -> Unit,
            onCompleted: () -> Unit,
            onError: (String) -> Unit,
        ): Boolean = true

        override fun pause() = Unit
        override fun resume() = Unit
        override fun stop() {
            stops++
        }
    }

    private object ImmediateMediaReader : MediaReadGateway {
        override suspend fun getMedia(
            baseUrl: String,
            token: String,
            mediaId: String,
        ): ApiResult<MediaAssetView> = ApiResult.Success(
            MediaAssetView(
                mediaId = mediaId,
                mediaType = MediaType.VOICE,
                format = MediaFormat.MP4,
                byteSize = 1,
                status = MediaStatus.AVAILABLE,
                createdAt = "2026-11-20T00:00:00.000Z",
                updatedAt = "2026-11-20T00:00:00.000Z",
            ),
        )

        override suspend fun downloadMediaContent(
            baseUrl: String,
            token: String,
            mediaId: String,
        ): ApiResult<ByteArray> = ApiResult.Success(byteArrayOf(1))
    }
}

private class ChatLeaveInertConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
