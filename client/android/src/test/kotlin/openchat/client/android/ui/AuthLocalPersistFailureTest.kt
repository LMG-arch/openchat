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
import openchat.client.android.data.KeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.PersistenceException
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
 * D-A-410.
 *
 * The login / registration success path used to chain `registry.addAccount`,
 * `sessions.activate` and `sessions.saveSession` without a guard. The registry
 * write is best effort (D-A-350) and fail-closed on a corrupt index (D-A-409),
 * so `activate` could throw `IllegalArgumentException`; `saveSession` is strict
 * (D-A-347) and throws `PersistenceException` when the commit fails. Both
 * escaped the coroutine (no `CoroutineExceptionHandler`), crashed the Android
 * process and left the UI on `Loading`. The server-side account already exists,
 * so the app must stay on the auth page and ask the user to retry instead.
 */
class AuthLocalPersistFailureTest {
    private val server = ServerProfile("0190a000-0000-7000-8000-00000000000a", "服务器 A", "http://127.0.0.1:1")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `login keeps the auth page when the device session cannot be stored`(): Unit = runBlocking {
        val store = FailingKeyStore(InMemoryKeyValueStore()) { it.contains("session.device") }
        val opens = linkedMapOf<String, String>()
        val (vm, sessions) = viewModel(store, opens, auth = SuccessAuth())

        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Failure) delay(10) }

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.auth.shouldBeInstanceOf<UiState.Failure>().message shouldContain "本地会话"
        sessions.liveConnectionCount shouldBe 0
        opens.isEmpty() shouldBe true
    }

    @Test
    fun `registration keeps the auth page when the device session cannot be stored`(): Unit = runBlocking {
        val store = FailingKeyStore(InMemoryKeyValueStore()) { it.contains("session.device") }
        val opens = linkedMapOf<String, String>()
        val (vm, sessions) = viewModel(store, opens, auth = SuccessAuth())

        vm.selectServer(server)
        vm.register("Alice", "alice", "pw")
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Failure) delay(10) }

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.auth.shouldBeInstanceOf<UiState.Failure>().message shouldContain "本地会话"
        sessions.liveConnectionCount shouldBe 0
        opens.isEmpty() shouldBe true
        // The account was registered locally before the session write failed.
        vm.state.value.accounts.map { it.key.accountId } shouldBe listOf(ACCOUNT_ID)
    }

    @Test
    fun `login does not crash when the account index is unreadable`(): Unit = runBlocking {
        val store = InMemoryKeyValueStore()
        val opens = linkedMapOf<String, String>()
        val (vm, sessions) = viewModel(store, opens, auth = SuccessAuth(), corruptAccounts = true)

        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Failure) delay(10) }

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.auth.shouldBeInstanceOf<UiState.Failure>().message shouldContain "本地"
        sessions.liveConnectionCount shouldBe 0
        opens.isEmpty() shouldBe true
    }

    @Test
    fun `a normal login still reaches home`(): Unit = runBlocking {
        val store = InMemoryKeyValueStore()
        val opens = linkedMapOf<String, String>()
        val (vm, sessions) = viewModel(store, opens, auth = SuccessAuth())

        vm.selectServer(server)
        vm.login("alice", "pw")
        withTimeout(5_000) { while (vm.state.value.screen != AppScreen.Home) delay(10) }

        vm.state.value.activeAccount?.key?.accountId shouldBe ACCOUNT_ID
        sessions.liveConnectionCount shouldBe 1
        opens.values.toList() shouldBe listOf(server.baseUrl)
    }

    private fun viewModel(
        store: KeyValueStore,
        opens: MutableMap<String, String>,
        auth: AuthGateway,
        corruptAccounts: Boolean = false,
    ): Pair<AppViewModel, SessionController> {
        val registry = Registry(store)
        registry.addServer(server)
        if (corruptAccounts) {
            store.putString("openchat.registry.accounts", "{not-json")
        }
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, baseUrl, _ ->
                opens[key.accountId] = baseUrl
                AuthLocalPersistIdleConnection(key)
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

    private class SuccessAuth : AuthGateway {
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
                    expiresAt = "2030-01-01T00:00:00Z",
                ),
            ),
        )
    }

    private companion object {
        const val ACCOUNT_ID = "0190a000-0000-7000-8000-0000000000a1"
    }
}

/** Fails only the writes selected by [failOn]; everything else is delegated. */
private class FailingKeyStore(
    private val delegate: KeyValueStore,
    private val failOn: (String) -> Boolean,
) : KeyValueStore {
    override fun getString(key: String): String? = delegate.getString(key)

    override fun putString(key: String, value: String) {
        if (failOn(key)) throw PersistenceException("commit failed: $key")
        delegate.putString(key, value)
    }

    override fun remove(key: String) {
        if (failOn(key)) throw PersistenceException("commit failed: $key")
        delegate.remove(key)
    }

    override fun removeAll(prefix: String) {
        if (failOn(prefix)) throw PersistenceException("commit failed: $prefix")
        delegate.removeAll(prefix)
    }

    override fun keysWithPrefix(prefix: String): List<String> = delegate.keysWithPrefix(prefix)
}

private class AuthLocalPersistIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
