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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    @Test
    fun `a stale player callback for the same mediaId after switching accounts does not poison the new account`(): Unit =
        runBlocking {
            val reader = ControllableMediaReader()
            reader.setDuration("shared-m1", 3_000L)
            reader.respondDownload("shared-m1", ApiResult.Success(byteArrayOf(1, 2)))
            val player = CallbackCapturingPlayer()
            val vm = viewModel(reader, player)

            vm.toggleVoicePlayback("shared-m1")
            withTimeout(5_000) { while (player.playCount.get() < 1) delay(10) }
            val aliceCallbacks = player.callbacks[0]

            // Switch to Bob and play the exact same shared mediaId (e.g. same group/chat voice message).
            vm.switchAccount(bob)
            reader.setDuration("shared-m1", 5_000L)
            vm.toggleVoicePlayback("shared-m1")
            withTimeout(5_000) { while (player.playCount.get() < 2) delay(10) }
            withTimeout(5_000) { while (vm.state.value.voiceDurations["shared-m1"] != 5_000L) delay(10) }
            val bobPlaying = vm.state.value.voicePlayback
            (bobPlaying as VoicePlaybackState.Playing).mediaId shouldBe "shared-m1"

            // Late callbacks from Alice's superseded MediaPlayer instance must all be ignored.
            aliceCallbacks.onProgress(2_500L, 9_999L)
            vm.state.value.voicePlayback shouldBe bobPlaying
            vm.state.value.voiceDurations["shared-m1"] shouldBe 5_000L

            aliceCallbacks.onCompleted()
            vm.state.value.voicePlayback shouldBe bobPlaying

            aliceCallbacks.onError("旧账号解码错误")
            vm.state.value.voicePlayback shouldBe bobPlaying
        }

    @Test
    fun `a late download success from the previous account does not write duration or start playback`(): Unit =
        runBlocking {
            val reader = ControllableMediaReader()
            reader.setDuration("m-late", 4_200L)
            reader.holdDownload("m-late")
            val player = CallbackCapturingPlayer()
            val vm = viewModel(reader, player)

            vm.toggleVoicePlayback("m-late")
            withTimeout(5_000) { reader.downloadStarted("m-late").await() }
            vm.switchAccount(bob)
            vm.state.value.voicePlayback shouldBe VoicePlaybackState.Idle
            vm.state.value.voiceDurations shouldBe emptyMap()

            reader.respondDownload("m-late", ApiResult.Success(byteArrayOf(7, 8, 9)))
            withTimeout(5_000) { reader.downloadReturned("m-late").await() }
            delay(200)

            vm.state.value.voicePlayback shouldBe VoicePlaybackState.Idle
            vm.state.value.voiceDurations.containsKey("m-late") shouldBe false
            player.playCount.get() shouldBe 0
        }

    @Test
    fun `an account switch waits for an in-flight playback start so stop never runs before stale play`(): Unit =
        runBlocking {
            val reader = ControllableMediaReader()
            reader.setDuration("m-race", 4_200L)
            reader.respondDownload("m-race", ApiResult.Success(byteArrayOf(4, 5, 6)))
            val playEntered = CountDownLatch(1)
            val releasePlay = CountDownLatch(1)
            val player = BlockingStartPlayer(playEntered, releasePlay)
            val vm = viewModel(reader, player)

            vm.toggleVoicePlayback("m-race")
            playEntered.await(5, TimeUnit.SECONDS) shouldBe true

            val executor = Executors.newSingleThreadExecutor()
            try {
                val switchFuture = executor.submit { vm.switchAccount(bob) }
                // Without a shared playback monitor, switchAccount runs voicePlayer.stop()
                // and finishes while Alice's startPlayer is still inside port.play().
                runCatching { switchFuture.get(300, TimeUnit.MILLISECONDS) }
                switchFuture.isDone shouldBe false

                releasePlay.countDown()
                switchFuture.get(5, TimeUnit.SECONDS)

                val playEndIndex = player.events.indexOf("play-end")
                val stopAfterPlayIndex = player.events.lastIndexOf("stop")
                (playEndIndex >= 0 && stopAfterPlayIndex > playEndIndex) shouldBe true
                vm.state.value.activeAccount?.key shouldBe bob.key
                vm.state.value.voicePlayback shouldBe VoicePlaybackState.Idle
                vm.state.value.voiceDurations shouldBe emptyMap()
            } finally {
                releasePlay.countDown()
                executor.shutdown()
            }
        }

    @Test
    fun `a completed playback syncs controller state and ignores late duplicate completion`(): Unit =
        runBlocking {
            val reader = ControllableMediaReader()
            reader.setDuration("m1", 2_000L)
            reader.respondDownload("m1", ApiResult.Success(byteArrayOf(1)))
            reader.setDuration("m2", 3_000L)
            reader.respondDownload("m2", ApiResult.Success(byteArrayOf(2)))
            val player = CallbackCapturingPlayer()
            val vm = viewModel(reader, player)

            vm.toggleVoicePlayback("m1")
            withTimeout(5_000) { while (player.playCount.get() < 1) delay(10) }
            val stopCountBeforeComplete = player.stopCount.get()

            player.callbacks[0].onCompleted()
            vm.state.value.voicePlayback shouldBe VoicePlaybackState.Finished("m1")

            // Starting m2 after m1 already finished should not see m1 as still active in controller.
            vm.toggleVoicePlayback("m2")
            withTimeout(5_000) { while (player.playCount.get() < 2) delay(10) }
            player.stopCount.get() shouldBe stopCountBeforeComplete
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
        fun voiceAsset(mediaId: String, durationMs: Long? = null) = MediaAssetView(
            mediaId = mediaId,
            mediaType = MediaType.VOICE,
            format = MediaFormat.MP4,
            byteSize = 1,
            durationMs = durationMs,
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
        private val durations = ConcurrentHashMap<String, Long>()

        fun setDuration(mediaId: String, durationMs: Long) {
            durations[mediaId] = durationMs
        }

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
        ): ApiResult<MediaAssetView> = ApiResult.Success(voiceAsset(mediaId, durations[mediaId]))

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

    private data class CapturedCallbacks(
        val onProgress: (Long, Long) -> Unit,
        val onCompleted: () -> Unit,
        val onError: (String) -> Unit,
    )

    private class CallbackCapturingPlayer : VoicePlayerPort {
        val playCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val callbacks = CopyOnWriteArrayList<CapturedCallbacks>()

        override fun play(
            bytes: ByteArray,
            onProgress: (Long, Long) -> Unit,
            onCompleted: () -> Unit,
            onError: (String) -> Unit,
        ): Boolean {
            callbacks.add(CapturedCallbacks(onProgress, onCompleted, onError))
            playCount.incrementAndGet()
            return true
        }

        override fun pause() = Unit
        override fun resume() = Unit
        override fun stop() {
            stopCount.incrementAndGet()
        }
    }

    private class BlockingStartPlayer(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : VoicePlayerPort {
        private val blockedOnce = AtomicBoolean(false)
        val events = CopyOnWriteArrayList<String>()

        override fun play(
            bytes: ByteArray,
            onProgress: (Long, Long) -> Unit,
            onCompleted: () -> Unit,
            onError: (String) -> Unit,
        ): Boolean {
            events.add("play-start")
            if (blockedOnce.compareAndSet(false, true)) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            events.add("play-end")
            return true
        }

        override fun pause() = Unit
        override fun resume() = Unit
        override fun stop() {
            events.add("stop")
        }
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
