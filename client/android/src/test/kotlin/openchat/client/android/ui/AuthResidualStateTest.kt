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
import kotlinx.coroutines.withTimeout
import openchat.client.android.core.ApiResult
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.AuthGateway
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
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * D-A-505 (code review SUGGESTION-1).
 *
 * `auth` is account-level UI state: after a successful login it holds
 * `UiState.Content(AccountSummary)`, and `AuthScreen` renders it through
 * `MessageBanner`, which prints the data-class `toString()`. Sign-out and
 * account switch used to clear every other account-level field but leave
 * `auth` behind, so the login page of a shared device displayed the previous
 * account's key, display name and username.
 */
class AuthResidualStateTest {
    private val server = ServerProfile(
        "0190a000-0000-7000-8000-00000000000a",
        "本地",
        "http://127.0.0.1:1",
    )
    private val aliceKey = ServerAccountKey(server.serverId, "0190a000-0000-7000-8000-0000000000a1")
    private val bobKey = ServerAccountKey(server.serverId, "0190a000-0000-7000-8000-0000000000b1")
    private val bob = AccountSummary(bobKey, "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `signing out clears the login banner of the previous account`(): Unit = runBlocking {
        val vm = viewModel()
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.signOut()

        vm.state.value.auth shouldBe null
        vm.state.value.screen shouldBe AppScreen.Auth
    }

    @Test
    fun `switching accounts clears the login banner of the previous account`(): Unit = runBlocking {
        val vm = viewModel()
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.switchAccount(bob)

        vm.state.value.auth shouldBe null
        vm.state.value.screen shouldBe AppScreen.Home
    }

    private suspend fun awaitAuthContent(vm: AppViewModel) {
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Content) delay(10) }
        vm.state.value.auth.shouldBeInstanceOf<UiState.Content<AccountSummary>>()
    }

    private fun viewModel(): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(AccountSummary(aliceKey, "Alice", "alice"))
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, _, _ -> IdleConnection(key) },
        )
        // Bob must have a readable stored session so the switch really lands home.
        sessions.activate(bobKey)
        sessions.saveSession(
            StoredDeviceSession(
                "session-bob",
                "token-bob",
                "refresh-bob",
                "2030-01-01T00:00:00Z",
            ),
        )
        return AppViewModel(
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
            auth = SucceedingAuth(),
        )
    }

    private class SucceedingAuth : AuthGateway {
        override suspend fun login(
            baseUrl: String,
            request: HumanLoginRequest,
        ): ApiResult<HumanLoginView> = ApiResult.Success(
            HumanLoginView(
                accountId = "0190a000-0000-7000-8000-0000000000a1",
                sessionId = "session-alice",
                accessToken = "token-alice",
                refreshToken = "refresh-alice",
                expiresAt = "2030-01-01T00:00:00Z",
            ),
        )

        override suspend fun register(
            baseUrl: String,
            request: HumanRegistrationRequest,
            idempotencyKey: String,
        ): ApiResult<AccountRegistrationView> = error("register is not used in this test")
    }

    private class IdleConnection(override val key: ServerAccountKey) : LiveConnection {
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