package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
import kotlinx.serialization.json.JsonElement
import openchat.client.android.core.ApiResult
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.DraftStore
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.MomentGateway
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.MomentAudienceSpec
import openchat.contracts.model.MomentDraftSaveRequest
import openchat.contracts.model.MomentDraftView
import openchat.contracts.model.MomentPublishRequest
import openchat.contracts.model.MomentView
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-370: the moment composer's server draft is account state. A draft read
 * from an older composer open, or from the account the user has since left,
 * must never overwrite the composer the user is looking at now, and a late
 * save result must not banner another account's composer.
 */
class ComposerDraftStaleResponseTest {
    private val server = ServerProfile("srv-1", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "acc-alice"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "acc-bob"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late draft read from an older composer open does not overwrite the reopened composer`(): Unit =
        runBlocking {
            val actions = ControllableMomentActions()
            actions.drafts.hold(0)
            actions.drafts.respond(0, ApiResult.Success(draft("old draft")))
            actions.drafts.respond(1, ApiResult.Success(draft("new draft")))
            val vm = viewModel(actions)

            vm.openMomentComposer()
            withTimeout(5_000) { while (actions.drafts.callCount < 1) delay(10) }

            vm.openMomentComposer()
            withTimeout(5_000) { while (vm.state.value.composer.content != "new draft") delay(10) }

            actions.drafts.release(0)
            withTimeout(5_000) { actions.drafts.returned(0).await() }
            delay(200)

            vm.state.value.composer.content shouldBe "new draft"
        }

    @Test
    fun `a draft read from the previous account does not fill the new account's composer`(): Unit =
        runBlocking {
            val actions = ControllableMomentActions()
            actions.drafts.hold(0)
            actions.drafts.respond(0, ApiResult.Success(draft("alice draft")))
            actions.drafts.respond(1, ApiResult.Success(draft("bob draft")))
            val vm = viewModel(actions)

            vm.openMomentComposer()
            withTimeout(5_000) { while (actions.drafts.callCount < 1) delay(10) }

            vm.switchAccount(bob)
            withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

            vm.openMomentComposer()
            withTimeout(5_000) { while (vm.state.value.composer.content != "bob draft") delay(10) }

            actions.drafts.release(0)
            withTimeout(5_000) { actions.drafts.returned(0).await() }
            delay(200)

            vm.state.value.composer.content shouldBe "bob draft"
        }

    @Test
    fun `a late draft save from the previous account does not banner the new account`(): Unit =
        runBlocking {
            val actions = ControllableMomentActions()
            actions.drafts.respond(0, ApiResult.Success(null))
            actions.saves.hold(0)
            actions.saves.respond(0, ApiResult.Success(draft("saved")))
            val vm = viewModel(actions)

            vm.openMomentComposer()
            withTimeout(5_000) { while (vm.state.value.screen != AppScreen.MomentComposer) delay(10) }
            vm.editMomentContent("hello")
            vm.saveMomentDraft()
            withTimeout(5_000) { while (actions.saves.callCount < 1) delay(10) }

            vm.switchAccount(bob)
            withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

            actions.saves.release(0)
            withTimeout(5_000) { actions.saves.returned(0).await() }
            delay(200)

            vm.state.value.composerBusy shouldBe false
            vm.state.value.composerNotice shouldBe null
        }

    @Test
    fun `a normal draft read restores the composer`(): Unit = runBlocking {
        val actions = ControllableMomentActions()
        actions.drafts.respond(0, ApiResult.Success(draft("restored draft")))
        val vm = viewModel(actions)

        vm.openMomentComposer()
        withTimeout(5_000) { while (vm.state.value.composer.content != "restored draft") delay(10) }

        vm.state.value.composer.content shouldBe "restored draft"
        val notice = vm.state.value.composerNotice.shouldBeInstanceOf<UiState.Content<String>>()
        notice.value shouldNotBe ""
    }

    private fun draft(content: String) = MomentDraftView(
        content = content,
        mediaIds = emptyList(),
        updatedAt = "2026-11-28T00:00:00.000Z",
    )

    private fun viewModel(actions: MomentGateway): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> DraftIdleConnection(key) })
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
            momentActions = actions,
        )
        vm.switchAccount(alice)
        return vm
    }

    /** One method's calls, with per-index gates and recorded completions. */
    private class Calls<T> {
        private val next = AtomicInteger()
        private val gates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val replies = ConcurrentHashMap<Int, T>()
        private val returns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        var callCount: Int = 0
            private set

        fun hold(index: Int) {
            gates[index] = CompletableDeferred()
        }

        fun respond(index: Int, result: T) {
            replies[index] = result
        }

        fun release(index: Int) {
            gates[index]?.complete(Unit)
        }

        fun returned(index: Int): CompletableDeferred<Unit> =
            returns.computeIfAbsent(index) { CompletableDeferred() }

        suspend fun reply(): T {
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

    private class ControllableMomentActions : MomentGateway {
        val drafts = Calls<ApiResult<MomentDraftView?>>()
        val saves = Calls<ApiResult<MomentDraftView>>()
        val details = Calls<ApiResult<MomentView>>()
        val audiences = Calls<ApiResult<MomentView>>()
        val publishes = Calls<ApiResult<MomentView>>()
        val deletes = Calls<ApiResult<JsonElement>>()

        override suspend fun momentDraft(
            baseUrl: String,
            token: String,
        ): ApiResult<MomentDraftView?> = drafts.reply()

        override suspend fun saveMomentDraft(
            baseUrl: String,
            token: String,
            request: MomentDraftSaveRequest,
            idempotencyKey: String,
        ): ApiResult<MomentDraftView> = saves.reply()

        override suspend fun momentDetail(
            baseUrl: String,
            token: String,
            momentId: String,
        ): ApiResult<MomentView> = details.reply()

        override suspend fun updateMomentAudience(
            baseUrl: String,
            token: String,
            momentId: String,
            spec: MomentAudienceSpec,
            idempotencyKey: String,
        ): ApiResult<MomentView> = audiences.reply()

        override suspend fun publishMoment(
            baseUrl: String,
            token: String,
            request: MomentPublishRequest,
            idempotencyKey: String,
        ): ApiResult<MomentView> = publishes.reply()

        override suspend fun deleteMoment(
            baseUrl: String,
            token: String,
            momentId: String,
            idempotencyKey: String,
        ): ApiResult<JsonElement> = deletes.reply()
    }
}

private class DraftIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
