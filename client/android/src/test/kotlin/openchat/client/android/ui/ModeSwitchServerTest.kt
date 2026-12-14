package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.DraftStore
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.KeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.ModePreferences
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerCheckGateway
import openchat.client.android.data.SessionController
import openchat.client.android.mode.AppRunMode
import openchat.client.android.mode.LoopbackEndpoint
import openchat.client.android.mode.ModeInitStatus
import openchat.client.android.mode.ModeRuntime
import openchat.client.android.mode.ServerHostFacts
import openchat.contracts.model.FederationStatus
import openchat.contracts.model.MediaLimits
import openchat.contracts.model.RegistrationPolicy
import openchat.contracts.model.ServerMetadata
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * D-A-468: switching run modes is how the user revokes or narrows the phone server's
 * reach. Client-only must actually stop a server started by the previous mode, and a
 * switch between the two serving modes must rebind (server-only is LAN-wide, combined is
 * loopback-only). The service ignores a plain start while RUNNING, so the second case
 * must go through the atomic restart command.
 */
class ModeSwitchServerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `switching to client-only stops the server started by the previous mode`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        runtime.started shouldBe 1
        runtime.stopped shouldBe 0

        vm.selectMode(AppRunMode.CLIENT_ONLY)

        runtime.stopped shouldBe 1
        runtime.restarted shouldBe 0
        runtime.started shouldBe 1
        vm.state.value.runModePlan.mode shouldBe AppRunMode.CLIENT_ONLY
        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE
        vm.state.value.screen shouldBe AppScreen.ServerSelection
        vm.state.value.localServerRunning shouldBe false
    }

    @Test
    fun `a cold start seeds the saved serving mode without claiming it is running`(): Unit = runBlocking {
        val store = InMemoryKeyValueStore()
        val preferences = ModePreferences(store)
        preferences.choose(AppRunMode.SERVER_ONLY)
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime, preferences = preferences)

        // D-A-478: init restores the saved choice but starts nothing, so the management
        // page must not name a listening address for it.
        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY
        vm.state.value.localServerRunning shouldBe false
        runtime.started shouldBe 0
        ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
            .listeningAddress shouldBe ServerHostFacts.NOT_STARTED

        vm.selectMode(AppRunMode.SERVER_ONLY)

        vm.state.value.localServerRunning shouldBe true
        ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
            .listeningAddress shouldBe "0.0.0.0:${LoopbackEndpoint.DEFAULT_PORT}"
    }

    @Test
    fun `client-only on a fresh process does not touch the platform runtime`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.CLIENT_ONLY)

        runtime.started shouldBe 0
        runtime.restarted shouldBe 0
        runtime.stopped shouldBe 0
        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE
    }

    @Test
    fun `switching from server-only to combined rebinds to loopback`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.selectMode(AppRunMode.COMBINED)

        runtime.started shouldBe 1
        runtime.restarted shouldBe 1
        runtime.lastRestartHost shouldBe "127.0.0.1"
        runtime.lastRestartPort shouldBe 17650
        vm.state.value.runModePlan.bindHost shouldBe "127.0.0.1"
    }

    @Test
    fun `switching from combined to server-only rebinds to the wildcard`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.COMBINED)
        vm.selectMode(AppRunMode.SERVER_ONLY)

        runtime.started shouldBe 1
        runtime.restarted shouldBe 1
        runtime.lastRestartHost shouldBe "0.0.0.0"
        vm.state.value.runModePlan.bindHost shouldBe "0.0.0.0"
    }

    @Test
    fun `re-applying the same serving mode is an idempotent start, not a restart`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.selectMode(AppRunMode.SERVER_ONLY)

        runtime.started shouldBe 2
        runtime.restarted shouldBe 0
    }

    @Test
    fun `a failed stop is surfaced instead of pretending the device is client-only`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime(stopError = "后台服务拒绝停止")
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.selectMode(AppRunMode.CLIENT_ONLY)

        runtime.stopped shouldBe 1
        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        vm.state.value.modeMessage.shouldBeInstanceOf<UiState.Failure>()
            .message.contains("后台服务拒绝停止") shouldBe true
    }

    @Test
    fun `a failed stop keeps the serving plan so the next switch still rebinds`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime(stopError = "后台服务拒绝停止")
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.selectMode(AppRunMode.CLIENT_ONLY)

        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY

        vm.selectMode(AppRunMode.COMBINED)

        runtime.started shouldBe 1
        runtime.restarted shouldBe 1
        runtime.lastRestartHost shouldBe "127.0.0.1"
        vm.state.value.runModePlan.bindHost shouldBe "127.0.0.1"
    }

    @Test
    fun `a failed start keeps the previous plan so client-only is not blocked`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime(
            startError = "后台服务拒绝启动",
            stopError = "后台服务拒绝停止",
        )
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)

        runtime.started shouldBe 1
        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        vm.state.value.runModePlan.mode shouldBe AppRunMode.CLIENT_ONLY

        // Without the rollback this switch would see a serving plan and try to stop a
        // server that never started; that stop fails and strands the user in server mode.
        vm.selectMode(AppRunMode.CLIENT_ONLY)

        runtime.stopped shouldBe 0
        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE
        vm.state.value.runModePlan.mode shouldBe AppRunMode.CLIENT_ONLY
    }

    @Test
    fun `a missing runtime keeps the previous plan`(): Unit = runBlocking {
        val vm = viewModel(runtime = null)

        vm.selectMode(AppRunMode.SERVER_ONLY)

        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        vm.state.value.modeMessage.shouldBeInstanceOf<UiState.Failure>()
            .message.contains("没有可用的前台服务运行时") shouldBe true
        vm.state.value.runModePlan.mode shouldBe AppRunMode.CLIENT_ONLY
    }

    @Test
    fun `a failed stop keeps the origin screen so the failure is visible`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime(stopError = "后台服务拒绝停止")
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.go(AppScreen.ModeSelection)
        vm.selectMode(AppRunMode.CLIENT_ONLY)

        // The client-only target is the server-selection page, which renders no mode
        // banner. Staying there would hide the failure while the wildcard listener
        // keeps running; the origin page shows both the failed status and the message.
        vm.state.value.screen shouldBe AppScreen.ModeSelection
        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY
        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        vm.state.value.modeMessage.shouldBeInstanceOf<UiState.Failure>()
            .message.contains("后台服务拒绝停止") shouldBe true
    }

    @Test
    fun `a failed start keeps the origin screen so the failure is visible`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime(startError = "后台服务拒绝启动")
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)

        // A rolled-back plan must not leave the user on the server-host page, which
        // would render a listen address derived from the client-only plan.
        vm.state.value.screen shouldBe AppScreen.ModeSelection
        vm.state.value.runModePlan.mode shouldBe AppRunMode.CLIENT_ONLY
        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
    }

    @Test
    fun `a failed stop keeps the live combined server metadata`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime(stopError = "后台服务拒绝停止")
        val vm = viewModel(runtime, probes = ReadyProbes)

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(5_000) { while (vm.state.value.modeInit != ModeInitStatus.READY) delay(10) }
        val live = vm.state.value.modeMetadata
        live?.serverId shouldBe "srv-d-a-473"

        vm.selectMode(AppRunMode.CLIENT_ONLY)

        // The optimistic update clears the metadata; rolling the plan back without it
        // would make the management page deny the id of the server still running.
        vm.state.value.runModePlan.mode shouldBe AppRunMode.COMBINED
        vm.state.value.modeMetadata shouldBe live
        vm.state.value.screen shouldBe AppScreen.ServerHost
    }

    @Test
    fun `a failed stop restores the device preference to the serving mode`(): Unit = runBlocking {
        val store = InMemoryKeyValueStore()
        val preferences = ModePreferences(store)
        val runtime = RecordingModeRuntime(stopError = "后台服务拒绝停止")
        val vm = viewModel(runtime, preferences = preferences)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.selectMode(AppRunMode.CLIENT_ONLY)

        // The plan is rolled back because the wildcard server is still running. The
        // device-level choice must follow it; otherwise the next process seeds a
        // client-only plan (and claims nothing is listening) over that same server.
        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY
        preferences.mode.value shouldBe AppRunMode.SERVER_ONLY
        ModePreferences(store).mode.value shouldBe AppRunMode.SERVER_ONLY
    }

    @Test
    fun `stopping the server returns plan and device preference to client-only`(): Unit = runBlocking {
        val store = InMemoryKeyValueStore()
        val preferences = ModePreferences(store)
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime, preferences = preferences)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.stopLocalServer()

        // D-A-475: the stop succeeded, so nothing is listening. The confirmed plan must
        // not keep claiming a serving mode, and the next process must not seed one.
        runtime.stopped shouldBe 1
        vm.state.value.runModePlan.mode shouldBe AppRunMode.CLIENT_ONLY
        vm.state.value.runModePlan.startsLocalServer shouldBe false
        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE
        vm.state.value.modeMetadata shouldBe null
        preferences.mode.value shouldBe AppRunMode.CLIENT_ONLY
        ModePreferences(store).mode.value shouldBe AppRunMode.CLIENT_ONLY
    }

    @Test
    fun `an explicit stop leaves no listening address on the server page`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.stopLocalServer()

        // D-A-477: the page stays on ServerHost, so its address and reach rows must be
        // derived from the stopped plan. Naming 127.0.0.1:17650 here would claim a
        // listener that does not exist (AC-24).
        val facts = ServerHostFacts.of(vm.state.value.runModePlan)
        facts.listeningAddress shouldBe ServerHostFacts.NOT_LISTENING
        facts.reach shouldBe ServerHostFacts.NOT_REACHABLE
    }

    @Test
    fun `a failed stop keeps the serving plan and the device preference`(): Unit = runBlocking {
        val store = InMemoryKeyValueStore()
        val preferences = ModePreferences(store)
        val runtime = RecordingModeRuntime(stopError = "后台服务拒绝停止")
        val vm = viewModel(runtime, preferences = preferences)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.stopLocalServer()

        // The wildcard server may still be running; rolling the plan back here would
        // claim nothing is listening over a live listener (D-A-470 family).
        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY
        vm.state.value.runModePlan.startsLocalServer shouldBe true
        preferences.mode.value shouldBe AppRunMode.SERVER_ONLY
        ModePreferences(store).mode.value shouldBe AppRunMode.SERVER_ONLY
    }

    @Test
    fun `stopping a combined server keeps the client available`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.COMBINED)
        vm.stopLocalServer()

        runtime.stopped shouldBe 1
        vm.state.value.runModePlan.mode shouldBe AppRunMode.CLIENT_ONLY
        vm.state.value.runModePlan.clientEnabled shouldBe true
        vm.state.value.screen shouldBe AppScreen.ServerHost
    }

    @Test
    fun `a failed start leaves the device preference on the previous mode`(): Unit = runBlocking {
        val store = InMemoryKeyValueStore()
        val preferences = ModePreferences(store)
        val runtime = RecordingModeRuntime(startError = "后台服务拒绝启动")
        val vm = viewModel(runtime, preferences = preferences)

        vm.selectMode(AppRunMode.SERVER_ONLY)

        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        vm.state.value.runModePlan.mode shouldBe AppRunMode.CLIENT_ONLY
        preferences.mode.value shouldBe AppRunMode.CLIENT_ONLY
        ModePreferences(store).mode.value shouldBe AppRunMode.CLIENT_ONLY
    }

    @Test
    fun `a missing runtime does not persist a mode that never ran`(): Unit = runBlocking {
        val store = InMemoryKeyValueStore()
        val preferences = ModePreferences(store)
        val vm = viewModel(runtime = null, preferences = preferences)

        vm.selectMode(AppRunMode.SERVER_ONLY)

        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        // Simulate the next launch seeding the plan from the persisted preference.
        ModePreferences(store).mode.value shouldBe AppRunMode.CLIENT_ONLY
    }

    @Test
    fun `a failed loopback probe stops claiming a listening combined server`(): Unit = runBlocking {
        val runtime = RecordingModeRuntime()
        val vm = viewModel(runtime, probes = FailingProbes)

        vm.selectMode(AppRunMode.COMBINED)
        // The start command was accepted, so it may be treated as possibly listening
        // until the probe answers.
        vm.state.value.localServerRunning shouldBe true

        withTimeout(20_000) { while (vm.state.value.modeInit != ModeInitStatus.FAILED) delay(10) }

        // D-A-479: exhausting every loopback probe proves nothing answers on the
        // address, so the server page must stop naming it (AC-24, D-A-473/477/478).
        vm.state.value.localServerRunning shouldBe false
        ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
            .listeningAddress shouldBe ServerHostFacts.NOT_STARTED
    }

    @Test
    fun `a notification stop retracts the address the page was naming`(): Unit = runBlocking {
        val live = MutableStateFlow(false)
        val runtime = RecordingModeRuntime(live = live)
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY

        // The service bound the socket; this is the positive fact the page may render.
        live.value = true
        withTimeout(20_000) { while (!vm.state.value.localServerRunning) delay(10) }
        ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
            .listeningAddress shouldBe "0.0.0.0:${LoopbackEndpoint.DEFAULT_PORT}"

        // D-A-483: STOP from the ongoing notification reaches only the service. The view
        // model must follow the service's live fact instead of keeping the optimistic
        // "start was accepted" claim (AC-24, D-A-473/477/478/479).
        live.value = false
        withTimeout(20_000) { while (vm.state.value.localServerRunning) delay(10) }
        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY
        ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
            .listeningAddress shouldBe ServerHostFacts.NOT_STARTED
    }

    @Test
    fun `a service-side start failure reaches the server page`(): Unit = runBlocking {
        // D-A-494: SERVER_ONLY never probes the loopback endpoint, so before this signal
        // the page stayed on "初始化中" forever while only the notification named the
        // failure. The service publishes the reason; the view model must render it.
        val live = MutableStateFlow(false)
        val failures = MutableStateFlow<String?>(null)
        val runtime = RecordingModeRuntime(live = live, failures = failures)
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        failures.value = "端口已被占用"
        withTimeout(20_000) { while (vm.state.value.modeInit != ModeInitStatus.FAILED) delay(10) }

        vm.state.value.localServerRunning shouldBe false
        val message = vm.state.value.modeMessage
        message.shouldBeInstanceOf<UiState.Failure>()
        message.message.contains("端口已被占用") shouldBe true
        serverRunStatusFor(vm.state.value) shouldBe ModeInitStatus.FAILED.label
    }

    @Test
    fun `a start failure dispatched after switching to client-only is not shown`(): Unit = runBlocking {
        // D-A-498: the user can leave server mode while the service is still reporting
        // the failed attempt. The stop that the switch issues clears the service flow,
        // but a reason already dispatched can arrive afterwards. A client-only plan
        // promises that this device listens on nothing, so that stale reason must not
        // repaint the page as "启动失败".
        val live = MutableStateFlow(false)
        val failures = MutableStateFlow<String?>(null)
        val runtime = RecordingModeRuntime(live = live, failures = failures)
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.CLIENT_ONLY)
        vm.state.value.runModePlan.startsLocalServer shouldBe false
        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE

        failures.value = "端口已被占用"
        delay(200)

        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE
        vm.state.value.modeMessage shouldBe null
        vm.state.value.localServerRunning shouldBe false
        serverRunStatusFor(vm.state.value) shouldBe ModeInitStatus.IDLE.label
    }

    @Test
    fun `a retry that fails for the same reason still reaches the failure page`(): Unit = runBlocking {
        // D-A495: the retry enters STARTING, and the service clears the previous reason
        // before attempting again. Without that clear the identical reason is deduped by
        // the StateFlow and the page would stay on "初始化中" forever.
        val live = MutableStateFlow(false)
        val failures = MutableStateFlow<String?>(null)
        val runtime = RecordingModeRuntime(live = live, failures = failures)
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        failures.value = "端口已被占用"
        withTimeout(20_000) { while (vm.state.value.modeInit != ModeInitStatus.FAILED) delay(10) }

        vm.selectMode(AppRunMode.SERVER_ONLY)
        vm.state.value.modeInit shouldBe ModeInitStatus.STARTING
        // What the service now does on accepting a new attempt: clear at the start, then
        // fail for the same cause after the socket attempt. The collector must actually
        // observe the cleared value, otherwise the flow coalesces null + same reason and
        // dedupes the retry — the exact bug this test covers.
        failures.value = null
        delay(100)
        failures.value = "端口已被占用"
        withTimeout(20_000) { while (vm.state.value.modeInit != ModeInitStatus.FAILED) delay(10) }

        vm.state.value.localServerRunning shouldBe false
        val message = vm.state.value.modeMessage
        message.shouldBeInstanceOf<UiState.Failure>()
        message.message.contains("端口已被占用") shouldBe true
        serverRunStatusFor(vm.state.value) shouldBe ModeInitStatus.FAILED.label
    }

    @Test
    fun `a successful notification retry clears the stale start failure`(): Unit = runBlocking {
        // D-A-496: the ongoing notification's RESTART reaches only the service, so the
        // "starting" reset in selectMode never runs. The service then binds successfully
        // and markRunning publishes live=true plus a cleared failure reason. The page must
        // not keep pairing the derived "就绪" status with the superseded failure message.
        val live = MutableStateFlow(false)
        val failures = MutableStateFlow<String?>(null)
        val runtime = RecordingModeRuntime(live = live, failures = failures)
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        failures.value = "端口已被占用"
        withTimeout(20_000) { while (vm.state.value.modeInit != ModeInitStatus.FAILED) delay(10) }

        failures.value = null
        live.value = true
        withTimeout(20_000) { while (vm.state.value.modeInit == ModeInitStatus.FAILED) delay(10) }

        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE
        vm.state.value.modeMessage shouldBe null
        vm.state.value.localServerRunning shouldBe true
        serverRunStatusFor(vm.state.value) shouldBe ModeInitStatus.READY.label
        ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
            .listeningAddress shouldBe "0.0.0.0:${LoopbackEndpoint.DEFAULT_PORT}"
    }

    @Test
    fun `a service failure cannot paint the page after a concurrent switch to client-only`(): Unit = runBlocking {
        // D-A-506: the failure collector used to read the plan in one step and write the
        // page in later, separate steps on a background thread. A selectMode(CLIENT_ONLY)
        // landing in between left the client-only page showing "手机服务器启动失败". The
        // blocking store pauses the collector at its status write; with the old code that
        // pause is *after* the guard but *before* the page write.
        val live = MutableStateFlow(false)
        val failures = MutableStateFlow<String?>(null)
        val runtime = RecordingModeRuntime(live = live, failures = failures)
        val blocking = BlockingStatusStore()
        val vm = viewModel(runtime, store = blocking, preferences = ModePreferences(blocking))

        vm.selectMode(AppRunMode.SERVER_ONLY)
        failures.value = "端口已被占用"
        withTimeout(20_000) { while (!blocking.entered.await(10, TimeUnit.MILLISECONDS)) delay(10) }

        // The user leaves the serving mode while the reason is already being delivered.
        vm.selectMode(AppRunMode.CLIENT_ONLY)
        blocking.release.countDown()
        withTimeout(20_000) { while (!blocking.done.await(10, TimeUnit.MILLISECONDS)) delay(10) }
        // Let the collector's remaining (non-blocking) work settle.
        delay(100)

        vm.state.value.runModePlan.mode shouldBe AppRunMode.CLIENT_ONLY
        vm.state.value.modeInit shouldBe ModeInitStatus.IDLE
        vm.state.value.modeMessage shouldBe null
        vm.state.value.serviceFailureMessage shouldBe null
        serverRunStatusFor(vm.state.value) shouldBe ModeInitStatus.IDLE.label
    }

    @Test
    fun `a probe failure is not cleared by a later live bind`(): Unit = runBlocking {
        // NIT on D-A-496/506: a successful bind supersedes only the exact message the
        // service itself published. A probe failure ("回环探测失败") means the listener
        // does not answer, but the service's live fact says it is bound; clearing the
        // probe page there would pair "就绪" with a failure that was never retried.
        val live = MutableStateFlow(false)
        val runtime = RecordingModeRuntime(live = live)
        val vm = viewModel(runtime, probes = FailingProbes)

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(20_000) { while (vm.state.value.modeInit != ModeInitStatus.FAILED) delay(10) }

        live.value = true
        withTimeout(20_000) { while (!vm.state.value.localServerRunning) delay(10) }

        val message = vm.state.value.modeMessage
        message.shouldBeInstanceOf<UiState.Failure>()
        message.message.contains("回环探测失败") shouldBe true
        vm.state.value.serviceFailureMessage shouldBe null
    }

    @Test
    fun `a bind failure cannot leave an optimistic listening claim behind`(): Unit = runBlocking {
        // D-A-486: the service owns the live fact and stays `false` while a bind fails.
        // Its markStopped writes the same value `false` the StateFlow already held, so no
        // event would ever retract an optimistic `true` pre-claimed by the view model.
        val live = ObservedStateFlow(false)
        val runtime = RecordingModeRuntime(live = live)
        val vm = viewModel(runtime)
        // Let the view model actually subscribe before the start intent: after that the
        // service would only publish a *change*, and a bind failure publishes the `false`
        // it already holds. An unconditional optimistic `true` would therefore stick.
        withTimeout(5_000) { while (live.collectors.get() == 0) delay(10) }
        delay(50)

        vm.selectMode(AppRunMode.SERVER_ONLY)

        // The start intent was accepted (the plan is committed), but nothing has bound.
        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY
        runtime.started shouldBe 1
        vm.state.value.localServerRunning shouldBe false
        ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
            .listeningAddress shouldBe ServerHostFacts.NOT_STARTED
    }

    @Test
    fun `a failed probe cannot retract the service's live listening fact`(): Unit = runBlocking {
        // D-A-487: a probe failure proves the listener does not *answer* over HTTP, not
        // that it ceased to exist. The service owns the running fact; overwriting it with
        // `false` here could never be corrected, because a later markRunning publishes the
        // value StateFlow already holds (AC-24, D-A-479/483/486).
        val live = ObservedStateFlow(true)
        val runtime = RecordingModeRuntime(live = live)
        val vm = viewModel(runtime, probes = FailingProbes)
        withTimeout(5_000) { while (live.collectors.get() == 0) delay(10) }
        // Wait for the subscription's replay of the already-bound fact instead of sleeping
        // a fixed 50 ms: under the release gate's parallel load that sleep occasionally
        // elapsed before the collector was dispatched, failing this precondition (D-A-506).
        withTimeout(20_000) { while (!vm.state.value.localServerRunning) delay(10) }
        vm.state.value.localServerRunning shouldBe true

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(20_000) { while (vm.state.value.modeInit != ModeInitStatus.FAILED) delay(10) }

        // The failure is reported, but the listening fact stays the service's to decide.
        vm.state.value.localServerRunning shouldBe true
        ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
            .listeningAddress shouldBe "127.0.0.1:${LoopbackEndpoint.DEFAULT_PORT}"
    }

    @Test
    fun `a failed rebind keeps the previously confirmed listener address`(): Unit = runBlocking {
        val live = MutableStateFlow(true)
        val runtime = RecordingModeRuntime(restartError = "后台服务拒绝重启", live = live)
        val vm = viewModel(runtime)
        // The service has already bound the wildcard socket. Wait until the view model's
        // live subscription has applied that fact before any mode switch, so the later
        // assertion observes the service authority rather than collector scheduling.
        withTimeout(20_000) { while (!vm.state.value.localServerRunning) delay(10) }

        vm.selectMode(AppRunMode.SERVER_ONLY)

        // Switching serving modes goes through an atomic restart (D-A-468). It fails, so
        // the plan rolls back to the still-confirmed server-only listener (D-A-473/474).
        vm.selectMode(AppRunMode.COMBINED)

        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY
        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        runtime.lastRestartHost shouldBe LoopbackEndpoint.HOST
        // D-A-485: the failed switch must not adopt the target's loopback address while
        // the previous wildcard listener is still bound, and must not retract that
        // confirmed fact either (the service remains the live authority, D-A-483).
        vm.state.value.localServerRunning shouldBe true
        val facts = ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
        facts.listeningAddress shouldBe "0.0.0.0:${LoopbackEndpoint.DEFAULT_PORT}"
        facts.reach shouldBe "局域网可达（需同一网络）"
    }

    @Test
    fun `a failed rebind does not revive an address the service reported stopped`(): Unit = runBlocking {
        val live = MutableStateFlow(true)
        val runtime = RecordingModeRuntime(restartError = "后台服务拒绝重启", live = live)
        val vm = viewModel(runtime)

        vm.selectMode(AppRunMode.SERVER_ONLY)
        // The service then reports it is no longer bound (notification STOP / bind loss).
        live.value = false
        withTimeout(20_000) { while (vm.state.value.localServerRunning) delay(10) }

        vm.selectMode(AppRunMode.COMBINED)

        vm.state.value.runModePlan.mode shouldBe AppRunMode.SERVER_ONLY
        vm.state.value.modeInit shouldBe ModeInitStatus.FAILED
        // D-A-485: rolling the plan back does not manufacture a listening fact for a
        // service whose last live report was "stopped" (AC-24, D-A-479/483).
        vm.state.value.localServerRunning shouldBe false
        val facts = ServerHostFacts.of(vm.state.value.runModePlan, running = vm.state.value.localServerRunning)
        facts.listeningAddress shouldBe ServerHostFacts.NOT_STARTED
        facts.reach shouldBe ServerHostFacts.NOT_OPEN
    }

    private fun viewModel(
        runtime: ModeRuntime?,
        probes: ServerCheckGateway = HangingProbes,
        store: KeyValueStore = InMemoryKeyValueStore(),
        preferences: ModePreferences = ModePreferences(store),
    ): AppViewModel {
        val scoped = AccountScopedStore(store)
        val registry = Registry(InMemoryKeyValueStore())
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, _, _ -> ModeSwitchIdleConnection(key) },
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
            serverChecks = probes,
            modeRuntime = runtime,
            modePreferences = preferences,
        )
    }

    /**
     * D-A-486: a StateFlow only republishes on a *change*. A fake that lets the test wait
     * until the view model has subscribed reproduces the real ordering, where a bind
     * failure (`markStopped` writing the `false` it already held) emits nothing and so
     * cannot retract an optimistic claim made after subscribing.
     */
    /**
     * D-A-506: pauses the collector at its service-failure status write. In the old
     * check-then-act collector that pause sits after the plan guard but before the page
     * write, so the test can switch modes in exactly that window; the atomic collector
     * has already committed its state transition by then and therefore reacts correctly.
     */
    private class BlockingStatusStore : KeyValueStore {
        private val delegate = InMemoryKeyValueStore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)

        override fun getString(key: String): String? = delegate.getString(key)

        override fun putString(key: String, value: String) {
            if (key == "runtime.last_status" && value.startsWith("手机服务器启动失败")) {
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
                try {
                    delegate.putString(key, value)
                } finally {
                    done.countDown()
                }
            } else {
                delegate.putString(key, value)
            }
        }

        override fun remove(key: String) = delegate.remove(key)
        override fun removeAll(prefix: String) = delegate.removeAll(prefix)
        override fun keysWithPrefix(prefix: String): List<String> = delegate.keysWithPrefix(prefix)
    }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class ObservedStateFlow(initial: Boolean) : StateFlow<Boolean> {
        private val delegate = MutableStateFlow(initial)
        val collectors = java.util.concurrent.atomic.AtomicInteger()

        override val replayCache: List<Boolean> get() = delegate.replayCache
        override val value: Boolean get() = delegate.value

        override suspend fun collect(collector: FlowCollector<Boolean>): Nothing {
            collectors.incrementAndGet()
            return delegate.collect(collector)
        }
    }

    private class RecordingModeRuntime(
        private val startError: String? = null,
        private val restartError: String? = null,
        private val stopError: String? = null,
        private val live: StateFlow<Boolean>? = null,
        private val failures: StateFlow<String?>? = null,
    ) : ModeRuntime {
        override val localServerRunning: StateFlow<Boolean>? get() = live
        override val localServerFailure: StateFlow<String?>? get() = failures

        var started: Int = 0
            private set
        var restarted: Int = 0
            private set
        var stopped: Int = 0
            private set
        var lastRestartHost: String? = null
            private set
        var lastRestartPort: Int? = null
            private set

        override fun startLocalServer(bindHost: String, port: Int): String? {
            started++
            return startError
        }

        override fun restartLocalServer(bindHost: String, port: Int): String? {
            restarted++
            lastRestartHost = bindHost
            lastRestartPort = port
            return restartError
        }

        override fun stopLocalServer(): String? {
            stopped++
            return stopError
        }
    }

    /** Combined mode probes the loopback endpoint; keep it pending so no state races the assertions. */
    private object HangingProbes : ServerCheckGateway {
        override suspend fun checkServer(baseUrl: String): ApiResult<ServerMetadata> = awaitCancellation()
    }

    /** Every loopback probe fails, as when the embedded server never binds the port. */
    private object FailingProbes : ServerCheckGateway {
        override suspend fun checkServer(baseUrl: String): ApiResult<ServerMetadata> =
            ApiResult.Failure(ApiFailure.Network("连接被拒绝"))
    }

    /** Answers the loopback probe so a combined server can reach READY with metadata. */
    private object ReadyProbes : ServerCheckGateway {
        override suspend fun checkServer(baseUrl: String): ApiResult<ServerMetadata> =
            ApiResult.Success(
                ServerMetadata(
                    serverId = "srv-d-a-473",
                    displayName = "本机手机服务器",
                    baseUrl = baseUrl,
                    certFingerprint = "ff",
                    serverVersion = "1.0.0",
                    contractVersion = "1.0.0",
                    federation = FederationStatus(enabled = false, disabledNoticeEnabled = true),
                    registration = RegistrationPolicy(selfEnabled = true),
                    media = MediaLimits(
                        maxFileBytes = 1_048_576,
                        maxVoiceSeconds = 60,
                        storageBytesPerAccount = 1_048_576,
                    ),
                ),
            )
    }
}

private class ModeSwitchIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
