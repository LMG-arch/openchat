package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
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
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-376: a login / registration response belongs to the attempt that
 * started it. A late success must not register an account, activate a session,
 * open a live connection or take the home screen for a server the user has
 * since replaced (or after sign-out); a late failure must not overwrite the
 * newer attempt's success.
 */
class AuthStaleResponseTest {
    private val serverA = ServerProfile("0190a000-0000-7000-8000-00000000000a", "服务器 A", "http://127.0.0.1:1")
    private val serverB = ServerProfile("0190a000-0000-7000-8000-00000000000b", "服务器 B", "http://127.0.0.1:2")
    private val serverC = ServerProfile("0190a000-0000-7000-8000-00000000000c", "服务器 C", "http://127.0.0.1:3")
    private val alice = AccountSummary(ServerAccountKey(serverA.serverId, "0190a000-0000-7000-8000-0000000000a1"), "Alice", "alice")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late login success for an abandoned server never takes over`(): Unit = runBlocking {
        val auth = ControllableAuth()
        auth.hold(0)
        auth.respond(0, ApiResult.Success(view("0190a000-0000-7000-8000-0000000000b1")))
        auth.respond(1, ApiResult.Success(view("0190a000-0000-7000-8000-0000000000c1")))
        val opens = ConcurrentHashMap<String, String>()
        val vm = viewModel(auth, opens)

        vm.selectServer(serverB)
        vm.login("bob", "pw")
        withTimeout(5_000) { while (auth.callCount < 1) delay(10) }

        // The user abandons B and signs in on C instead.
        vm.selectServer(serverC)
        vm.login("carol", "pw")
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key?.serverId != serverC.serverId) delay(10) }

        auth.release(0)
        withTimeout(5_000) { auth.returned(0).await() }
        delay(200)

        vm.state.value.activeAccount?.key?.serverId shouldBe serverC.serverId
        vm.state.value.screen shouldBe AppScreen.Home
        vm.state.value.accounts.map { it.key.serverId } shouldBe listOf(serverC.serverId)
        opens.values.toList() shouldBe listOf(serverC.baseUrl)
    }

    @Test
    fun `a late login success after sign out does not sign the user back in`(): Unit = runBlocking {
        val auth = ControllableAuth()
        auth.hold(0)
        auth.respond(0, ApiResult.Success(view("0190a000-0000-7000-8000-0000000000b1")))
        val opens = ConcurrentHashMap<String, String>()
        val vm = viewModel(auth, opens, active = alice)

        vm.selectServer(serverB)
        vm.login("bob", "pw")
        withTimeout(5_000) { while (auth.callCount < 1) delay(10) }

        vm.signOut()
        auth.release(0)
        withTimeout(5_000) { auth.returned(0).await() }
        delay(200)

        vm.state.value.activeAccount shouldBe null
        vm.state.value.accounts.map { it.key.accountId } shouldBe listOf(alice.key.accountId)
        // Sign-out keeps the selected server and shows the auth page; the
        // stale success must not have moved the user past it.
        vm.state.value.screen shouldBe AppScreen.Auth
    }

    @Test
    fun `a late failure for an abandoned server never overwrites the newer success`(): Unit = runBlocking {
        val auth = ControllableAuth()
        auth.hold(0)
        auth.respond(0, ApiResult.Failure(ApiFailure.Network("stale failure")))
        auth.respond(1, ApiResult.Success(view("0190a000-0000-7000-8000-0000000000c1")))
        val opens = ConcurrentHashMap<String, String>()
        val vm = viewModel(auth, opens)

        vm.selectServer(serverB)
        vm.login("bob", "pw")
        withTimeout(5_000) { while (auth.callCount < 1) delay(10) }

        vm.selectServer(serverC)
        vm.login("carol", "pw")
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key?.serverId != serverC.serverId) delay(10) }

        auth.release(0)
        withTimeout(5_000) { auth.returned(0).await() }
        delay(200)

        vm.state.value.activeAccount?.key?.serverId shouldBe serverC.serverId
        vm.state.value.auth.shouldBeInstanceOf<UiState.Content<AccountSummary>>()
            .value.key.serverId shouldBe serverC.serverId
    }

    @Test
    fun `a normal login still activates the account and opens home`(): Unit = runBlocking {
        val auth = ControllableAuth()
        auth.respond(0, ApiResult.Success(view("0190a000-0000-7000-8000-0000000000c1")))
        val opens = ConcurrentHashMap<String, String>()
        val vm = viewModel(auth, opens)

        vm.selectServer(serverC)
        vm.login("carol", "pw")
        withTimeout(5_000) { while (vm.state.value.activeAccount == null) delay(10) }

        vm.state.value.activeAccount?.key?.serverId shouldBe serverC.serverId
        vm.state.value.screen shouldBe AppScreen.Home
        opens.values.toList() shouldBe listOf(serverC.baseUrl)
    }

    private fun view(accountId: String) = HumanLoginView(
        accountId = accountId,
        sessionId = "session-$accountId",
        accessToken = "access-$accountId",
        refreshToken = "refresh-$accountId",
        expiresAt = "2030-01-01T00:00:00Z",
    )

    private fun viewModel(
        auth: AuthGateway,
        opens: MutableMap<String, String>,
        active: AccountSummary? = null,
    ): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(serverA)
        registry.addServer(serverB)
        registry.addServer(serverC)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, baseUrl, _ ->
                opens[key.accountId] = baseUrl
                AuthIdleConnection(key)
            },
        )
        if (active != null) {
            registry.addAccount(active)
            sessions.activate(active.key)
        }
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
            auth = auth,
        )
    }

    /** Holds login calls (by index) until the test releases them. */
    private class ControllableAuth : AuthGateway {
        private val next = AtomicInteger()
        private val gates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val replies = ConcurrentHashMap<Int, ApiResult<HumanLoginView>>()
        private val returns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        var callCount: Int = 0
            private set

        fun hold(index: Int) {
            gates[index] = CompletableDeferred()
        }

        fun respond(index: Int, result: ApiResult<HumanLoginView>) {
            replies[index] = result
        }

        fun release(index: Int) {
            gates[index]?.complete(Unit)
        }

        fun returned(index: Int): CompletableDeferred<Unit> =
            returns.computeIfAbsent(index) { CompletableDeferred() }

        override suspend fun login(
            baseUrl: String,
            request: HumanLoginRequest,
        ): ApiResult<HumanLoginView> {
            val index = next.getAndIncrement()
            callCount = index + 1
            try {
                gates[index]?.await()
                return replies.getValue(index)
            } finally {
                returned(index).complete(Unit)
            }
        }

        override suspend fun register(
            baseUrl: String,
            request: HumanRegistrationRequest,
            idempotencyKey: String,
        ): ApiResult<AccountRegistrationView> =
            ApiResult.Failure(ApiFailure.Network("register unused in this test"))
    }
}

private class AuthIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
