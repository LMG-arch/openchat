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

/**
 * D-A-412.
 *
 * The server-issued session was persisted and the live channel opened without
 * asking whether it is actually usable. D-A-411 made [SessionController]
 * treat a past (or unparseable) `expiresAt` as absent, so a login or
 * registration answered with such a session would land on Home with
 * `activeAccount` set — every business call then fails with "会话已失效" and
 * Home offers no login entry (D-A-404 family). The success path must verify
 * the freshly stored session before claiming success.
 */
class IssuedSessionValidityTest {
    private val server = ServerProfile("0190a000-0000-7000-8000-00000000000b", "服务器 B", "http://127.0.0.1:1")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `login with an already expired issued session stays on auth`(): Unit = runBlocking {
        val opens = linkedMapOf<String, String>()
        val (vm, sessions) = viewModel(opens, expiresAt = "2020-01-01T00:00:00Z")

        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Failure) delay(10) }

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.auth.shouldBeInstanceOf<UiState.Failure>().message shouldContain "失效"
        sessions.liveConnectionCount shouldBe 0
        opens.isEmpty() shouldBe true
    }

    @Test
    fun `login with an unparseable issued expiry stays on auth`(): Unit = runBlocking {
        val opens = linkedMapOf<String, String>()
        val (vm, sessions) = viewModel(opens, expiresAt = "not-a-timestamp")

        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Failure) delay(10) }

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.auth.shouldBeInstanceOf<UiState.Failure>().message shouldContain "失效"
        sessions.liveConnectionCount shouldBe 0
        opens.isEmpty() shouldBe true
    }

    @Test
    fun `registration with an already expired issued session stays on auth`(): Unit = runBlocking {
        val opens = linkedMapOf<String, String>()
        val (vm, sessions) = viewModel(opens, expiresAt = "2020-01-01T00:00:00Z")

        vm.selectServer(server)
        vm.register("Alice", "alice", "pw")
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Failure) delay(10) }

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.auth.shouldBeInstanceOf<UiState.Failure>().message shouldContain "失效"
        sessions.liveConnectionCount shouldBe 0
        opens.isEmpty() shouldBe true
    }

    @Test
    fun `a login with a usable issued session still reaches home`(): Unit = runBlocking {
        val opens = linkedMapOf<String, String>()
        val (vm, sessions) = viewModel(opens, expiresAt = "2030-01-01T00:00:00Z")

        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (vm.state.value.screen != AppScreen.Home) delay(10) }

        vm.state.value.activeAccount?.key?.accountId shouldBe ACCOUNT_ID
        sessions.liveConnectionCount shouldBe 1
        opens.values.toList() shouldBe listOf(server.baseUrl)
    }

    private fun viewModel(
        opens: MutableMap<String, String>,
        expiresAt: String,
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
                IssuedSessionValidityIdleConnection(key)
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
            auth = ExpiringAuth(expiresAt),
        )
        return vm to sessions
    }

    private class ExpiringAuth(private val expiresAt: String) : AuthGateway {
        override suspend fun login(
            baseUrl: String,
            request: HumanLoginRequest,
        ): ApiResult<HumanLoginView> = ApiResult.Success(
            HumanLoginView(
                accountId = ACCOUNT_ID,
                sessionId = "session-$ACCOUNT_ID",
                accessToken = "access-$ACCOUNT_ID",
                refreshToken = "refresh-$ACCOUNT_ID",
                expiresAt = expiresAt,
            ),
        )

        override suspend fun register(
            baseUrl: String,
            request: HumanRegistrationRequest,
            idempotencyKey: String,
        ): ApiResult<AccountRegistrationView> = ApiResult.Success(
            AccountRegistrationView(
                accountId = ACCOUNT_ID,
                actorType = ActorType.HUMAN,
                registerChannel = RegisterChannel.HUMAN,
                displayName = request.displayName,
                createdAt = "2026-11-29T00:00:00Z",
                credential = null,
                deviceSession = IssuedDeviceSessionView(
                    sessionId = "session-$ACCOUNT_ID",
                    accessToken = "access-$ACCOUNT_ID",
                    refreshToken = "refresh-$ACCOUNT_ID",
                    expiresAt = expiresAt,
                ),
            ),
        )
    }

    private companion object {
        const val ACCOUNT_ID = "0190a000-0000-7000-8000-0000000000b1"
    }
}

private class IssuedSessionValidityIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
