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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
import openchat.contracts.model.MomentAudienceScope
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
 * D-A-367 (review handoff SUGGESTION-1): `moments` and `openedMoment` belong to
 * the active account. A late detail, audience, publish or delete result from
 * the previous account must not be applied to the next account's UI, and an
 * older detail read must not overwrite a newer detail opened on the same
 * account.
 */
class MomentDetailStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C1C1C1C1C1C1C1C1C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `an older detail read does not overwrite the newer detail`(): Unit = runBlocking {
        val actions = ControllableMomentActions()
        actions.details.hold(0)
        actions.details.respond(0, ApiResult.Success(moment("m-a", "alice")))
        actions.details.respond(1, ApiResult.Success(moment("m-b", "alice")))
        val vm = viewModel(actions)

        vm.loadMomentDetail("m-a")
        withTimeout(5_000) { while (actions.details.callCount < 1) delay(10) }
        vm.loadMomentDetail("m-b")
        withTimeout(5_000) {
            while ((vm.state.value.openedMoment as? UiState.Content)?.value?.momentId != "m-b") delay(10)
        }

        actions.details.release(0)
        withTimeout(5_000) { actions.details.returned(0).await() }
        delay(200)

        val opened = vm.state.value.openedMoment.shouldBeInstanceOf<UiState.Content<MomentView>>()
        opened.value.momentId shouldBe "m-b"
        // The feed was never loaded in this harness, so `upsertFeed` keeps it
        // null; what matters is that the stale read must not add "m-a".
        (vm.state.value.moments as? UiState.Content)?.value?.map { it.momentId }.orEmpty()
            .contains("m-a") shouldBe false
    }

    @Test
    fun `a late detail from the previous account does not fill the new account`(): Unit = runBlocking {
        val actions = ControllableMomentActions()
        actions.details.hold(0)
        actions.details.respond(0, ApiResult.Success(moment("m-a", "alice")))
        val vm = viewModel(actions)

        vm.loadMomentDetail("m-a")
        withTimeout(5_000) { while (actions.details.callCount < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

        actions.details.release(0)
        withTimeout(5_000) { actions.details.returned(0).await() }
        delay(200)

        vm.state.value.openedMoment shouldBe null
        vm.state.value.moments shouldBe null
    }

    @Test
    fun `a late audience result from the previous account does not rewrite the new account`(): Unit = runBlocking {
        val actions = ControllableMomentActions()
        actions.details.respond(0, ApiResult.Success(moment("m-a", "alice")))
        actions.audiences.hold(0)
        actions.audiences.respond(
            0,
            ApiResult.Success(moment("m-a", "alice").copy(audienceVersion = 2)),
        )
        val vm = viewModel(actions)

        vm.loadMomentDetail("m-a")
        withTimeout(5_000) {
            while ((vm.state.value.openedMoment as? UiState.Content)?.value?.momentId != "m-a") delay(10)
        }
        vm.updateMomentAudience(MomentAudienceScope.SELF_ONLY)
        withTimeout(5_000) { while (actions.audiences.callCount < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

        actions.audiences.release(0)
        withTimeout(5_000) { actions.audiences.returned(0).await() }
        delay(200)

        vm.state.value.openedMoment shouldBe null
        vm.state.value.moments shouldBe null
        vm.state.value.momentAction shouldBe null
    }

    @Test
    fun `late publish and delete results do not touch the new account`(): Unit = runBlocking {
        val publishActions = ControllableMomentActions()
        publishActions.publishes.hold(0)
        publishActions.publishes.respond(0, ApiResult.Success(moment("m-pub", "alice")))
        val publishing = viewModel(publishActions)
        publishing.editMomentContent("hello")
        publishing.publishMoment()
        withTimeout(5_000) { while (publishActions.publishes.callCount < 1) delay(10) }

        publishing.switchAccount(bob)
        withTimeout(5_000) { while (publishing.state.value.activeAccount?.key != bob.key) delay(10) }

        publishActions.publishes.release(0)
        withTimeout(5_000) { publishActions.publishes.returned(0).await() }
        delay(200)

        publishing.state.value.moments shouldBe null
        publishing.state.value.momentAction shouldBe null

        val deleteActions = ControllableMomentActions()
        deleteActions.deletes.hold(0)
        deleteActions.deletes.respond(0, ApiResult.Success(JsonObject(emptyMap())))
        val deleting = viewModel(deleteActions)
        deleting.deleteMoment("m-a")
        withTimeout(5_000) { while (deleteActions.deletes.callCount < 1) delay(10) }

        deleting.switchAccount(bob)
        withTimeout(5_000) { while (deleting.state.value.activeAccount?.key != bob.key) delay(10) }

        deleteActions.deletes.release(0)
        withTimeout(5_000) { deleteActions.deletes.returned(0).await() }
        delay(200)

        deleting.state.value.moments shouldBe null
        deleting.state.value.momentAction shouldBe null
    }

    @Test
    fun `normal detail audience publish and delete still apply`(): Unit = runBlocking {
        val actions = ControllableMomentActions()
        actions.details.respond(0, ApiResult.Success(moment("m-1", "alice")))
        actions.audiences.respond(
            0,
            ApiResult.Success(moment("m-1", "alice").copy(audienceVersion = 2)),
        )
        actions.publishes.respond(0, ApiResult.Success(moment("m-new", "alice")))
        actions.deletes.respond(0, ApiResult.Success(JsonObject(emptyMap())))
        val vm = viewModel(actions)

        vm.loadMomentDetail("m-1")
        withTimeout(5_000) {
            while ((vm.state.value.openedMoment as? UiState.Content)?.value?.momentId != "m-1") delay(10)
        }

        vm.updateMomentAudience(MomentAudienceScope.SELF_ONLY)
        withTimeout(5_000) {
            while ((vm.state.value.openedMoment as? UiState.Content)?.value?.audienceVersion != 2L) delay(10)
        }

        vm.deleteMoment("m-1")
        withTimeout(5_000) { while (vm.state.value.openedMoment != null) delay(10) }
        (vm.state.value.moments as? UiState.Content)?.value?.map { it.momentId }.orEmpty()
            .contains("m-1") shouldBe false

        vm.editMomentContent("hello")
        vm.publishMoment()
        withTimeout(5_000) {
            while ((vm.state.value.moments as? UiState.Content)?.value?.map { it.momentId }
                    ?.contains("m-new") != true
            ) delay(10)
        }
    }

    private fun moment(id: String, author: String) = MomentView(
        momentId = id,
        authorAccountId = author,
        content = "hello",
        audienceScope = MomentAudienceScope.SELF_ONLY,
        audienceVersion = 1,
        createdAt = "2026-11-28T00:00:00.000Z",
        updatedAt = "2026-11-28T00:00:00.000Z",
    )

    private fun viewModel(actions: MomentGateway): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> MomentIdleConnection(key) })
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
        val details = Calls<ApiResult<MomentView>>()
        val audiences = Calls<ApiResult<MomentView>>()
        val publishes = Calls<ApiResult<MomentView>>()
        val deletes = Calls<ApiResult<JsonElement>>()

        override suspend fun momentDraft(
            baseUrl: String,
            token: String,
        ): ApiResult<MomentDraftView?> = error("draft reads are not part of the detail tests")

        override suspend fun saveMomentDraft(
            baseUrl: String,
            token: String,
            request: MomentDraftSaveRequest,
            idempotencyKey: String,
        ): ApiResult<MomentDraftView> = error("draft saves are not part of the detail tests")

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

private class MomentIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
