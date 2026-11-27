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
import openchat.contracts.model.RelationRequestStatus
import openchat.contracts.model.RelationRequestView
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-364: a relation action belongs to the account and to the request that
 * started it. A send/accept response that arrives after the user switched
 * accounts (or signed out) must not write its banner into the next account's
 * UI, and an accept must not trigger a relation refresh the user never asked
 * for in that account.
 */
class RelationActionStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C1C1C1C1C1C1C1C1C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late send success from the previous account does not write the new account's banner`(): Unit = runBlocking {
        val relations = ControllableRelationGateway()
        relations.holdSend(0)
        relations.respondSend(0, ApiResult.Success(requestView("req-1", RelationRequestStatus.PENDING)))
        val vm = viewModel(relations)

        vm.sendRelationRequest("recipient-1", "")
        withTimeout(5_000) { while (relations.sendCalls < 1) delay(10) }
        vm.switchAccount(bob)
        vm.state.value.relationAction shouldBe null

        relations.releaseSend(0)
        withTimeout(5_000) { relations.sendReturned(0).await() }
        delay(200)

        // Alice's success banner must not appear in Bob's session.
        vm.state.value.relationAction shouldBe null
    }

    @Test
    fun `a late send failure from the previous account does not fail the new account`(): Unit = runBlocking {
        val relations = ControllableRelationGateway()
        relations.holdSend(0)
        relations.respondSend(0, ApiResult.Failure(ApiFailure.Server(500, "OCH-9001", "internal")))
        val vm = viewModel(relations)

        vm.sendRelationRequest("recipient-1", "")
        withTimeout(5_000) { while (relations.sendCalls < 1) delay(10) }
        vm.switchAccount(bob)

        relations.releaseSend(0)
        withTimeout(5_000) { relations.sendReturned(0).await() }
        delay(200)

        vm.state.value.relationAction shouldBe null
    }

    @Test
    fun `a late accept success from the previous account does not write a banner or refresh the new account`(): Unit =
        runBlocking {
            val relations = ControllableRelationGateway()
            relations.holdAccept(0)
            relations.respondAccept(0, ApiResult.Success(requestView("req-2", RelationRequestStatus.ACCEPTED)))
            relations.respondRelations(0, ApiResult.Success(RelationList(items = emptyList())))
            val vm = viewModel(relations)

            vm.acceptRelationRequest("req-2")
            withTimeout(5_000) { while (relations.acceptCalls < 1) delay(10) }
            vm.switchAccount(bob)
            vm.state.value.relationAction shouldBe null

            relations.releaseAccept(0)
            withTimeout(5_000) { relations.acceptReturned(0).await() }
            delay(200)

            // No banner and no relation refresh issued for the new account.
            vm.state.value.relationAction shouldBe null
            relations.relationsCalls shouldBe 0
        }

    @Test
    fun `normal relation actions still succeed and accept refreshes the list`(): Unit = runBlocking {
        val relations = ControllableRelationGateway()
        relations.respondSend(0, ApiResult.Success(requestView("req-3", RelationRequestStatus.PENDING)))
        relations.respondAccept(0, ApiResult.Success(requestView("req-3", RelationRequestStatus.ACCEPTED)))
        relations.respondRelations(0, ApiResult.Success(RelationList(items = emptyList())))
        val vm = viewModel(relations)

        vm.sendRelationRequest("recipient-1", "hello")
        withTimeout(5_000) { while (vm.state.value.relationAction !is UiState.Content) delay(10) }
        val sent = vm.state.value.relationAction.shouldBeInstanceOf<UiState.Content<String>>()
        sent.value shouldBe "申请已发送"

        vm.acceptRelationRequest("req-3")
        withTimeout(5_000) { while (relations.acceptCalls < 1) delay(10) }
        withTimeout(5_000) {
            while (relations.relationsCalls < 1 || vm.state.value.relations !is UiState.Empty) delay(10)
        }
        val accepted = vm.state.value.relationAction.shouldBeInstanceOf<UiState.Content<String>>()
        accepted.value shouldBe "已接受申请"
    }

    private fun requestView(id: String, status: RelationRequestStatus) = RelationRequestView(
        requestId = id,
        requesterAccountId = alice.key.accountId,
        recipientAccountId = "recipient-1",
        status = status,
        message = null,
        createdAt = "2026-11-27T00:00:00.000Z",
    )

    private fun viewModel(relations: RelationGateway): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> ActionIdleConnection(key) })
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

    /** Holds selected send/accept calls (by call index) until the test releases them. */
    private class ControllableRelationGateway : RelationGateway {
        private val nextSend = AtomicInteger()
        private val nextAccept = AtomicInteger()
        private val nextRelations = AtomicInteger()
        private val sendGates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val acceptGates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val sendReplies = ConcurrentHashMap<Int, ApiResult<RelationRequestView>>()
        private val acceptReplies = ConcurrentHashMap<Int, ApiResult<RelationRequestView>>()
        private val relationReplies = ConcurrentHashMap<Int, ApiResult<RelationList>>()
        private val sendReturns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val acceptReturns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        var sendCalls: Int = 0
            private set

        @Volatile
        var acceptCalls: Int = 0
            private set

        @Volatile
        var relationsCalls: Int = 0
            private set

        fun holdSend(index: Int) {
            sendGates[index] = CompletableDeferred()
        }

        fun respondSend(index: Int, result: ApiResult<RelationRequestView>) {
            sendReplies[index] = result
        }

        fun releaseSend(index: Int) {
            sendGates[index]?.complete(Unit)
        }

        fun sendReturned(index: Int): CompletableDeferred<Unit> =
            sendReturns.computeIfAbsent(index) { CompletableDeferred() }

        fun holdAccept(index: Int) {
            acceptGates[index] = CompletableDeferred()
        }

        fun respondAccept(index: Int, result: ApiResult<RelationRequestView>) {
            acceptReplies[index] = result
        }

        fun releaseAccept(index: Int) {
            acceptGates[index]?.complete(Unit)
        }

        fun acceptReturned(index: Int): CompletableDeferred<Unit> =
            acceptReturns.computeIfAbsent(index) { CompletableDeferred() }

        fun respondRelations(index: Int, result: ApiResult<RelationList>) {
            relationReplies[index] = result
        }

        override suspend fun relations(
            baseUrl: String,
            token: String,
        ): ApiResult<RelationList> {
            val index = nextRelations.getAndIncrement()
            relationsCalls = index + 1
            return relationReplies.getValue(index)
        }

        override suspend fun sendRequest(
            baseUrl: String,
            token: String,
            request: RelationRequestCreateRequest,
            idempotencyKey: String,
        ): ApiResult<RelationRequestView> {
            val index = nextSend.getAndIncrement()
            sendCalls = index + 1
            try {
                sendGates[index]?.await()
                return sendReplies.getValue(index)
            } finally {
                sendReturned(index).complete(Unit)
            }
        }

        override suspend fun acceptRequest(
            baseUrl: String,
            token: String,
            requestId: String,
            idempotencyKey: String,
        ): ApiResult<RelationRequestView> {
            val index = nextAccept.getAndIncrement()
            acceptCalls = index + 1
            try {
                acceptGates[index]?.await()
                return acceptReplies.getValue(index)
            } finally {
                acceptReturned(index).complete(Unit)
            }
        }
    }
}

private class ActionIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
