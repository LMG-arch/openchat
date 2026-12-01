package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
 * D-A-476 (same family as D-A-450).
 *
 * [SessionController.switchTo] activates the target namespace before it reads
 * the stored session. When that session is missing, unreadable, or expired the
 * switch is refused, but the empty namespace stayed active and the last-active
 * marker pointed at the dead account. A cold start would then try the dead
 * account first and give up, hiding the account that still has a valid session.
 * A refused switch must abandon the empty namespace and restore the previous
 * last-active marker without wiping any stored data.
 */
class AccountSwitchRefusedSessionTest {
    private val server = ServerProfile("01H8ZY0A0A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B0B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C0B0B0B0B0B0B0B0B0C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `refused switch to an account without a session abandons the empty namespace`() {
        val fixture = fixture()
        fixture.sessions.activate(alice.key)
        fixture.sessions.saveSession(session("alice-token"))
        fixture.sessions.switchTo(alice.key, server.baseUrl)
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.activeAccount shouldBe null
        fixture.sessions.activeAccount shouldBe null
        fixture.scoped.active shouldBe null
        fixture.sessions.liveConnectionCount shouldBe 0
        // The marker the refused switch had moved to Bob goes back to Alice so
        // a cold start can still auto-restore her usable session (D-A-450).
        fixture.registry.lastActive() shouldBe alice.key
        // Alice's stored session must survive the abandon untouched.
        fixture.sessions.switchTo(alice.key, server.baseUrl) shouldBe true
        fixture.sessions.currentSession()?.accessToken shouldBe "alice-token"
    }

    @Test
    fun `refused switch to an expired session abandons the empty namespace`() {
        val fixture = fixture()
        fixture.sessions.activate(alice.key)
        fixture.sessions.saveSession(session("alice-token"))
        fixture.sessions.switchTo(alice.key, server.baseUrl)
        fixture.sessions.activate(bob.key)
        fixture.sessions.saveSession(
            StoredDeviceSession("s-expired", "bob-token", "r", "2020-01-01T00:00:00Z"),
        )
        fixture.sessions.switchTo(alice.key, server.baseUrl)
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.activeAccount shouldBe null
        fixture.sessions.activeAccount shouldBe null
        fixture.scoped.active shouldBe null
        fixture.sessions.liveConnectionCount shouldBe 0
        fixture.registry.lastActive() shouldBe alice.key
    }

    @Test
    fun `successful switch keeps the target account active and last active`() {
        val fixture = fixture()
        fixture.sessions.activate(alice.key)
        fixture.sessions.saveSession(session("alice-token"))
        fixture.sessions.activate(bob.key)
        fixture.sessions.saveSession(session("bob-token"))
        fixture.sessions.switchTo(alice.key, server.baseUrl)
        val vm = viewModel(fixture)

        vm.switchAccount(bob)

        vm.state.value.screen shouldBe AppScreen.Home
        vm.state.value.activeAccount?.key shouldBe bob.key
        fixture.sessions.activeAccount?.key shouldBe bob.key
        fixture.scoped.active shouldBe bob.key
        fixture.sessions.liveConnectionCount shouldBe 1
        fixture.registry.lastActive() shouldBe bob.key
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
