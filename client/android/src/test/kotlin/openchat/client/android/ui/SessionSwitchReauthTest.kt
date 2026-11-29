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

/**
 * D-A-404.
 *
 * [SessionController.switchTo] returns `false` both when the target account has
 * no stored session and when its stored session cannot be decoded. The caller
 * used to stay on the home screen with a "please log in again" banner, but the
 * home screen offers no login entry, so the account was unreachable: every
 * request failed with "session expired" and the only way out was to sign out.
 * A switch that cannot restore a session must land on the auth page for the
 * same server instead.
 */
class SessionSwitchReauthTest {
    private val server = ServerProfile("01H8ZY0A0A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B0B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C0B0B0B0B0B0B0B0B0C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `switching to an account without a session lands on auth instead of home`() {
        val fixture = fixture()
        fixture.sessions.activate(alice.key)
        fixture.sessions.saveSession(session("alice-token"))
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.selectedServer?.serverId shouldBe server.serverId
        val message = vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Failure>()
        message.message.contains("重新登录") shouldBe true
        // The previous account's live channel is closed by the switch; the
        // unusable target must not get one either.
        fixture.sessions.liveConnectionCount shouldBe 0
    }

    @Test
    fun `switching to an account whose stored session is corrupt lands on auth`() {
        val fixture = fixture()
        // A corrupt blob can never decode, so the target behaves like an
        // account without a session and must re-authenticate.
        fixture.sessions.activate(bob.key)
        fixture.scoped.put("session.device", "{not-json")
        fixture.sessions.activate(alice.key)
        fixture.sessions.saveSession(session("alice-token"))
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.selectedServer?.serverId shouldBe server.serverId
        val message = vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Failure>()
        message.message.contains("重新登录") shouldBe true
        fixture.sessions.liveConnectionCount shouldBe 0
    }

    @Test
    fun `switching to an account with a valid session still opens home`() {
        val fixture = fixture()
        fixture.sessions.activate(alice.key)
        fixture.sessions.saveSession(session("alice-token"))
        fixture.sessions.activate(bob.key)
        fixture.sessions.saveSession(session("bob-token"))
        fixture.sessions.activate(alice.key)
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Home
        fixture.sessions.liveConnectionCount shouldBe 1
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

    private fun session(token: String) =
        StoredDeviceSession("s-$token", token, "r", "2027-01-01T00:00:00Z")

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
