package openchat.client.android.data

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import openchat.client.android.core.ApiResult
import openchat.client.android.mode.AppRunMode
import openchat.client.android.ui.AppScreen
import openchat.client.android.ui.AppViewModel
import openchat.client.android.ui.theme.ThemeMode
import openchat.client.android.ui.theme.ThemeSelection
import openchat.contracts.model.MomentAudienceScope
import openchat.contracts.model.MomentAudienceSpec
import openchat.contracts.model.MomentDraftSaveRequest
import openchat.contracts.model.MomentDraftView
import openchat.contracts.model.MomentPublishRequest
import openchat.contracts.model.MomentView
import openchat.contracts.model.Source
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * D-A-523: 行为判据——验证本地存储与偏好在跨线程交错下的原子性与账号隔离。
 */
class ScopedStoreConcurrencyTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `concurrent ModePreferences choose keeps memory and disk consistent`() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val backing = BlockingFirstPutStore(firstEntered, releaseFirst)
        val prefs = ModePreferences(backing)

        val workerError = AtomicReference<Throwable?>(null)
        val t1 = thread {
            runCatching { prefs.choose(AppRunMode.COMBINED) }.onFailure { workerError.set(it) }
        }
        firstEntered.await(5, TimeUnit.SECONDS) shouldBe true

        val secondFinished = CountDownLatch(1)
        val t2 = thread {
            runCatching { prefs.choose(AppRunMode.SERVER_ONLY) }.onFailure { workerError.set(it) }
            secondFinished.countDown()
        }
        // 未加锁时 t2 会先写完 SERVER_ONLY；加锁时 t2 等待 t1 完成
        Thread.sleep(60)
        releaseFirst.countDown()
        t1.join(5_000)
        t2.join(5_000)
        secondFinished.await(5, TimeUnit.SECONDS) shouldBe true
        workerError.get() shouldBe null

        // 重启后重新加载的持久化值必须与当前内存 StateFlow 一致
        ModePreferences(backing).mode.value shouldBe prefs.mode.value
    }

    @Test
    fun `concurrent ThemePreferences choose keeps memory and disk consistent`() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val backing = BlockingFirstPutStore(firstEntered, releaseFirst)
        val prefs = ThemePreferences(backing)

        val workerError = AtomicReference<Throwable?>(null)
        val t1 = thread {
            runCatching { prefs.choose(ThemeSelection(mode = ThemeMode.DARK)) }.onFailure { workerError.set(it) }
        }
        firstEntered.await(5, TimeUnit.SECONDS) shouldBe true

        val t2 = thread {
            runCatching { prefs.choose(ThemeSelection(mode = ThemeMode.SIMPLE)) }.onFailure { workerError.set(it) }
        }
        Thread.sleep(60)
        releaseFirst.countDown()
        t1.join(5_000)
        t2.join(5_000)
        workerError.get() shouldBe null

        ThemePreferences(backing).selection.value shouldBe prefs.selection.value
    }

    @Test
    fun `conditional scoped operations never touch another account or throw after deactivate`() {
        val backing = InMemoryKeyValueStore()
        val scoped = AccountScopedStore(backing)
        val drafts = DraftStore(scoped)
        val momentDrafts = MomentDraftStore(scoped)
        val aliceKey = ServerAccountKey("srv-1", "acc-alice")
        val bobKey = ServerAccountKey("srv-1", "acc-bob")

        scoped.activate(bobKey)
        drafts.save(ProfileDraft(displayName = "Bob 资料草稿"))
        momentDrafts.save(MomentDraftMemory(content = "Bob 动态草稿"))

        // 当前活跃是 Bob，以 Alice 身份调用条件操作必须安全拒绝，不动 Bob 数据
        scoped.putIfActive(aliceKey, "draft.profile", "corrupt") shouldBe false
        scoped.getIfActive(aliceKey, "draft.profile") shouldBe null
        scoped.removeIfActive(aliceKey, "draft.profile") shouldBe false
        drafts.clearIfActive(aliceKey) shouldBe false
        momentDrafts.clearIfActive(aliceKey) shouldBe false
        momentDrafts.loadIfActive(aliceKey) shouldBe null

        drafts.load()?.displayName shouldBe "Bob 资料草稿"
        momentDrafts.load()?.content shouldBe "Bob 动态草稿"

        // 登出后（active == null）条件操作和 getOrNull 均不抛 CrossAccountAccessException
        scoped.deactivate()
        scoped.getOrNull("draft.moment") shouldBe null
        drafts.clearIfActive(bobKey) shouldBe false
        momentDrafts.clearIfActive(bobKey) shouldBe false
        momentDrafts.loadIfActive(bobKey) shouldBe null
        momentDrafts.load() shouldBe null
    }

    @Test
    fun `MomentDraftStore load never throws CrossAccountAccessException under concurrent deactivate`() {
        val backing = InMemoryKeyValueStore()
        val scoped = AccountScopedStore(backing)
        val momentDrafts = MomentDraftStore(scoped)
        val aliceKey = ServerAccountKey("srv-1", "acc-alice")
        scoped.activate(aliceKey)
        momentDrafts.save(MomentDraftMemory(content = "并发读取草稿"))

        val stop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val toggler = thread {
            repeat(2_000) {
                if (stop.get()) return@thread
                scoped.activate(aliceKey)
                scoped.deactivate()
            }
            stop.set(true)
        }
        val reader = thread {
            while (!stop.get()) {
                runCatching { momentDrafts.load() }.onFailure {
                    failure.compareAndSet(null, it)
                    stop.set(true)
                }
            }
        }
        toggler.join(5_000)
        stop.set(true)
        reader.join(5_000)
        failure.get() shouldBe null
    }

    @Test
    fun `switching accounts while publishMoment post-publish draft delete is suspended does not hijack new account`(): Unit =
        runBlocking {
            val deleteArrived = CountDownLatch(1)
            val releaseDelete = CountDownLatch(1)
            val serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            val acceptThread = thread(isDaemon = true) {
                while (!serverSocket.isClosed) {
                    val client = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        client.use { socket ->
                            val reader = socket.getInputStream().bufferedReader()
                            val firstLine = reader.readLine().orEmpty()
                            while (true) {
                                val header = reader.readLine() ?: break
                                if (header.isEmpty()) break
                            }
                            if (firstLine.startsWith("DELETE /api/app/v1/moment_drafts")) {
                                deleteArrived.countDown()
                                releaseDelete.await(5, TimeUnit.SECONDS)
                            }
                            val body = """{"data":null,"meta":{"request_id":"req-1","api_version":"v1"},"error":null}"""
                            val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                            socket.getOutputStream().write(resp.toByteArray())
                            socket.getOutputStream().flush()
                        }
                    }
                }
            }

            val http = HttpClient(CIO)
            try {
                val baseUrl = "http://127.0.0.1:${serverSocket.localPort}"
                val server = ServerProfile("srv-1", "本地", baseUrl)
                val alice = AccountSummary(ServerAccountKey(server.serverId, "acc-alice"), "Alice", "alice")
                val bob = AccountSummary(ServerAccountKey(server.serverId, "acc-bob"), "Bob", "bob")
                val store = InMemoryKeyValueStore()
                val registry = Registry(store)
                registry.addServer(server)
                registry.addAccount(alice)
                registry.addAccount(bob)
                val scoped = AccountScopedStore(store)
                val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> IdleConn(key) })
                sessions.activate(alice.key)
                sessions.saveSession(StoredDeviceSession("s-alice", "tok-alice", "r", "2027-01-01T00:00:00Z"))
                sessions.activate(bob.key)
                sessions.saveSession(StoredDeviceSession("s-bob", "tok-bob", "r", "2027-01-01T00:00:00Z"))

                val publishedView = MomentView(
                    momentId = "mom-alice-1",
                    authorAccountId = alice.key.accountId,
                    content = "Alice 动态",
                    audienceScope = MomentAudienceScope.ALL_CONTACTS,
                    audienceVersion = 1L,
                    source = Source.APP,
                    createdAt = "2026-12-03T10:00:00.000Z",
                    updatedAt = "2026-12-03T10:00:00.000Z",
                )
                val gateway = object : MomentGateway {
                    override suspend fun momentDraft(baseUrl: String, token: String): ApiResult<MomentDraftView?> =
                        ApiResult.Success(null)
                    override suspend fun saveMomentDraft(baseUrl: String, token: String, request: MomentDraftSaveRequest, idempotencyKey: String): ApiResult<MomentDraftView> =
                        ApiResult.Success(MomentDraftView(request.content.orEmpty(), request.mediaIds, "2026-12-03T10:00:00.000Z"))
                    override suspend fun momentDetail(baseUrl: String, token: String, momentId: String): ApiResult<MomentView> =
                        ApiResult.Success(publishedView)
                    override suspend fun updateMomentAudience(baseUrl: String, token: String, momentId: String, spec: MomentAudienceSpec, idempotencyKey: String): ApiResult<MomentView> =
                        ApiResult.Success(publishedView)
                    override suspend fun publishMoment(baseUrl: String, token: String, request: MomentPublishRequest, idempotencyKey: String): ApiResult<MomentView> =
                        ApiResult.Success(publishedView)
                    override suspend fun deleteMoment(baseUrl: String, token: String, momentId: String, idempotencyKey: String): ApiResult<JsonElement> =
                        error("unused")
                }

                val vm = AppViewModel(
                    api = OpenchatApiClient(http),
                    sessions = sessions,
                    registry = registry,
                    drafts = DraftStore(scoped),
                    credentials = AgentCredentialStore(scoped),
                    network = object : NetworkMonitor { override fun isOnline(): Boolean = true },
                    store = store,
                    momentDrafts = MomentDraftStore(scoped),
                    scope = scope,
                    momentActions = gateway,
                )

                vm.switchAccount(alice)
                vm.openMomentComposer()
                withTimeout(5_000) { while (vm.state.value.screen != AppScreen.MomentComposer) delay(10) }
                vm.editMomentContent("Alice 发布的动态")
                vm.publishMoment()

                // 等待进入 api.deleteMomentDraft 挂起点
                deleteArrived.await(5, TimeUnit.SECONDS) shouldBe true

                // 在挂起期间切换到 Bob，停留在 Home 页
                vm.switchAccount(bob)
                withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }
                vm.state.value.screen shouldBe AppScreen.Home

                // 放行 Alice 的 deleteMomentDraft 响应
                releaseDelete.countDown()
                delay(250)

                // Bob 的页面不得被劫持到 Moments，且不得出现 Alice 的动态或发布提示
                vm.state.value.activeAccount?.key shouldBe bob.key
                vm.state.value.screen shouldBe AppScreen.Home
                vm.state.value.momentAction shouldBe null
                vm.state.value.moments shouldBe null
            } finally {
                releaseDelete.countDown()
                runCatching { serverSocket.close() }
                acceptThread.join(1_000)
                http.close()
            }
        }

    private class BlockingFirstPutStore(
        private val firstEntered: CountDownLatch,
        private val releaseFirst: CountDownLatch,
    ) : KeyValueStore {
        private val delegate = InMemoryKeyValueStore()
        private val puts = AtomicInteger(0)

        override fun getString(key: String): String? = delegate.getString(key)

        override fun putString(key: String, value: String) {
            if (puts.getAndIncrement() == 0) {
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
            delegate.putString(key, value)
        }

        override fun remove(key: String) = delegate.remove(key)
        override fun removeAll(prefix: String) = delegate.removeAll(prefix)
        override fun keysWithPrefix(prefix: String): List<String> = delegate.keysWithPrefix(prefix)
    }

    private class IdleConn(override val key: ServerAccountKey) : LiveConnection {
        private val openFlag = AtomicBoolean(false)
        override val isOpen: Boolean get() = openFlag.get()
        override fun open() { openFlag.set(true) }
        override fun close() { openFlag.set(false) }
    }
}
