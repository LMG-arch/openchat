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
import openchat.client.android.data.DraftStore
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.ProfileGateway
import openchat.contracts.model.UpdateAccountProfileRequest
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.Source
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-365: the self-profile belongs to the account it was fetched for and to
 * the request that asked for it. A slow response from the previous account must
 * not overwrite the next account's profile (a cross-account leak of name/avatar/
 * signature), and an older refresh must not overwrite a newer one.
 */
class ProfileStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C1C1C1C1C1C1C1C1C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late profile from the previous account does not overwrite the new account`(): Unit = runBlocking {
        val profiles = ControllableProfileFeed()
        profiles.hold(0)
        profiles.respond(0, ApiResult.Success(profile(alice.key.accountId, "Alice-A")))
        profiles.respond(1, ApiResult.Success(profile(bob.key.accountId, "Bob-B")))
        val vm = viewModel(profiles)
        withTimeout(5_000) { while (profiles.callCount < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) {
            while ((vm.state.value.profile as? UiState.Content)?.value?.displayName != "Bob-B") delay(10)
        }

        profiles.release(0)
        withTimeout(5_000) { profiles.returned(0).await() }
        delay(200)

        // Alice's profile must not appear in Bob's session.
        val profile = vm.state.value.profile.shouldBeInstanceOf<UiState.Content<AccountProfileView>>()
        profile.value.displayName shouldBe "Bob-B"
        profile.value.accountId shouldBe bob.key.accountId
    }

    @Test
    fun `a late profile failure from the previous account does not fail the new account`(): Unit = runBlocking {
        val profiles = ControllableProfileFeed()
        profiles.hold(0)
        profiles.respond(0, ApiResult.Failure(ApiFailure.Server(500, "OCH-9001", "internal")))
        profiles.respond(1, ApiResult.Success(profile(bob.key.accountId, "Bob-B")))
        val vm = viewModel(profiles)
        withTimeout(5_000) { while (profiles.callCount < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) {
            while ((vm.state.value.profile as? UiState.Content)?.value?.displayName != "Bob-B") delay(10)
        }

        profiles.release(0)
        withTimeout(5_000) { profiles.returned(0).await() }
        delay(200)

        // Alice's failure must not be rendered in Bob's session.
        val profile = vm.state.value.profile.shouldBeInstanceOf<UiState.Content<AccountProfileView>>()
        profile.value.displayName shouldBe "Bob-B"
    }

    @Test
    fun `an older profile refresh does not overwrite the newest profile`(): Unit = runBlocking {
        val profiles = ControllableProfileFeed()
        profiles.respond(0, ApiResult.Success(profile(alice.key.accountId, "Alice-seed")))
        profiles.respond(1, ApiResult.Success(profile(alice.key.accountId, "Alice-old")))
        profiles.respond(2, ApiResult.Success(profile(alice.key.accountId, "Alice-new")))
        profiles.hold(1)
        val vm = viewModel(profiles)
        withTimeout(5_000) {
            while ((vm.state.value.profile as? UiState.Content)?.value?.displayName != "Alice-seed") delay(10)
        }

        vm.loadProfile()
        withTimeout(5_000) { while (profiles.callCount < 2) delay(10) }
        vm.loadProfile()
        withTimeout(5_000) {
            while ((vm.state.value.profile as? UiState.Content)?.value?.displayName != "Alice-new") delay(10)
        }

        profiles.release(1)
        withTimeout(5_000) { profiles.returned(1).await() }
        delay(200)

        val profile = vm.state.value.profile.shouldBeInstanceOf<UiState.Content<AccountProfileView>>()
        profile.value.displayName shouldBe "Alice-new"
    }

    @Test
    fun `normal profile responses still apply, including a failure`(): Unit = runBlocking {
        val profiles = ControllableProfileFeed()
        profiles.respond(0, ApiResult.Success(profile(alice.key.accountId, "Alice-v1")))
        profiles.respond(1, ApiResult.Success(profile(alice.key.accountId, "Alice-v2")))
        profiles.respond(2, ApiResult.Failure(ApiFailure.Server(500, "OCH-9001", "internal")))
        val vm = viewModel(profiles)
        withTimeout(5_000) {
            while ((vm.state.value.profile as? UiState.Content)?.value?.displayName != "Alice-v1") delay(10)
        }

        vm.loadProfile()
        withTimeout(5_000) {
            while ((vm.state.value.profile as? UiState.Content)?.value?.displayName != "Alice-v2") delay(10)
        }

        vm.loadProfile()
        withTimeout(5_000) { while (vm.state.value.profile !is UiState.Failure) delay(10) }
    }

    private fun profile(accountId: String, displayName: String) = AccountProfileView(
        accountId = accountId,
        displayName = displayName,
        profileVersion = 1L,
        source = Source.APP,
        createdAt = "2026-11-28T00:00:00.000Z",
        updatedAt = "2026-11-28T00:00:00.000Z",
        rowVersion = 1L,
    )

    private fun viewModel(profiles: ProfileGateway): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> ProfileIdleConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))
        sessions.activate(bob.key)
        sessions.saveSession(StoredDeviceSession("s-bob", "bob-token", "r", "2027-01-01T00:00:00Z"))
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
            profileFeed = profiles,
        )
        vm.switchAccount(alice)
        return vm
    }

    /** Holds selected calls (by call index) until the test releases them. */
    private class ControllableProfileFeed : ProfileGateway {
        private val next = AtomicInteger()
        private val gates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val replies = ConcurrentHashMap<Int, ApiResult<AccountProfileView>>()
        private val returns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        var callCount: Int = 0
            private set

        fun hold(index: Int) {
            gates[index] = CompletableDeferred()
        }

        fun respond(index: Int, result: ApiResult<AccountProfileView>) {
            replies[index] = result
        }

        fun release(index: Int) {
            gates[index]?.complete(Unit)
        }

        fun returned(index: Int): CompletableDeferred<Unit> =
            returns.computeIfAbsent(index) { CompletableDeferred() }

        override suspend fun updateProfile(
            baseUrl: String,
            token: String,
            request: UpdateAccountProfileRequest,
            idempotencyKey: String,
        ): ApiResult<AccountProfileView> =
            ApiResult.Failure(ApiFailure.Server(500, "OCH-9001", "unexpected profile write"))

        override suspend fun profile(
            baseUrl: String,
            token: String,
        ): ApiResult<AccountProfileView> {
            val index = next.getAndIncrement()
            callCount = index + 1
            try {
                gates[index]?.await()
                return replies.getValue(index)
            } finally {
                returned(index).complete(Unit)
            }
        }
    }
}

private class ProfileIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
