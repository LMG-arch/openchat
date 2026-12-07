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
import openchat.client.android.data.ServerCheckGateway
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.FederationStatus
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.MediaLimits
import openchat.contracts.model.RegistrationPolicy
import openchat.contracts.model.ServerMetadata
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-374: server records are user-visible identity. Removing the row that
 * carries the active account must end that session, a removed selection must
 * not stay usable, and a superseded add-server probe must not drag the auth
 * page back from the newer submission.
 */
class ServerRecordGuardTest {
    private val serverA = ServerProfile("0190a000-0000-7000-8000-00000000000a", "服务器 A", "http://127.0.0.1:1")
    private val serverB = ServerProfile("0190a000-0000-7000-8000-00000000000b", "服务器 B", "http://127.0.0.1:2")
    private val alice = AccountSummary(ServerAccountKey(serverA.serverId, "0190a000-0000-7000-8000-0000000000a1"), "Alice", "alice")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `removing the selected non-active server clears the selection only`(): Unit = runBlocking {
        val vm = viewModel()
        vm.selectServer(serverB)
        vm.state.value.selectedServer shouldBe serverB

        vm.removeServer(serverB)

        vm.state.value.selectedServer shouldBe null
        vm.state.value.screen shouldBe AppScreen.ServerSelection
        vm.state.value.activeAccount?.key shouldBe alice.key
        vm.state.value.servers.shouldBeInstanceOf<UiState.Content<List<ServerProfile>>>()
            .value.map { it.serverId } shouldBe listOf(serverA.serverId)
    }

    @Test
    fun `removing the server of the active account ends that session`(): Unit = runBlocking {
        val vm = viewModel()
        vm.state.value.activeAccount?.key shouldBe alice.key

        vm.removeServer(serverA)

        vm.state.value.activeAccount shouldBe null
        vm.state.value.screen shouldBe AppScreen.ServerSelection
        vm.state.value.selectedServer shouldBe null
        vm.state.value.profile shouldBe null
        vm.state.value.servers.shouldBeInstanceOf<UiState.Content<List<ServerProfile>>>()
            .value.map { it.serverId } shouldBe listOf(serverB.serverId)
    }

    @Test
    fun `a superseded add-server probe never steals the newest selection`(): Unit = runBlocking {
        val checks = ControllableServerChecks()
        checks.hold(0)
        checks.respond(0, ApiResult.Success(metadata(serverA.serverId, serverA.displayName, serverA.baseUrl)))
        checks.respond(1, ApiResult.Success(metadata(serverB.serverId, serverB.displayName, serverB.baseUrl)))
        val vm = viewModel(checks)
        vm.addServer(serverA.baseUrl, serverA.displayName)
        withTimeout(5_000) { while (checks.callCount < 1) delay(10) }

        vm.addServer(serverB.baseUrl, serverB.displayName)
        withTimeout(5_000) { while (checks.callCount < 2) delay(10) }
        withTimeout(5_000) { while (vm.state.value.selectedServer?.serverId != serverB.serverId) delay(10) }

        checks.release(0)
        withTimeout(5_000) { checks.returned(0).await() }
        delay(200)

        // The stale probe may register its server, but the newest submission
        // keeps the selection and the auth page.
        vm.state.value.selectedServer?.serverId shouldBe serverB.serverId
        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.servers.shouldBeInstanceOf<UiState.Content<List<ServerProfile>>>()
            .value.map { it.serverId }.toSet() shouldBe setOf(serverA.serverId, serverB.serverId)
    }

    @Test
    fun `an explicit select during a pending add probe keeps the chosen server`(): Unit = runBlocking {
        val checks = ControllableServerChecks()
        checks.hold(0)
        checks.respond(0, ApiResult.Success(metadata(serverA.serverId, serverA.displayName, serverA.baseUrl)))
        val vm = viewModel(checks)

        vm.addServer(serverA.baseUrl, serverA.displayName)
        withTimeout(5_000) { while (checks.callCount < 1) delay(10) }

        // The user explicitly picks B while the add-probe for A is pending.
        vm.selectServer(serverB)
        vm.state.value.selectedServer shouldBe serverB
        vm.state.value.screen shouldBe AppScreen.Auth

        checks.release(0)
        withTimeout(5_000) { checks.returned(0).await() }
        delay(200)

        // The late probe must not rewrite the explicit pick nor the auth page.
        vm.state.value.selectedServer?.serverId shouldBe serverB.serverId
        vm.state.value.screen shouldBe AppScreen.Auth
    }

    @Test
    fun `a pending add probe does not re-select a server after sign out`(): Unit = runBlocking {
        val checks = ControllableServerChecks()
        checks.hold(0)
        checks.respond(0, ApiResult.Success(metadata(serverB.serverId, serverB.displayName, serverB.baseUrl)))
        val vm = viewModel(checks)

        vm.addServer(serverB.baseUrl, serverB.displayName)
        withTimeout(5_000) { while (checks.callCount < 1) delay(10) }

        vm.signOut()
        checks.release(0)
        withTimeout(5_000) { checks.returned(0).await() }
        delay(200)

        // Reset transient state invalidates the probe: a late success must not
        // hand the signed-out user a selected server again.
        vm.state.value.selectedServer shouldBe null
        vm.state.value.activeAccount shouldBe null
    }

    @Test
    fun `a normal add still selects the server and opens auth`(): Unit = runBlocking {
        val checks = ControllableServerChecks()
        checks.respond(0, ApiResult.Success(metadata(serverB.serverId, serverB.displayName, serverB.baseUrl)))
        val vm = viewModel(checks)

        vm.addServer(serverB.baseUrl, serverB.displayName)
        withTimeout(5_000) { while (vm.state.value.selectedServer?.serverId != serverB.serverId) delay(10) }

        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.serverAction.shouldBeInstanceOf<UiState.Content<Unit>>()
    }

    @Test
    fun `adding a server through a public tunnel keeps the probed baseUrl instead of server loopback metadata`(): Unit = runBlocking {
        val tunnelServerId = "0190a000-0000-7000-8000-0000000000c1"
        val checks = ControllableServerChecks()
        checks.respond(0, ApiResult.Success(metadata(tunnelServerId, "星语公网服", "http://127.0.0.1:18080")))
        val authGateway = RecordingAuthGateway()
        val vm = viewModel(checks = checks, auth = authGateway)

        vm.addServer("https://demo.app.lhr.life/console/app/", "")
        withTimeout(5_000) { while (vm.state.value.selectedServer?.serverId != tunnelServerId) delay(10) }

        vm.state.value.selectedServer?.baseUrl shouldBe "https://demo.app.lhr.life"
        val storedServers = vm.state.value.servers.shouldBeInstanceOf<UiState.Content<List<ServerProfile>>>().value
        storedServers.first { it.serverId == tunnelServerId }.baseUrl shouldBe "https://demo.app.lhr.life"

        vm.login("alice", "pw")
        withTimeout(5_000) { while (authGateway.lastLoginBaseUrl == null) delay(10) }
        authGateway.lastLoginBaseUrl shouldBe "https://demo.app.lhr.life"
    }

    @Test
    fun `re-adding same serverId with a rotated tunnel url updates stored baseUrl`(): Unit = runBlocking {
        val tunnelServerId = "0190a000-0000-7000-8000-0000000000c2"
        val checks = ControllableServerChecks()
        checks.respond(0, ApiResult.Success(metadata(tunnelServerId, "星语公网服", "http://127.0.0.1:18080")))
        checks.respond(1, ApiResult.Success(metadata(tunnelServerId, "星语公网服", "http://127.0.0.1:18080")))
        val vm = viewModel(checks = checks)

        vm.addServer("https://first.app.lhr.life/", "")
        withTimeout(5_000) { while (vm.state.value.selectedServer?.serverId != tunnelServerId) delay(10) }
        vm.state.value.selectedServer?.baseUrl shouldBe "https://first.app.lhr.life"

        vm.addServer("https://rotated.app.lhr.life/", "")
        withTimeout(5_000) { while (checks.callCount < 2) delay(10) }
        withTimeout(5_000) { checks.returned(1).await() }
        delay(50)

        vm.state.value.selectedServer?.baseUrl shouldBe "https://rotated.app.lhr.life"
        val storedServers = vm.state.value.servers.shouldBeInstanceOf<UiState.Content<List<ServerProfile>>>().value
        storedServers.first { it.serverId == tunnelServerId }.baseUrl shouldBe "https://rotated.app.lhr.life"
    }

    private fun metadata(serverId: String, displayName: String, baseUrl: String) = ServerMetadata(
        serverId = serverId,
        displayName = displayName,
        baseUrl = baseUrl,
        certFingerprint = "ff",
        serverVersion = "1.0.0",
        contractVersion = "1.0.0",
        federation = FederationStatus(enabled = false, disabledNoticeEnabled = true),
        registration = RegistrationPolicy(selfEnabled = true),
        media = MediaLimits(maxFileBytes = 1_048_576, maxVoiceSeconds = 60, storageBytesPerAccount = 1_048_576),
    )

    private fun viewModel(
        checks: ServerCheckGateway = ControllableServerChecks(),
        auth: AuthGateway = RecordingAuthGateway(),
    ): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(serverA)
        registry.addServer(serverB)
        registry.addAccount(alice)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> ServerIdleConnection(key) })
        sessions.activate(alice.key)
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
            serverChecks = checks,
            auth = auth,
        )
    }

    private class RecordingAuthGateway : AuthGateway {
        @Volatile
        var lastLoginBaseUrl: String? = null
            private set

        override suspend fun login(baseUrl: String, request: HumanLoginRequest): ApiResult<HumanLoginView> {
            lastLoginBaseUrl = baseUrl
            return ApiResult.Failure(ApiFailure.Network("recorded"))
        }

        override suspend fun register(
            baseUrl: String,
            request: HumanRegistrationRequest,
            idempotencyKey: String,
        ): ApiResult<AccountRegistrationView> =
            ApiResult.Failure(ApiFailure.Network("register unused in this test"))
    }

    /** Holds selected probes (by call index) until the test releases them. */
    private class ControllableServerChecks : ServerCheckGateway {
        private val next = AtomicInteger()
        private val gates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val replies = ConcurrentHashMap<Int, ApiResult<ServerMetadata>>()
        private val returns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        var callCount: Int = 0
            private set

        fun hold(index: Int) {
            gates[index] = CompletableDeferred()
        }

        fun respond(index: Int, result: ApiResult<ServerMetadata>) {
            replies[index] = result
        }

        fun release(index: Int) {
            gates[index]?.complete(Unit)
        }

        fun returned(index: Int): CompletableDeferred<Unit> =
            returns.computeIfAbsent(index) { CompletableDeferred() }

        override suspend fun checkServer(baseUrl: String): ApiResult<ServerMetadata> {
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

private class ServerIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
