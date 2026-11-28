package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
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
import openchat.client.android.media.VoicePlaybackController
import openchat.client.android.media.VoicePlaybackState
import openchat.client.android.media.VoicePlayerPort
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaStatus
import openchat.contracts.model.MediaType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * D-A-373: a playback read is bound to the account and clip that started it.
 * A late failure from a replaced clip must not poison the clip now playing,
 * and a late failure from the previous account must not write into the new one.
 */
class VoicePlaybackStaleResponseTest {
    private val server = ServerProfile("srv-local", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "11111111-1111-7111-8111-111111111111"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "22222222-2222-7222-8222-222222222222"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late failure from a replaced clip does not poison the clip now playing`(): Unit = runBlocking {
        val reader = ControllableMediaReader()
        val player = RecordingPlayer()
        val vm = viewModel(reader, player)
        reader.holdDownload("a")
        reader.respondDownload("b", ApiResult.Success(byteArrayOf(1)))

        vm.toggleVoicePlayback("a")
        withTimeout(5_000) { reader.downloadStarted("a").await() }
        vm.toggleVoicePlayback("b")
        withTimeout(5_000) { while (vm.state.value.voicePlayback !is VoicePlaybackState.Playing) delay(10) }
        val playingB = vm.state.value.voicePlayback
        (playingB as VoicePlaybackState.Playing).mediaId shouldBe "b"

        reader.respondDownload("a", ApiResult.Failure(ApiFailure.Network("解码失败")))
        withTimeout(5_000) { reader.downloadReturned("a").await() }
        delay(200)

        vm.state.value.voicePlayback shouldBe playingB
        vm.toggleVoicePlayback("b")
        vm.state.value.voicePlayback shouldBe VoicePlaybackState.Paused("b", 0, 0)
    }

    @Test
    fun `a late failure from the previous account does not write the new account playback state`(): Unit =
        runBlocking {
            val reader = ControllableMediaReader()
            val vm = viewModel(reader, RecordingPlayer())
            reader.holdDownload("a")
            reader.respondDownload("b", ApiResult.Success(byteArrayOf(1)))

            vm.toggleVoicePlayback("a")
            withTimeout(5_000) { reader.downloadStarted("a").await() }
            vm.switchAccount(bob)
            vm.state.value.voicePlayback shouldBe VoicePlaybackState.Idle

            // The new account starts its own clip while the previous account's
            // download is still in flight.
            vm.toggleVoicePlayback("b")
            withTimeout(5_000) { while (vm.state.value.voicePlayback !is VoicePlaybackState.Playing) delay(10) }
            val playingB = vm.state.value.voicePlayback
            (playingB as VoicePlaybackState.Playing).mediaId shouldBe "b"

            reader.respondDownload("a", ApiResult.Failure(ApiFailure.Network("解码失败")))
            withTimeout(5_000) { reader.downloadReturned("a").await() }
            delay(200)

            vm.state.value.voicePlayback shouldBe playingB
            vm.toggleVoicePlayback("b")
            vm.state.value.voicePlayback shouldBe VoicePlaybackState.Paused("b", 0, 0)
        }

    @Test
    fun `controller ignores a failure for a clip it is not playing`() {
        val playback = VoicePlaybackController()
        playback.play("b", 5_000)
        playback.fail("a", "解码失败") shouldBe VoicePlaybackState.Playing("b", 0, 5_000)
        playback.fail("b", "解码失败") shouldBe VoicePlaybackState.Failed("b", "解码失败")
    }

    @Test
    fun `a failure of the clip being played is still visible`(): Unit = runBlocking {
        val reader = ControllableMediaReader()
        reader.respondDownload("a", ApiResult.Failure(ApiFailure.Network("解码失败")))
        val vm = viewModel(reader, RecordingPlayer())

        vm.toggleVoicePlayback("a")
        withTimeout(5_000) {
            while (vm.state.value.voicePlayback !is VoicePlaybackState.Failed) delay(10)
        }

        vm.state.value.voicePlayback shouldBe VoicePlaybackState.Failed("a", "解码失败")
    }

    private fun viewModel(reader: MediaReadGateway, player: VoicePlayerPort): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> PlaybackIdleConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))
        sessions.activate(bob.key)
        sessions.saveSession(StoredDeviceSession("s-bob", "bob-token", "r", "2027-01-01T00:00:00Z"))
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
            voicePlayer = player,
            mediaReader = reader,
        )
        vm.switchAccount(alice)
        return vm
    }

    private companion object {
        fun voiceAsset(mediaId: String) = MediaAssetView(
            mediaId = mediaId,
            mediaType = MediaType.VOICE,
            format = MediaFormat.MP4,
            byteSize = 1,
            status = MediaStatus.AVAILABLE,
            createdAt = "2026-11-28T00:00:00.000Z",
            updatedAt = "2026-11-28T00:00:00.000Z",
        )
    }

    /** Holds content downloads until released; metadata always succeeds. */
    private class ControllableMediaReader : MediaReadGateway {
        private val downloadGates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val downloadReplies = ConcurrentHashMap<String, ApiResult<ByteArray>>()
        private val downloadStarts = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val downloadReturnedGates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

        fun holdDownload(mediaId: String) {
            downloadGates[mediaId] = CompletableDeferred()
        }

        fun respondDownload(mediaId: String, result: ApiResult<ByteArray>) {
            downloadReplies[mediaId] = result
            downloadGates[mediaId]?.complete(Unit)
        }

        fun downloadStarted(mediaId: String): CompletableDeferred<Unit> =
            downloadStarts.computeIfAbsent(mediaId) { CompletableDeferred() }

        fun downloadReturned(mediaId: String): CompletableDeferred<Unit> =
            downloadReturnedGates.computeIfAbsent(mediaId) { CompletableDeferred() }

        override suspend fun getMedia(
            baseUrl: String,
            token: String,
            mediaId: String,
        ): ApiResult<MediaAssetView> = ApiResult.Success(voiceAsset(mediaId))

        override suspend fun downloadMediaContent(
            baseUrl: String,
            token: String,
            mediaId: String,
        ): ApiResult<ByteArray> {
            downloadStarted(mediaId).complete(Unit)
            try {
                downloadGates[mediaId]?.await()
                return downloadReplies[mediaId] ?: ApiResult.Failure(ApiFailure.Network("unexpected download"))
            } finally {
                downloadReturned(mediaId).complete(Unit)
            }
        }
    }

    private class RecordingPlayer : VoicePlayerPort {
        @Volatile
        var playedMedia: String? = null

        override fun play(
            bytes: ByteArray,
            onProgress: (Long, Long) -> Unit,
            onCompleted: () -> Unit,
            onError: (String) -> Unit,
        ): Boolean {
            playedMedia = bytes.contentHashCode().toString()
            return true
        }

        override fun pause() = Unit
        override fun resume() = Unit
        override fun stop() = Unit
    }
}

private class PlaybackIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
