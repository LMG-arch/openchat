package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import openchat.client.android.core.ApiResult
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.DraftStore
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.ModePreferences
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerCheckGateway
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.client.android.mode.AppRunMode
import openchat.client.android.mode.LoopbackEndpoint
import openchat.client.android.mode.ModeRuntime
import openchat.contracts.model.FederationStatus
import openchat.contracts.model.MediaLimits
import openchat.contracts.model.RegistrationPolicy
import openchat.contracts.model.ServerMetadata
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * 安卓端运行模式 / 服务器 / 客户端往返切换测试（D-A-557）：
 * 验证 AppViewModel 导航状态不丢失会话，并锁定 OpenchatRoot 四个关键页面的切换按钮接线。
 */
class ServerAndModeNavigationTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `在服务器列表页按返回键应回到运行模式选择页`(): Unit = runBlocking {
        val vm = buildViewModel()
        vm.go(AppScreen.ServerSelection)
        vm.state.value.screen shouldBe AppScreen.ServerSelection

        val target = vm.back()

        target shouldBe AppScreen.ModeSelection
        vm.state.value.screen shouldBe AppScreen.ModeSelection
    }

    @Test
    fun `组合模式下在首页、手机服务器管理、服务器切换和账号切换间往返不丢失会话与运行状态`(): Unit = runBlocking {
        val live = MutableStateFlow(true)
        val runtime = FakeModeRuntime(live)
        val store = InMemoryKeyValueStore()
        val scoped = AccountScopedStore(store)
        val registry = Registry(store)
        val server = ServerProfile(
            serverId = "01950000-0000-7000-8000-000000000888",
            displayName = "本机手机服务器",
            baseUrl = LoopbackEndpoint().baseUrl,
        )
        registry.addServer(server)
        val account = AccountSummary(
            key = ServerAccountKey(server.serverId, "01950000-0000-7000-8000-000000000999"),
            displayName = "星语测试用户",
            username = "tester",
        )
        registry.addAccount(account)

        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, _, _ -> IdleNavConnection(key) },
        )
        sessions.activate(account.key)
        sessions.saveSession(
            StoredDeviceSession(
                sessionId = "sess-1",
                accessToken = "tok-1",
                refreshToken = "ref-1",
                expiresAt = "2099-01-01T00:00:00Z",
            ),
        )
        sessions.switchTo(account.key, server.baseUrl)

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
            serverChecks = StaticReadyProbes,
            modeRuntime = runtime,
            modePreferences = ModePreferences(store),
        )

        vm.selectMode(AppRunMode.COMBINED)
        withTimeout(5_000) { while (!vm.state.value.localServerRunning) delay(10) }

        vm.selectServer(server)
        vm.go(AppScreen.Home)
        vm.state.value.screen shouldBe AppScreen.Home

        // 首页 -> 手机服务器管理 -> 首页
        vm.go(AppScreen.ServerHost)
        vm.state.value.screen shouldBe AppScreen.ServerHost
        vm.go(AppScreen.Home)
        vm.state.value.screen shouldBe AppScreen.Home

        // 首页 -> 切换服务器/账号 -> 服务器列表 -> 运行模式 -> 首页
        vm.go(AppScreen.AccountSwitch)
        vm.state.value.screen shouldBe AppScreen.AccountSwitch
        vm.go(AppScreen.ServerSelection)
        vm.state.value.screen shouldBe AppScreen.ServerSelection
        vm.go(AppScreen.ModeSelection)
        vm.state.value.screen shouldBe AppScreen.ModeSelection
        vm.go(AppScreen.Home)

        vm.state.value.screen shouldBe AppScreen.Home
        vm.state.value.activeAccount?.key shouldBe account.key
        vm.state.value.selectedServer?.serverId shouldBe server.serverId
        vm.state.value.localServerRunning shouldBe true
        vm.state.value.runModePlan.mode shouldBe AppRunMode.COMBINED
    }

    @Test
    fun `OpenchatRoot 四个关键页面已接线全部模式与服务器切换入口且不阻断 ServerSelection 返回键`() {
        val src = openchatRootSource()

        // 1. BackHandler 放开 ServerSelection 返回 ModeSelection
        val backHandlerBlock = src.substringAfter("BackHandler(").substringBefore(") { vm.back() }")
        backHandlerBlock.contains("AppScreen.ServerSelection") shouldBe false

        // 2. ServerSelectionScreen 支持切模式、管理手机服、填入回环地址
        val serverSelBlock = extractComposable(src, "private fun ServerSelectionScreen")
        serverSelBlock shouldContain "AppScreen.ModeSelection"
        serverSelBlock shouldContain "AppScreen.ServerHost"
        serverSelBlock shouldContain "LoopbackEndpoint"

        // 3. HomeScreen 支持切服务器、切运行模式与管理手机服
        val homeBlock = extractComposable(src, "private fun HomeScreen")
        homeBlock shouldContain "AppScreen.ServerSelection"
        homeBlock shouldContain "AppScreen.ModeSelection"
        homeBlock shouldContain "AppScreen.ServerHost"

        // 4. AccountSwitchScreen 支持切服务器、切运行模式
        val accSwitchBlock = extractComposable(src, "private fun AccountSwitchScreen")
        accSwitchBlock shouldContain "AppScreen.ServerSelection"
        accSwitchBlock shouldContain "AppScreen.ModeSelection"

        // 5. ServerHostScreen 已登录时支持直达聊天首页并保留既有事实 helper 守卫
        val hostBlock = extractComposable(src, "private fun ServerHostScreen")
        hostBlock shouldContain "AppScreen.Home"
        hostBlock shouldContain "AppScreen.ServerSelection"
        ServerHostWiring.violations(src) shouldBe emptyList()
    }

    private fun extractComposable(src: String, signature: String): String {
        val start = src.indexOf(signature)
        require(start >= 0) { "未找到函数声明: $signature" }
        val next = src.indexOf("\n@Composable", start + signature.length)
        return if (next > start) src.substring(start, next) else src.substring(start)
    }

    private fun openchatRootSource(): String {
        val userDir = System.getProperty("user.dir") ?: error("user.dir is not set")
        var dir = File(userDir).absoluteFile
        val relative = "client/android/src/main/kotlin/openchat/client/android/ui/OpenchatRoot.kt"
        while (true) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile ?: error("cannot locate $relative from ${System.getProperty("user.dir")}")
        }
    }

    private fun buildViewModel(): AppViewModel {
        val store = InMemoryKeyValueStore()
        val scoped = AccountScopedStore(store)
        val registry = Registry(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, _, _ -> IdleNavConnection(key) },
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
            serverChecks = StaticReadyProbes,
            modeRuntime = FakeModeRuntime(MutableStateFlow(false)),
            modePreferences = ModePreferences(store),
        )
    }

    private class FakeModeRuntime(
        override val localServerRunning: StateFlow<Boolean>,
    ) : ModeRuntime {
        override val localServerFailure: StateFlow<String?>? = null
        override fun startLocalServer(bindHost: String, port: Int): String? = null
        override fun restartLocalServer(bindHost: String, port: Int): String? = null
        override fun stopLocalServer(): String? = null
    }

    private object StaticReadyProbes : ServerCheckGateway {
        override suspend fun checkServer(baseUrl: String): ApiResult<ServerMetadata> =
            ApiResult.Success(
                ServerMetadata(
                    serverId = "01950000-0000-7000-8000-000000000888",
                    displayName = "本机手机服务器",
                    baseUrl = baseUrl,
                    certFingerprint = "ff",
                    serverVersion = "0.1.0",
                    contractVersion = "0.1.0",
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

    private class IdleNavConnection(override val key: ServerAccountKey) : LiveConnection {
        override var isOpen: Boolean = false
            private set
        override fun open() { isOpen = true }
        override fun close() { isOpen = false }
    }
}
