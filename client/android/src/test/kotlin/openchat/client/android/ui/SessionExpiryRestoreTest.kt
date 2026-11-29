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
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * D-A-411.
 *
 * [SessionController.switchTo] used to treat any decodable stored session as
 * usable, opening a live channel even when `expiresAt` was already in the past.
 * Every later request then failed with 401 while the home screen offered no way
 * to log in again. An expired or unparsable `expiresAt` must behave like a
 * missing session: no live channel, land on the auth page (D-A-404).
 */
class SessionExpiryRestoreTest {
    private val server = ServerProfile("01H8ZY0E0E0E0E0E0E0E0E0E0E", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0F0F0F0F0F0F0F0F0F0F"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0G0G0G0G0G0G0G0G0G0G"), "Bob", "bob")
    private val fixedNow: Instant = Instant.parse("2026-11-29T12:00:00Z")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `switching to an account with an expired session lands on auth`() {
        val fixture = fixture()
        seedAlice(fixture)
        // The session is structurally valid but its deadline has passed.
        fixture.sessions.activate(bob.key)
        fixture.sessions.saveSession(session("bob-token", "2026-11-29T11:59:59Z"))
        fixture.sessions.activate(alice.key)
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.selectedServer?.serverId shouldBe server.serverId
        val message = vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Failure>()
        message.message.contains("重新登录") shouldBe true
        fixture.sessions.liveConnectionCount shouldBe 0
    }

    @Test
    fun `a session expiring exactly now is treated as expired`() {
        val fixture = fixture()
        seedAlice(fixture)
        fixture.sessions.activate(bob.key)
        fixture.sessions.saveSession(session("bob-token", "2026-11-29T12:00:00Z"))
        fixture.sessions.activate(alice.key)
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Auth
        fixture.sessions.liveConnectionCount shouldBe 0
    }

    @Test
    fun `a session whose expiresAt cannot be parsed lands on auth`() {
        val fixture = fixture()
        seedAlice(fixture)
        fixture.sessions.activate(bob.key)
        fixture.sessions.saveSession(session("bob-token", "not-a-timestamp"))
        fixture.sessions.activate(alice.key)
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.selectedServer?.serverId shouldBe server.serverId
        val message = vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Failure>()
        message.message.contains("重新登录") shouldBe true
        fixture.sessions.liveConnectionCount shouldBe 0
    }

    @Test
    fun `switching to an account with an unexpired session still opens home`() {
        val fixture = fixture()
        seedAlice(fixture)
        fixture.sessions.activate(bob.key)
        fixture.sessions.saveSession(session("bob-token", "2026-11-29T12:00:01Z"))
        fixture.sessions.activate(alice.key)
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Home
        fixture.sessions.liveConnectionCount shouldBe 1
    }

    private fun seedAlice(fixture: Fixture) {
        fixture.sessions.activate(alice.key)
        fixture.sessions.saveSession(session("alice-token", "2027-01-01T00:00:00Z"))
    }

    private fun fixture(): Fixture {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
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
    )

    private fun session(token: String, expiresAt: String) =
        StoredDeviceSession("s-$token", token, "r", expiresAt)

    private class Fixture(
        val store: InMemoryKeyValueStore,
        val registry: Registry,
        val scoped: AccountScopedStore,
        val sessions: SessionController,
    )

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
