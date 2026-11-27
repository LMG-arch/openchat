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
import openchat.client.android.data.Registry
import openchat.client.android.data.RelationGateway
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.RelationList
import openchat.contracts.model.RelationRequestCreateRequest
import openchat.contracts.model.RelationRequestView
import openchat.contracts.model.RelationStatus
import openchat.contracts.model.RelationView
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-363: the relation list belongs to the account it was fetched for and to
 * the request that asked for it. A slow response from the previous account must
 * not fill the next account's list (a cross-account leak of whose friends are
 * shown), and an older refresh must not overwrite a newer one.
 */
class RelationStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C1C1C1C1C1C1C1C1C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late relation list from the previous account does not fill the new account's list`(): Unit = runBlocking {
        val relations = ControllableRelationFeed()
        relations.hold(0)
        relations.respond(0, ApiResult.Success(relationList(listOf(relation("acc-a-friend")))))
        val vm = viewModel(relations)

        vm.loadRelations()
        withTimeout(5_000) { while (relations.callCount < 1) delay(10) }
        vm.switchAccount(bob)
        vm.state.value.relations shouldBe null

        relations.release(0)
        withTimeout(5_000) { relations.returned(0).await() }
        delay(200)

        // A's friends must not appear in B's session.
        vm.state.value.relations shouldBe null
    }

    @Test
    fun `a late relation-list failure from the previous account does not fail the new account`(): Unit = runBlocking {
        val relations = ControllableRelationFeed()
        relations.hold(0)
        relations.respond(0, ApiResult.Failure(ApiFailure.Server(500, "OCH-9001", "internal")))
        val vm = viewModel(relations)

        vm.loadRelations()
        withTimeout(5_000) { while (relations.callCount < 1) delay(10) }
        vm.switchAccount(bob)
        vm.state.value.relations shouldBe null

        relations.release(0)
        withTimeout(5_000) { relations.returned(0).await() }
        delay(200)

        // A's failure must not be rendered in B's session, not even as a mapped
        // offline/permission state: B never asked for its own list, so it stays null.
        vm.state.value.relations shouldBe null
    }

    @Test
    fun `an older relation refresh does not overwrite the newest list`(): Unit = runBlocking {
        val relations = ControllableRelationFeed()
        relations.hold(0)
        relations.respond(0, ApiResult.Success(relationList(listOf(relation("friend-old")))))
        relations.respond(1, ApiResult.Success(relationList(listOf(relation("friend-new")))))
        val vm = viewModel(relations)

        vm.loadRelations()
        withTimeout(5_000) { while (relations.callCount < 1) delay(10) }
        vm.loadRelations()
        withTimeout(5_000) { while (vm.state.value.relations !is UiState.Content) delay(10) }

        relations.release(0)
        withTimeout(5_000) { relations.returned(0).await() }
        delay(200)

        val list = vm.state.value.relations.shouldBeInstanceOf<UiState.Content<List<RelationView>>>()
        list.value.map { it.otherAccountId } shouldBe listOf("friend-new")
    }

    @Test
    fun `normal relation responses still apply, including an empty list`(): Unit = runBlocking {
        val relations = ControllableRelationFeed()
        relations.respond(0, ApiResult.Success(relationList(listOf(relation("friend-a")))))
        relations.respond(1, ApiResult.Success(relationList(emptyList())))
        val vm = viewModel(relations)

        vm.loadRelations()
        withTimeout(5_000) { while (vm.state.value.relations !is UiState.Content) delay(10) }
        val list = vm.state.value.relations.shouldBeInstanceOf<UiState.Content<List<RelationView>>>()
        list.value.map { it.otherAccountId } shouldBe listOf("friend-a")

        vm.loadRelations()
        withTimeout(5_000) { while (vm.state.value.relations !is UiState.Empty) delay(10) }
        vm.state.value.relations shouldBe UiState.Empty
    }

    private fun relationList(items: List<RelationView>) = RelationList(items = items)

    private fun relation(other: String) = RelationView(
        accountId = alice.key.accountId,
        otherAccountId = other,
        status = RelationStatus.ESTABLISHED,
        establishedAt = "2026-11-27T00:00:00.000Z",
    )

    private fun viewModel(relations: RelationGateway): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> RelationIdleConnection(key) })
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
            relationFeed = relations,
        )
        vm.switchAccount(alice)
        return vm
    }

    /** Holds selected calls (by call index) until the test releases them. */
    private class ControllableRelationFeed : RelationGateway {
        private val next = AtomicInteger()
        private val gates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val replies = ConcurrentHashMap<Int, ApiResult<RelationList>>()
        private val returns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        var callCount: Int = 0
            private set

        fun hold(index: Int) {
            gates[index] = CompletableDeferred()
        }

        fun respond(index: Int, result: ApiResult<RelationList>) {
            replies[index] = result
        }

        fun release(index: Int) {
            gates[index]?.complete(Unit)
        }

        fun returned(index: Int): CompletableDeferred<Unit> =
            returns.computeIfAbsent(index) { CompletableDeferred() }

        override suspend fun relations(
            baseUrl: String,
            token: String,
        ): ApiResult<RelationList> {
            val index = next.getAndIncrement()
            callCount = index + 1
            try {
                gates[index]?.await()
                return replies.getValue(index)
            } finally {
                returned(index).complete(Unit)
            }
        }

        // This test only exercises the relation list (D-A-364 added the action
        // methods to the shared gateway); an action call here is a test bug.
        override suspend fun sendRequest(
            baseUrl: String,
            token: String,
            request: RelationRequestCreateRequest,
            idempotencyKey: String,
        ): ApiResult<RelationRequestView> = error("not used by this test")

        override suspend fun acceptRequest(
            baseUrl: String,
            token: String,
            requestId: String,
            idempotencyKey: String,
        ): ApiResult<RelationRequestView> = error("not used by this test")
    }
}

private class RelationIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
