package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.ActorType
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.IssuedDeviceSessionView
import openchat.contracts.model.RegisterChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * D-A-408: the contract allows `device_session` to be null, and registration
 * without a session used to take the user to Home anyway. Home has no login
 * entry once an account is active (D-A-404), so every business call would fail
 * with no way back. Registration must stay on the auth page and ask for a
 * sign-in instead; a normal registration (session issued) is unchanged.
 */
class RegisterWithoutSessionTest {
    private val server = ServerProfile("0190a000-0000-7000-8000-00000000000a", "服务器 A", "http://127.0.0.1:1")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `registration without a device session stays on auth with no live connection`(): Unit = runBlocking {
        val auth = RegisterAuth(session = null)
        val opens = ConcurrentHashMap<String, String>()
        val (vm, sessions) = viewModel(auth, opens)

        vm.selectServer(server)
        vm.register("Alice", "alice", "pw")
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Failure) delay(10) }

        vm.state.value.screen shouldBe AppScreen.Auth
        val failure = vm.state.value.auth.shouldBeInstanceOf<UiState.Failure>()
        failure.message shouldContain "设备会话"
        sessions.liveConnectionCount shouldBe 0
        opens.isEmpty() shouldBe true
        // The account exists on the server and is kept for the follow-up login.
        vm.state.value.activeAccount?.key?.accountId shouldBe ACCOUNT_ID
        vm.state.value.accounts.map { it.key.accountId } shouldBe listOf(ACCOUNT_ID)
    }

    @Test
    fun `signing in after a session-less registration still reaches home`(): Unit = runBlocking {
        val auth = RegisterAuth(session = null)
        val opens = ConcurrentHashMap<String, String>()
        val (vm, sessions) = viewModel(auth, opens)

        vm.selectServer(server)
        vm.register("Alice", "alice", "pw")
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Failure) delay(10) }

        vm.login("alice", "pw")
        withTimeout(5_000) { while (vm.state.value.screen != AppScreen.Home) delay(10) }

        vm.state.value.activeAccount?.key?.accountId shouldBe ACCOUNT_ID
        sessions.liveConnectionCount shouldBe 1
        opens.values.toList() shouldBe listOf(server.baseUrl)
    }

    @Test
    fun `registration that issues a session still activates and opens home`(): Unit = runBlocking {
        val auth = RegisterAuth(
            session = IssuedDeviceSessionView(
                sessionId = "session-$ACCOUNT_ID",
                accessToken = "access-$ACCOUNT_ID",
                refreshToken = "refresh-$ACCOUNT_ID",
                expiresAt = "2030-01-01T00:00:00Z",
            ),
        )
        val opens = ConcurrentHashMap<String, String>()
        val (vm, sessions) = viewModel(auth, opens)

        vm.selectServer(server)
        vm.register("Alice", "alice", "pw")
        withTimeout(5_000) { while (vm.state.value.screen != AppScreen.Home) delay(10) }

        vm.state.value.activeAccount?.key?.accountId shouldBe ACCOUNT_ID
        sessions.liveConnectionCount shouldBe 1
        opens.values.toList() shouldBe listOf(server.baseUrl)
    }

    private fun viewModel(
        auth: AuthGateway,
        opens: MutableMap<String, String>,
    ): Pair<AppViewModel, SessionController> {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, baseUrl, _ ->
                opens[key.accountId] = baseUrl
                RegisterIdleConnection(key)
            },
        )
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
            auth = auth,
        )
        return vm to sessions
    }

    private class RegisterAuth(private val session: IssuedDeviceSessionView?) : AuthGateway {
        override suspend fun login(
            baseUrl: String,
            request: HumanLoginRequest,
        ): ApiResult<HumanLoginView> = ApiResult.Success(
            HumanLoginView(
                accountId = ACCOUNT_ID,
                sessionId = "session-$ACCOUNT_ID",
                accessToken = "access-$ACCOUNT_ID",
                refreshToken = "refresh-$ACCOUNT_ID",
                expiresAt = "2030-01-01T00:00:00Z",
            ),
        )

        override suspend fun register(
            baseUrl: String,
            request: HumanRegistrationRequest,
            idempotencyKey: String,
        ): ApiResult<AccountRegistrationView> {
            return ApiResult.Success(
                AccountRegistrationView(
                    accountId = ACCOUNT_ID,
                    actorType = ActorType.HUMAN,
                    registerChannel = RegisterChannel.HUMAN,
                    displayName = request.displayName,
                    createdAt = "2026-11-29T00:00:00Z",
                    credential = null,
                    deviceSession = session,
                ),
            )
        }
    }

    private companion object {
        const val ACCOUNT_ID = "0190a000-0000-7000-8000-0000000000a1"
    }
}

private class RegisterIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
