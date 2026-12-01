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
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.DraftStore
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerCheckGateway
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.mode.AppRunMode
import openchat.client.android.mode.ModeInitStatus
import openchat.client.android.mode.ModeRuntime
import openchat.contracts.model.FederationStatus
import openchat.contracts.model.MediaLimits
import openchat.contracts.model.RegistrationPolicy
import openchat.contracts.model.ServerMetadata
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-377: the combined-mode loopback probe is an asynchronous read of a
 * server the user can stop or replace at any moment. A late success must not
 * re-select a stopped loopback server or report READY, and a late failure
 * must not overwrite the newer mode's state.
 */
class ModeProbeStaleResponseTest {
    private val loopbackId = "0190a000-0000-7000-8000-0000000000c1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late probe success does not revive a stopped phone server`(): Unit = runBlocking {
        val probes = ControllableProbes()
        probes.hold(0)
        probes.respond(0, ApiResult.Success(metadata(loopbackId)))
        val runtime = FakeModeRuntime()
        val vm = viewModel(probes, runtime)

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(5_000) { while (probes.callCount < 1) delay(10) }

        vm.stopLocalServer()
        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE

        probes.release(0)
        withTimeout(5_000) { probes.returned(0).await() }
        delay(200)

        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE
        vm.state.value.modeMetadata shouldBe null
        vm.state.value.selectedServer shouldBe null
        val servers = when (val listed = vm.state.value.servers) {
            is UiState.Content -> listed.value
            else -> emptyList()
        }
        servers.map { it.serverId } shouldBe emptyList()
    }

    @Test
    fun `a late probe success cannot overwrite a newer run mode`(): Unit = runBlocking {
        val probes = ControllableProbes()
        probes.hold(0)
        probes.respond(0, ApiResult.Success(metadata(loopbackId)))
        val runtime = FakeModeRuntime()
        val vm = viewModel(probes, runtime)

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(5_000) { while (probes.callCount < 1) delay(10) }

        vm.selectMode(AppRunMode.SERVER_ONLY)
        probes.release(0)
        withTimeout(5_000) { probes.returned(0).await() }
        delay(200)

        vm.state.value.modeInit shouldBe ModeInitStatus.STARTING
        vm.state.value.modeMetadata shouldBe null
        vm.state.value.selectedServer shouldBe null
        vm.state.value.servers shouldBe UiState.Empty
        runtime.started shouldBe 2
    }

    @Test
    fun `a late probe failure does not turn the newer mode into a failure`(): Unit = runBlocking {
        val probes = ControllableProbes()
        probes.hold(0)
        probes.respondAll(ApiResult.Failure(ApiFailure.Network("stale probe")))
        val runtime = FakeModeRuntime()
        val vm = viewModel(probes, runtime)

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(5_000) { while (probes.callCount < 1) delay(10) }

        vm.selectMode(AppRunMode.CLIENT_ONLY)
        probes.release(0)
        withTimeout(5_000) { probes.returned(0).await() }
        // The probe retries before reporting failure; wait past all attempts so
        // a missing stale guard would have written FAILED by now.
        delay(4_000)

        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE
        vm.state.value.modeMessage shouldBe null
        (vm.state.value.lastModeStatus ?: "").contains("回环探测失败") shouldBe false
    }

    @Test
    fun `a late probe success cannot overwrite an explicit server picked during the probe`(): Unit = runBlocking {
        val probes = ControllableProbes()
        probes.hold(0)
        probes.respond(0, ApiResult.Success(metadata(loopbackId)))
        val runtime = FakeModeRuntime()
        val registry = Registry(InMemoryKeyValueStore())
        val chosen = ServerProfile(
            serverId = "0190a000-0000-7000-8000-0000000000c2",
            displayName = "服务器 B",
            baseUrl = "https://b.example",
        )
        registry.addServer(chosen)
        val vm = viewModel(probes, runtime, registry)

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(5_000) { while (probes.callCount < 1) delay(10) }

        vm.selectServer(chosen)
        probes.release(0)
        withTimeout(5_000) { probes.returned(0).await() }
        delay(200)

        vm.state.value.selectedServer?.serverId shouldBe chosen.serverId
        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.modeInit shouldBe ModeInitStatus.STARTING
        val servers = (vm.state.value.servers as? UiState.Content)?.value.orEmpty()
        servers.map { it.serverId } shouldBe listOf(chosen.serverId)
    }

    @Test
    fun `a late probe success after sign out does not re-select the loopback`(): Unit = runBlocking {
        val probes = ControllableProbes()
        probes.hold(0)
        probes.respond(0, ApiResult.Success(metadata(loopbackId)))
        val runtime = FakeModeRuntime()
        val vm = viewModel(probes, runtime)

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(5_000) { while (probes.callCount < 1) delay(10) }

        vm.signOut()
        probes.release(0)
        withTimeout(5_000) { probes.returned(0).await() }
        delay(200)

        vm.state.value.selectedServer shouldBe null
        vm.state.value.modeInit shouldBe ModeInitStatus.STARTING
        val servers = (vm.state.value.servers as? UiState.Content)?.value.orEmpty()
        servers.map { it.serverId } shouldBe emptyList()
    }

    @Test
    fun `a late probe success cannot overwrite a server added during the probe`(): Unit = runBlocking {
        val probes = ControllableProbes()
        probes.hold(0)
        probes.respond(0, ApiResult.Success(metadata(loopbackId)))
        val addedId = "0190a000-0000-7000-8000-0000000000c3"
        probes.respond(1, ApiResult.Success(metadata(addedId)))
        val runtime = FakeModeRuntime()
        val vm = viewModel(probes, runtime)

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(5_000) { while (probes.callCount < 1) delay(10) }

        vm.addServer("https://c.example", "服务器 C")
        withTimeout(5_000) { while (vm.state.value.selectedServer?.serverId != addedId) delay(10) }

        probes.release(0)
        withTimeout(5_000) { probes.returned(0).await() }
        delay(200)

        // D-A-379: the newly added server is the newer, explicit selection.
        vm.state.value.selectedServer?.serverId shouldBe addedId
        vm.state.value.screen shouldBe AppScreen.Auth
        vm.state.value.modeInit shouldBe ModeInitStatus.STARTING
        val servers = (vm.state.value.servers as? UiState.Content)?.value.orEmpty()
        servers.map { it.serverId } shouldBe listOf(addedId)
    }

    @Test
    fun `the newest combined probe still reports ready`(): Unit = runBlocking {
        val probes = ControllableProbes()
        probes.respond(0, ApiResult.Success(metadata(loopbackId)))
        val runtime = FakeModeRuntime()
        val vm = viewModel(probes, runtime)

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(5_000) { while (vm.state.value.modeInit != ModeInitStatus.READY) delay(10) }

        vm.state.value.modeMetadata?.serverId shouldBe loopbackId
        vm.state.value.selectedServer?.serverId shouldBe loopbackId
        vm.state.value.servers.shouldBeInstanceOf<UiState.Content<List<ServerProfile>>>()
            .value.map { it.serverId } shouldBe listOf(loopbackId)
        runtime.started shouldBe 1
    }

    private fun metadata(serverId: String) = ServerMetadata(
        serverId = serverId,
        displayName = "本机手机服务器",
        baseUrl = "http://127.0.0.1:17650",
        certFingerprint = "ff",
        serverVersion = "1.0.0",
        contractVersion = "1.0.0",
        federation = FederationStatus(enabled = false, disabledNoticeEnabled = true),
        registration = RegistrationPolicy(selfEnabled = true),
        media = MediaLimits(maxFileBytes = 1_048_576, maxVoiceSeconds = 60, storageBytesPerAccount = 1_048_576),
    )

    private fun viewModel(
        probes: ServerCheckGateway,
        runtime: ModeRuntime,
        registry: Registry = Registry(InMemoryKeyValueStore()),
    ): AppViewModel {
        val store = InMemoryKeyValueStore()
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> ModeIdleConnection(key) })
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
            serverChecks = probes,
            modeRuntime = runtime,
        )
    }

    private class FakeModeRuntime : ModeRuntime {
        var started: Int = 0
            private set
        var stopped: Int = 0
            private set

        override fun startLocalServer(bindHost: String, port: Int): String? {
            started++
            return null
        }

        override fun restartLocalServer(bindHost: String, port: Int): String? {
            started++
            return null
        }

        override fun stopLocalServer(): String? {
            stopped++
            return null
        }
    }

    /** Holds selected probes (by call index) until the test releases them. */
    private class ControllableProbes : ServerCheckGateway {
        private val next = AtomicInteger()
        private val gates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val replies = ConcurrentHashMap<Int, ApiResult<ServerMetadata>>()
        private val returns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        private var fallback: ApiResult<ServerMetadata>? = null

        @Volatile
        var callCount: Int = 0
            private set

        fun hold(index: Int) {
            gates[index] = CompletableDeferred()
        }

        fun respond(index: Int, result: ApiResult<ServerMetadata>) {
            replies[index] = result
        }

        fun respondAll(result: ApiResult<ServerMetadata>) {
            fallback = result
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
                return replies[index] ?: fallback ?: error("no reply for probe $index")
            } finally {
                returned(index).complete(Unit)
            }
        }
    }
}

private class ModeIdleConnection(override val key: openchat.client.android.data.ServerAccountKey) :
    openchat.client.android.data.LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
