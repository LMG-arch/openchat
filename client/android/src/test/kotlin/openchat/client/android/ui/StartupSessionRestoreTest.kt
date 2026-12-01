package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import openchat.client.android.mode.AppRunMode
import openchat.client.android.mode.ModeRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * D-A-450. `AppContainer.restoreSession()` promised to resume the last active
 * account after a process restart but had no caller, so a cold start always
 * ignored the persisted last-active marker and device session. Client-only mode
 * now resumes it once the run mode is chosen; combined / server-only modes keep
 * the host page and never jump to Home.
 */
class StartupSessionRestoreTest {
    private val server = ServerProfile("01H8ZY0E0E0E0E0E0E0E0E0E0E", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0F0F0F0F0F0F0F0F0F0F"), "Alice", "alice")
    private val fixedNow: Instant = Instant.parse("2026-11-29T12:00:00Z")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `client-only mode resumes the last active account after a restart`() {
        val fixture = fixture()
        seedAlice(fixture, expiresAt = "2027-01-01T00:00:00Z")
        val vm = viewModel(fixture)

        vm.selectMode(AppRunMode.CLIENT_ONLY)

        vm.state.value.screen shouldBe AppScreen.Home
        vm.state.value.activeAccount?.key shouldBe alice.key
        vm.state.value.selectedServer?.serverId shouldBe server.serverId
        fixture.sessions.liveConnectionCount shouldBe 1
        val message = vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Content<String>>()
        message.value.contains("已恢复上次登录") shouldBe true
    }

    @Test
    fun `an expired stored session is refused and lands on server selection without wiping data`() {
        val fixture = fixture()
        seedAlice(fixture, expiresAt = "2026-11-29T11:59:59Z")
        val vm = viewModel(fixture)

        vm.selectMode(AppRunMode.CLIENT_ONLY)

        vm.state.value.screen shouldBe AppScreen.ServerSelection
        vm.state.value.activeAccount shouldBe null
        // switchTo activated the namespace before refusing; it must not stay active...
        fixture.sessions.activeAccount shouldBe null
        fixture.scoped.active shouldBe null
        fixture.sessions.liveConnectionCount shouldBe 0
        // ...and the refused restore must not erase the stored session or the marker.
        fixture.registry.lastActive() shouldBe alice.key
        fixture.scoped.activate(alice.key)
        (fixture.scoped.get("session.device") != null) shouldBe true
    }

    @Test
    fun `no last active account leaves the server selection untouched`() {
        val fixture = fixture()
        val vm = viewModel(fixture)

        vm.selectMode(AppRunMode.CLIENT_ONLY)

        vm.state.value.screen shouldBe AppScreen.ServerSelection
        vm.state.value.activeAccount shouldBe null
        fixture.sessions.liveConnectionCount shouldBe 0
    }

    @Test
    fun `combined mode does not auto-restore and keeps the host page`() {
        val fixture = fixture()
        seedAlice(fixture, expiresAt = "2027-01-01T00:00:00Z")
        val vm = viewModel(fixture)

        vm.selectMode(AppRunMode.COMBINED)

        vm.state.value.screen shouldBe AppScreen.ServerHost
        vm.state.value.activeAccount shouldBe null
        fixture.sessions.activeAccount shouldBe null
        fixture.sessions.liveConnectionCount shouldBe 0
    }

    private fun seedAlice(fixture: Fixture, expiresAt: String) {
        fixture.registry.setLastActive(alice.key)
        fixture.sessions.activate(alice.key)
        fixture.sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", expiresAt))
        fixture.sessions.abandonActiveSession()
    }

    @Test
    fun `a failed sign-out wipe is not resurrected by the next client-only start`() {
        val fixture = fixture(wipeFails = true)
        seedAlice(fixture, expiresAt = "2027-01-01T00:00:00Z")
        // A real sign-out happens with the account active, not on a cold start.
        fixture.sessions.activate(alice.key)
        val vm = viewModel(fixture)

        vm.signOut()
        vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Failure>()

        vm.selectMode(AppRunMode.CLIENT_ONLY)

        vm.state.value.screen shouldBe AppScreen.ServerSelection
        vm.state.value.activeAccount shouldBe null
        fixture.sessions.activeAccount shouldBe null
        fixture.sessions.liveConnectionCount shouldBe 0
    }

    private fun fixture(wipeFails: Boolean = false): Fixture {
        val store: KeyValueStore = if (wipeFails) FailingWipeStore() else InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, _, _ -> InertConnection(key) },
            now = { fixedNow },
        )
        return Fixture(store, registry, scoped, sessions)
    }

    private fun viewModel(fixture: Fixture): AppViewModel = AppViewModel(
        api = OpenchatApiClient(HttpClient(CIO)),
        sessions = fixture.sessions,
        registry = fixture.registry,
        drafts = DraftStore(fixture.scoped),
        credentials = AgentCredentialStore(fixture.scoped),
        network = object : NetworkMonitor {
            override fun isOnline(): Boolean = false
        },
        store = fixture.store,
        momentDrafts = MomentDraftStore(fixture.scoped),
        scope = scope,
        // D-A-473: selecting a serving mode must actually succeed here; without a
        // runtime the switch now rolls the screen back and this test would only be
        // observing a failed start rather than the host page it wants to check.
        modeRuntime = AlwaysStartedRuntime,
    )

    private object AlwaysStartedRuntime : ModeRuntime {
        override fun startLocalServer(bindHost: String, port: Int): String? = null
        override fun restartLocalServer(bindHost: String, port: Int): String? = null
        override fun stopLocalServer(): String? = null
    }

    private class Fixture(
        val store: KeyValueStore,
        val registry: Registry,
        val scoped: AccountScopedStore,
        val sessions: SessionController,
    )

    /** Delegating store whose prefix wipe always fails (read-only disk during sign-out). */
    private class FailingWipeStore(
        private val backing: KeyValueStore = InMemoryKeyValueStore(),
    ) : KeyValueStore {
        override fun getString(key: String): String? = backing.getString(key)
        override fun putString(key: String, value: String) = backing.putString(key, value)
        override fun remove(key: String) = backing.remove(key)
        override fun removeAll(prefix: String): Unit = throw IllegalStateException("disk full")
        override fun keysWithPrefix(prefix: String): List<String> = backing.keysWithPrefix(prefix)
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
}