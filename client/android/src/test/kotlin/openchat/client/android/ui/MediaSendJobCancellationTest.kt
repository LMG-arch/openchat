package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.DraftStore
import openchat.client.android.data.HttpMessageSendGateway
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MessageSendGateway
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.client.android.media.ImagePickOutcome
import openchat.client.android.media.MediaGateway
import openchat.client.android.media.PickedImage
import openchat.client.android.media.VoicePlayerPort
import openchat.client.android.media.VoiceRecorderPort
import openchat.client.android.media.VoiceRecordingState
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaStatus
import openchat.contracts.model.MediaType
import openchat.contracts.model.MediaUploadRequest
import openchat.contracts.model.SendMessageResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * D-A-360: an in-flight media send batch belongs to one conversation and one
 * account. Opening another conversation or switching accounts must cancel it —
 * otherwise the old batch keeps uploading and sends into the conversation (or
 * account) the user already left. D-A-359 made the selection container safe to
 * clear concurrently; this test pins the coroutine lifetime itself.
 */
class MediaSendJobCancellationTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C0C0C0C0C0C0C0C0C"), "Bob", "bob")
    private val conversation = ConversationSummary(
        conversationId = "conv-1",
        type = "direct",
        counterpartAccountId = "acc-2",
        unreadCount = 0,
        createdAt = "2026-11-20T00:00:00.000Z",
    )
    private val otherConversation = conversation.copy(conversationId = "conv-2")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val recorder = FakeRecorder()

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `opening another conversation cancels the in-flight image upload`(): Unit = runBlocking {
        val gateway = BlockingGateway()
        val vm = viewModel(gateway)
        vm.openChat(conversation)
        vm.applyImagePick(ImagePickOutcome.Picked(listOf(picked("img-1"))))
        vm.sendPickedImages()

        withTimeout(5_000) { gateway.entered.await() }
        gateway.calls shouldBe 1

        vm.openChat(otherConversation)

        withTimeout(5_000) { while (!gateway.cancelled) delay(10) }
        // The cancelled batch must not start a second request.
        gateway.calls shouldBe 1
        vm.state.value.uploadingImages shouldBe false
        vm.state.value.pickedImages shouldBe emptyList()
        vm.state.value.sending shouldBe false
        vm.state.value.outgoing shouldBe emptyList()
    }

    @Test
    fun `signing out cancels the in-flight image upload`(): Unit = runBlocking {
        val gateway = BlockingGateway()
        val vm = viewModel(gateway)
        vm.openChat(conversation)
        vm.applyImagePick(ImagePickOutcome.Picked(listOf(picked("img-1"))))
        vm.sendPickedImages()

        withTimeout(5_000) { gateway.entered.await() }
        vm.signOut()

        withTimeout(5_000) { while (!gateway.cancelled) delay(10) }
        gateway.calls shouldBe 1
        vm.state.value.uploadingImages shouldBe false
        vm.state.value.pickedImages shouldBe emptyList()
        vm.state.value.sending shouldBe false
        vm.state.value.outgoing shouldBe emptyList()
    }

    @Test
    fun `a finished batch releases its handle so the next batch can start`(): Unit = runBlocking {
        val gateway = FailingGateway()
        val vm = viewModel(gateway)
        vm.openChat(conversation)
        vm.applyImagePick(ImagePickOutcome.Picked(listOf(picked("img-1"))))
        vm.sendPickedImages()

        withTimeout(5_000) {
            while (!(!vm.state.value.uploadingImages && vm.state.value.imageAction is UiState.Failure)) delay(10)
        }
        val failure = vm.state.value.imageAction.shouldBeInstanceOf<UiState.Failure>()
        failure.message.contains("1 张图片未发送成功") shouldBe true
        // Failures stay selected for retry; the next send must not be blocked
        // by a stale job handle.
        vm.sendPickedImages()
        withTimeout(5_000) { while (gateway.calls < 2) delay(10) }
        gateway.calls shouldBe 2
    }

    @Test
    fun `opening another conversation cancels the in-flight voice send`(): Unit = runBlocking {
        val gateway = BlockingGateway()
        val vm = viewModel(gateway)
        vm.openChat(conversation)
        vm.startVoiceRecording()
        // The machine only turns Ready on stop (or at the 60 s cap), so record
        // past the 1 s minimum and then stop.
        delay(1_200)
        vm.stopVoiceRecording()
        withTimeout(5_000) { while (vm.state.value.voice !is VoiceRecordingState.Ready) delay(10) }
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Ready>()

        vm.sendRecordedVoice()
        withTimeout(5_000) { gateway.entered.await() }

        vm.openChat(otherConversation)

        withTimeout(5_000) { while (!gateway.cancelled) delay(10) }
        gateway.calls shouldBe 1
        vm.state.value.voiceSending shouldBe false
        vm.state.value.outgoing shouldBe emptyList()
    }

    /**
     * D-A-416: leaving the chat is leaving the conversation, so the batch that
     * belongs to it (D-A-360) must stop with the screen. `back()` is the plain
     * navigation path and previously only released the microphone.
     */
    @Test
    fun `backing out of the chat cancels the in-flight voice send`(): Unit = runBlocking {
        val gateway = BlockingGateway()
        val vm = viewModel(gateway)
        vm.openChat(conversation)
        startReadyVoice(vm)
        vm.sendRecordedVoice()
        withTimeout(5_000) { gateway.entered.await() }

        vm.back() shouldBe AppScreen.Conversations

        withTimeout(5_000) { while (!gateway.cancelled) delay(10) }
        gateway.calls shouldBe 1
        vm.state.value.voiceSending shouldBe false
        vm.state.value.voiceUpload shouldBe null
        vm.state.value.outgoing shouldBe emptyList()
    }

    @Test
    fun `navigating home from the chat cancels the in-flight image upload`(): Unit = runBlocking {
        val gateway = BlockingGateway()
        val vm = viewModel(gateway)
        vm.openChat(conversation)
        vm.applyImagePick(ImagePickOutcome.Picked(listOf(picked("img-1"))))
        vm.sendPickedImages()
        withTimeout(5_000) { gateway.entered.await() }

        vm.go(AppScreen.Home)

        withTimeout(5_000) { while (!gateway.cancelled) delay(10) }
        gateway.calls shouldBe 1
        vm.state.value.uploadingImages shouldBe false
        vm.state.value.sending shouldBe false
        vm.state.value.outgoing shouldBe emptyList()
    }

    /**
     * `go(ProfileEdit)` leaves through the early-return branch (D-A-414), so it
     * needs the same cancellation as every other exit.
     */
    @Test
    fun `opening the profile editor from the chat cancels the in-flight image upload`(): Unit = runBlocking {
        val gateway = BlockingGateway()
        val vm = viewModel(gateway)
        vm.openChat(conversation)
        vm.applyImagePick(ImagePickOutcome.Picked(listOf(picked("img-1"))))
        vm.sendPickedImages()
        withTimeout(5_000) { gateway.entered.await() }

        vm.go(AppScreen.ProfileEdit)

        withTimeout(5_000) { while (!gateway.cancelled) delay(10) }
        gateway.calls shouldBe 1
        vm.state.value.uploadingImages shouldBe false
        vm.state.value.outgoing shouldBe emptyList()
    }

    /** Re-targeting the chat itself does not leave it, so the batch keeps going. */
    @Test
    fun `going to the chat already open keeps the in-flight image upload`(): Unit = runBlocking {
        val gateway = BlockingGateway()
        val vm = viewModel(gateway)
        vm.openChat(conversation)
        vm.applyImagePick(ImagePickOutcome.Picked(listOf(picked("img-1"))))
        vm.sendPickedImages()
        withTimeout(5_000) { gateway.entered.await() }

        vm.go(AppScreen.Chat)
        delay(300)

        gateway.cancelled shouldBe false
        gateway.calls shouldBe 1
        vm.state.value.uploadingImages shouldBe true
    }

    @Test
    fun `switching accounts cancels an in-flight image upload`(): Unit = runBlocking {
        val gateway = BlockingGateway()
        val vm = viewModel(gateway)
        vm.openChat(conversation)
        vm.applyImagePick(ImagePickOutcome.Picked(listOf(picked("img-1"))))
        vm.sendPickedImages()

        withTimeout(5_000) { gateway.entered.await() }
        vm.switchAccount(bob)

        withTimeout(5_000) { while (!gateway.cancelled) delay(10) }
        gateway.calls shouldBe 1
        vm.state.value.uploadingImages shouldBe false
        vm.state.value.pickedImages shouldBe emptyList()
        vm.state.value.sending shouldBe false
        vm.state.value.outgoing shouldBe emptyList()
        // D-A-476: Bob has no stored session here, so the refused switch
        // abandons the empty namespace instead of leaving it active.
        vm.state.value.activeAccount shouldBe null
    }

    /**
     * D-A-418: the SENDING row is added before sendMessage awaits. Cancelling
     * the batch at that point used to skip both result branches and leave the
     * row "sending" forever — loadMessages only drops confirmed rows and
     * retryMessage only accepts FAILED, so it could neither settle nor retry.
     */
    @Test
    fun `backing out while the voice message is being sent leaves a retryable failed row`(): Unit = runBlocking {
        val sender = BlockingSendGateway()
        val vm = viewModel(InstantSuccessGateway(), sender)
        vm.openChat(conversation)
        startReadyVoice(vm)
        vm.sendRecordedVoice()
        withTimeout(5_000) { sender.entered.await() }
        vm.state.value.outgoing.single().delivery shouldBe OutgoingDelivery.SENDING

        vm.back() shouldBe AppScreen.Conversations

        awaitCancelledAndSettled(sender, vm)
        val rows = vm.state.value.outgoing.filter { it.conversationId == conversation.conversationId }
        rows.size shouldBe 1
        rows.single().delivery shouldBe OutgoingDelivery.FAILED
        rows.single().serverMessageId shouldBe null
        vm.state.value.outgoing.none { it.delivery == OutgoingDelivery.SENDING } shouldBe true
        vm.state.value.sending shouldBe false
    }

    @Test
    fun `going home while the image message is being sent leaves a retryable failed row`(): Unit = runBlocking {
        val sender = BlockingSendGateway()
        val vm = viewModel(InstantSuccessGateway(), sender)
        vm.openChat(conversation)
        vm.applyImagePick(ImagePickOutcome.Picked(listOf(picked("img-1"))))
        vm.sendPickedImages()
        withTimeout(5_000) { sender.entered.await() }
        vm.state.value.outgoing.single().delivery shouldBe OutgoingDelivery.SENDING

        vm.go(AppScreen.Home)

        awaitCancelledAndSettled(sender, vm)
        val rows = vm.state.value.outgoing.filter { it.conversationId == conversation.conversationId }
        rows.size shouldBe 1
        rows.single().delivery shouldBe OutgoingDelivery.FAILED
        rows.single().serverMessageId shouldBe null
        vm.state.value.outgoing.none { it.delivery == OutgoingDelivery.SENDING } shouldBe true
        vm.state.value.sending shouldBe false
    }

    /** 等待发送网关已取消且 AppViewModel 的 catch/finally 已把 SENDING 状态落定。 */
    private suspend fun awaitCancelledAndSettled(sender: BlockingSendGateway, vm: AppViewModel) {
        withTimeout(5_000) {
            while (
                !sender.cancelled ||
                vm.state.value.sending ||
                vm.state.value.outgoing.any { it.delivery == OutgoingDelivery.SENDING }
            ) {
                delay(10)
            }
        }
    }

    private suspend fun startReadyVoice(vm: AppViewModel) {
        vm.startVoiceRecording()
        // The machine only turns Ready on stop (or at the 60 s cap), so record
        // past the 1 s minimum and then stop.
        delay(1_200)
        vm.stopVoiceRecording()
        withTimeout(5_000) { while (vm.state.value.voice !is VoiceRecordingState.Ready) delay(10) }
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Ready>()
    }

    private fun picked(id: String) = PickedImage(
        id = id,
        bytes = ByteArray(16) { 1 },
        mimeType = "image/jpeg",
        width = 800,
        height = 600,
    )

    private fun viewModel(
        factory: MediaGateway,
        sender: MessageSendGateway? = null,
    ): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> CancellationConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))
        val api = OpenchatApiClient(HttpClient(CIO))
        val vm = AppViewModel(
            api = api,
            sessions = sessions,
            registry = registry,
            drafts = DraftStore(scoped),
            credentials = AgentCredentialStore(scoped),
            network = object : NetworkMonitor {
                // A blocked fake gateway never touches the network; the monitor
                // must still report online or context() refuses to start a send.
                override fun isOnline(): Boolean = true
            },
            store = store,
            momentDrafts = MomentDraftStore(scoped),
            scope = scope,
            voiceRecorder = recorder,
            voicePlayer = FakePlayer(),
            mediaGatewayFactory = { _, _ -> factory },
            messageSender = sender ?: HttpMessageSendGateway(api),
        )
        // The state's active account is populated by a switch/restore, not by
        // constructing the session controller; without it context() refuses to
        // start any send.
        vm.switchAccount(alice)
        return vm
    }

    /** Blocks inside the first registered media write until cancelled. */
    private class BlockingGateway : MediaGateway {
        val entered = CompletableDeferred<Unit>()

        @Volatile
        var cancelled = false

        @Volatile
        var calls = 0

        override suspend fun requestUpload(
            request: MediaUploadRequest,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> {
            calls += 1
            entered.complete(Unit)
            try {
                awaitCancellation()
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            }
        }

        override suspend fun uploadContent(
            mediaId: String,
            bytes: ByteArray,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> {
            calls += 1
            return ApiResult.Failure(ApiFailure.Network("unexpected content upload"))
        }
    }

    /**
     * D-A-418: uploads succeed at once, so the batch reaches sendMessage and
     * the test can cancel exactly there.
     */
    private class InstantSuccessGateway : MediaGateway {
        override suspend fun requestUpload(
            request: MediaUploadRequest,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> = ApiResult.Success(
            MediaAssetView(
                mediaId = "media-1",
                mediaType = request.mediaType,
                format = request.format,
                byteSize = request.byteSize,
                status = MediaStatus.AVAILABLE,
                createdAt = "2026-11-20T00:00:00.000Z",
                updatedAt = "2026-11-20T00:00:00.000Z",
            ),
        )

        override suspend fun uploadContent(
            mediaId: String,
            bytes: ByteArray,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> = ApiResult.Success(
            MediaAssetView(
                mediaId = mediaId,
                mediaType = MediaType.IMAGE,
                format = MediaFormat.JPEG,
                byteSize = bytes.size.toLong(),
                status = MediaStatus.AVAILABLE,
                createdAt = "2026-11-20T00:00:00.000Z",
                updatedAt = "2026-11-20T00:00:00.000Z",
            ),
        )
    }

    /** Blocks inside sendMessage so cancellation happens after the row exists. */
    private class BlockingSendGateway : MessageSendGateway {
        val entered = CompletableDeferred<Unit>()

        @Volatile
        var cancelled = false

        override suspend fun sendMessage(
            baseUrl: String,
            token: String,
            conversationId: String,
            request: ConversationSendMessageRequest,
            idempotencyKey: String,
        ): ApiResult<SendMessageResult> {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            }
        }
    }

    /** Fails immediately, so the batch settles without any message send. */
    private class FailingGateway : MediaGateway {
        @Volatile
        var calls = 0

        override suspend fun requestUpload(
            request: MediaUploadRequest,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> {
            calls += 1
            return ApiResult.Failure(ApiFailure.Network("offline"))
        }

        override suspend fun uploadContent(
            mediaId: String,
            bytes: ByteArray,
            idempotencyKey: String,
        ): ApiResult<MediaAssetView> = ApiResult.Failure(ApiFailure.Network("offline"))
    }

    private class FakeRecorder : VoiceRecorderPort {
        override fun start(): String? = null

        /** A minimal MPEG_4 header: [size][ftyp] at offset 4 (see VoiceValidator). */
        override fun stop(): ByteArray {
            val bytes = ByteArray(16)
            "ftyp".toByteArray(Charsets.US_ASCII).copyInto(bytes, 4)
            return bytes
        }

        override fun cancel() = Unit
    }

    private class FakePlayer : VoicePlayerPort {
        override fun play(
            bytes: ByteArray,
            onProgress: (Long, Long) -> Unit,
            onCompleted: () -> Unit,
            onError: (String) -> Unit,
        ): Boolean = false

        override fun pause() = Unit
        override fun resume() = Unit
        override fun stop() = Unit
    }
}

private class CancellationConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}