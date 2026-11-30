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
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.DraftStore
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.KeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.client.android.media.VoicePlayerPort
import openchat.client.android.media.VoiceRecorderPort
import openchat.client.android.media.VoiceRecordingState
import openchat.contracts.model.ConversationSummary
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * D-A-343 / code review BLOCKER-1, SUGGESTION-4.
 *
 * Switching accounts or signing out must drop every piece of transient state:
 * the microphone is released, the recording state machine returns to Idle, the
 * composer is emptied, and a failure while signing out is reported instead of
 * being swallowed (which used to claim success while credentials remained).
 */
class TransientStateResetTest {
    private val server = ServerProfile("01H8ZY0A0A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B0B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C0B0B0B0B0B0B0B0B0C"), "Bob", "bob")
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
    fun `switching accounts releases the microphone and clears account-local drafts`() = runBlocking {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> InertConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))

        val vm = viewModel(store, registry, scoped, sessions)

        vm.openChat(conversation)
        vm.startVoiceRecording()
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Recording>()
        recorder.starts shouldBe 1

        vm.editMomentContent("Alice 的未发布动态")
        vm.state.value.composer.content shouldBe "Alice 的未发布动态"

        val cancelsBeforeSwitch = recorder.cancels
        vm.switchAccount(bob)
        // The open microphone must be closed before the next account starts.
        recorder.cancels shouldBe cancelsBeforeSwitch + 1
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        // Account A's unpublished draft must not appear in account B.
        vm.state.value.composer.content shouldBe ""
        vm.state.value.outgoing shouldBe emptyList()

        // Recording works again for the new account after its chat is opened.
        vm.openChat(conversation)
        vm.startVoiceRecording()
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Recording>()
        recorder.starts shouldBe 2
        delay(150)
    }

    @Test
    fun `signing out clears transient state and reports success only when storage succeeds`() {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> InertConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))

        val vm = viewModel(store, registry, scoped, sessions)
        vm.openChat(conversation)
        vm.startVoiceRecording()

        val cancelsBeforeSignOut = recorder.cancels
        vm.signOut()

        recorder.cancels shouldBe cancelsBeforeSignOut + 1
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Content<String>>()
    }

    @Test
    fun `signing out reports a storage failure instead of claiming success`() {
        val store = FailingRemoveAllStore()
        val registry = Registry(InMemoryKeyValueStore())
        registry.addServer(server)
        registry.addAccount(alice)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> InertConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))
        registry.setLastActive(alice.key)

        val vm = viewModel(InMemoryKeyValueStore(), registry, scoped, sessions)

        vm.signOut()

        // The microphone is still released first (reset happens before storage),
        // but the UI must not say "已退出" when the wipe failed.
        vm.state.value.voice shouldBe VoiceRecordingState.Idle
        val message = vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Failure>()
        message.message.contains("清理失败") shouldBe true
        // D-A-451: a failed wipe must not leave the account logically signed in —
        // otherwise the next launch auto-restores the account the user left.
        sessions.activeAccount shouldBe null
        scoped.active shouldBe null
        registry.lastActive() shouldBe null
        sessions.liveConnectionCount shouldBe 0
    }

    @Test
    fun `a rejected account switch leaves the current recording and draft untouched`() {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> InertConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))

        val vm = viewModel(store, registry, scoped, sessions)
        vm.openChat(conversation)
        vm.startVoiceRecording()
        vm.editMomentContent("Alice 的未发布动态")

        // The target account's server record is missing, so nothing is switched.
        val ghost = AccountSummary(
            ServerAccountKey("ghost-server-id", "ghost-account-id"),
            "Ghost",
            "ghost",
        )
        val cancelsBeforeSwitch = recorder.cancels
        vm.switchAccount(ghost)

        vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Failure>()
        vm.state.value.voice.shouldBeInstanceOf<VoiceRecordingState.Recording>()
        vm.state.value.composer.content shouldBe "Alice 的未发布动态"
        recorder.cancels shouldBe cancelsBeforeSwitch
    }

    @Test
    fun `sign-out reports a commit failure that only returns false`() {
        val prefs = openchat.client.android.data.ToggleCommitPreferences()
        val store = openchat.client.android.data.SharedPreferencesKeyValueStore(prefs)
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> InertConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))

        val vm = viewModel(store, registry, scoped, sessions)
        // Disk goes read-only after the session was stored: commit() returns
        // false, it does not throw. The UI must still report the failed wipe.
        prefs.failCommits = true

        vm.signOut()

        val message = vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Failure>()
        message.message.contains("清理失败") shouldBe true
    }

    private fun viewModel(
        store: KeyValueStore,
        registry: Registry,
        scoped: AccountScopedStore,
        sessions: SessionController,
    ): AppViewModel = AppViewModel(
        api = OpenchatApiClient(HttpClient(CIO)),
        sessions = sessions,
        registry = registry,
        drafts = DraftStore(scoped),
        credentials = AgentCredentialStore(scoped),
        network = object : NetworkMonitor {
            override fun isOnline(): Boolean = false
        },
        store = store,
        momentDrafts = MomentDraftStore(scoped),
        scope = scope,
        voiceRecorder = recorder,
        voicePlayer = FakePlayer(),
    )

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

    private class FailingRemoveAllStore : KeyValueStore {
        private val delegate = InMemoryKeyValueStore()
        override fun getString(key: String): String? = delegate.getString(key)
        override fun putString(key: String, value: String) = delegate.putString(key, value)
        override fun remove(key: String) = delegate.remove(key)
        override fun removeAll(prefix: String): Unit = throw IllegalStateException("disk full")
        override fun keysWithPrefix(prefix: String): List<String> = delegate.keysWithPrefix(prefix)
    }
}

private class InertConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
