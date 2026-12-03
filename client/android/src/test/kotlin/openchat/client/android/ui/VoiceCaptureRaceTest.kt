package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import openchat.client.android.core.ApiResult
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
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
 * D-A-518: the recording lifecycle is mutated from the main thread (stop /
 * cancel / account switch) and from the 60 s limit tick coroutine (IO). Two
 * finalizes used to consume [VoiceRecorderPort.stop] twice; the second call
 * returns null, so an already captured take was replaced by a spurious
 * "录音未能保存" failure. The capture lock plus the single-consumption guard
 * keep the take Ready.
 */
class VoiceCaptureRaceTest {
    private val server = ServerProfile("01H8ZY0A0A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(
        ServerAccountKey(server.serverId, "01H8ZY0B0B0B0B0B0B0B0B0B0B"),
        "Alice",
        "alice",
    )
    private val conversation = ConversationSummary(
        conversationId = "conv-1",
        type = "direct",
        counterpartAccountId = "acc-2",
        unreadCount = 0,
        createdAt = "2026-11-20T00:00:00.000Z",
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val recorder = BlockingRecorder()

    @AfterEach
    fun tearDown() {
        recorder.releaseFirstStop.countDown()
        scope.cancel()
    }

    @Test
    fun `two concurrent stops consume the recorder exactly once`() = runBlocking {
        val vm = activeViewModel()
        vm.openChat(conversation)
        vm.startVoiceRecording()
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Recording>()
        delay(1_200)

        val first = thread(name = "voice-stop-a") { vm.stopVoiceRecording() }
        check(recorder.firstStopEntered.await(2, TimeUnit.SECONDS)) {
            "the first stop never reached the recorder"
        }
        val second = thread(name = "voice-stop-b") { vm.stopVoiceRecording() }
        // The old implementation reaches the recorder a second time inside this
        // window (and fails); the fixed one serialises behind the first stop.
        recorder.secondStopEntered.await(300, TimeUnit.MILLISECONDS)
        recorder.releaseFirstStop.countDown()
        first.join(2_000)
        second.join(2_000)

        recorder.stopCalls shouldBe 1
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Ready>()
        (vm.state.value.voiceAction is UiState.Failure) shouldBe false
        Unit
    }

    private fun activeViewModel(): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, _, _ -> VoiceCaptureInertConnection(key) },
        )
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
            mediaReader = ImmediateMediaReader,
        )
        vm.switchAccount(alice)
        return vm
    }

    private class BlockingRecorder : VoiceRecorderPort {
        val firstStopEntered = CountDownLatch(1)
        val releaseFirstStop = CountDownLatch(1)
        val secondStopEntered = CountDownLatch(1)

        @Volatile
        var stopCalls = 0
            private set

        override fun start(): String? = null

        override fun stop(): ByteArray? {
            val call = synchronized(this) { ++stopCalls }
            return if (call == 1) {
                firstStopEntered.countDown()
                releaseFirstStop.await(5, TimeUnit.SECONDS)
                ByteArray(64) { 1 }
            } else {
                secondStopEntered.countDown()
                null
            }
        }

        override fun cancel() = Unit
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

private class VoiceCaptureInertConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
