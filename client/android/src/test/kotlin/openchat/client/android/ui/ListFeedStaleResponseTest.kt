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
import openchat.client.android.core.ApiResult
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.ConversationFeedGateway
import openchat.client.android.data.DraftStore
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.MomentFeedGateway
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Paged
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.ConversationListPage
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.MomentAudienceScope
import openchat.contracts.model.MomentListPage
import openchat.contracts.model.MomentView
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-362: a paged list page belongs to the account it was fetched for and to
 * the request that asked for it. A slow conversation-list / moments-feed page
 * from the previous account must not fill the next account's list, and an older
 * refresh must not overwrite a newer one together with its paging cursor.
 */
class ListFeedStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C1C1C1C1C1C1C1C1C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late conversation page from the previous account does not refill the new account's list`(): Unit = runBlocking {
        val conversations = ControllableConversationFeed()
        conversations.hold(0)
        conversations.respond(0, success(conversationPage(listOf(conversation("conv-a")), cursor = "cursor-a", hasMore = true)))
        val vm = viewModel(conversations, ControllableMomentFeed())

        vm.loadConversations()
        withTimeout(5_000) { while (conversations.callCount < 1) delay(10) }
        vm.switchAccount(bob)
        vm.state.value.conversations shouldBe null

        conversations.release(0)
        withTimeout(5_000) { conversations.returned(0).await() }
        delay(200)

        // A's page must not reappear in B's session, nor restore A's cursor.
        vm.state.value.conversations shouldBe null
        vm.state.value.conversationCursor shouldBe null
        vm.state.value.conversationHasMore shouldBe false
    }

    @Test
    fun `an older conversation refresh does not overwrite the newest list`(): Unit = runBlocking {
        val conversations = ControllableConversationFeed()
        conversations.hold(0)
        conversations.respond(0, success(conversationPage(listOf(conversation("conv-old")), cursor = "cursor-old", hasMore = true)))
        conversations.respond(1, success(conversationPage(listOf(conversation("conv-new")), cursor = "cursor-new", hasMore = false)))
        val vm = viewModel(conversations, ControllableMomentFeed())

        vm.loadConversations()
        withTimeout(5_000) { while (conversations.callCount < 1) delay(10) }
        vm.loadConversations()
        withTimeout(5_000) { while (vm.state.value.conversations !is UiState.Content) delay(10) }

        conversations.release(0)
        withTimeout(5_000) { conversations.returned(0).await() }
        delay(200)

        val list = vm.state.value.conversations.shouldBeInstanceOf<UiState.Content<List<ConversationSummary>>>()
        list.value.map { it.conversationId } shouldBe listOf("conv-new")
        vm.state.value.conversationCursor shouldBe "cursor-new"
        vm.state.value.conversationHasMore shouldBe false
    }

    @Test
    fun `a late moments page from the previous account does not refill the new account's feed`(): Unit = runBlocking {
        val moments = ControllableMomentFeed()
        moments.hold(0)
        moments.respond(0, momentSuccess(momentPage(listOf(moment("moment-a")), cursor = "cursor-a", hasMore = true)))
        val vm = viewModel(ControllableConversationFeed(), moments)

        vm.loadMoments()
        withTimeout(5_000) { while (moments.callCount < 1) delay(10) }
        vm.switchAccount(bob)
        (vm.state.value.moments is UiState.Content) shouldBe false

        moments.release(0)
        withTimeout(5_000) { moments.returned(0).await() }
        delay(200)

        // A's feed must not be applied after the switch, nor restore A's cursor.
        (vm.state.value.moments is UiState.Content) shouldBe false
        vm.state.value.momentCursor shouldBe null
        vm.state.value.momentHasMore shouldBe false
    }

    @Test
    fun `normal list and feed responses still apply`(): Unit = runBlocking {
        val conversations = ControllableConversationFeed()
        conversations.respond(0, success(conversationPage(listOf(conversation("conv-a")), cursor = "cursor-a", hasMore = true)))
        val moments = ControllableMomentFeed()
        moments.respond(0, momentSuccess(momentPage(listOf(moment("moment-a")), cursor = "cursor-m", hasMore = true)))
        val vm = viewModel(conversations, moments)

        vm.loadConversations()
        withTimeout(5_000) { while (vm.state.value.conversations !is UiState.Content) delay(10) }
        val list = vm.state.value.conversations.shouldBeInstanceOf<UiState.Content<List<ConversationSummary>>>()
        list.value.map { it.conversationId } shouldBe listOf("conv-a")
        vm.state.value.conversationCursor shouldBe "cursor-a"
        vm.state.value.conversationHasMore shouldBe true

        vm.loadMoments()
        withTimeout(5_000) { while (vm.state.value.moments !is UiState.Content) delay(10) }
        val feed = vm.state.value.moments.shouldBeInstanceOf<UiState.Content<List<MomentView>>>()
        feed.value.map { it.momentId } shouldBe listOf("moment-a")
        vm.state.value.momentCursor shouldBe "cursor-m"
        vm.state.value.momentHasMore shouldBe true
    }

    private fun conversationPage(
        items: List<ConversationSummary>,
        cursor: String?,
        hasMore: Boolean,
    ) = Paged(value = ConversationListPage(items = items), nextCursor = cursor, hasMore = hasMore)

    private fun momentPage(
        items: List<MomentView>,
        cursor: String?,
        hasMore: Boolean,
    ) = Paged(value = MomentListPage(items = items), nextCursor = cursor, hasMore = hasMore)

    private fun success(value: Paged<ConversationListPage>): ApiResult<Paged<ConversationListPage>> =
        ApiResult.Success(value)

    private fun momentSuccess(value: Paged<MomentListPage>): ApiResult<Paged<MomentListPage>> =
        ApiResult.Success(value)

    private fun conversation(id: String) = ConversationSummary(
        conversationId = id,
        type = "direct",
        counterpartAccountId = "acc-2",
        unreadCount = 0,
        createdAt = "2026-11-20T00:00:00.000Z",
    )

    private fun moment(id: String) = MomentView(
        momentId = id,
        authorAccountId = "acc-2",
        content = "hello",
        audienceScope = MomentAudienceScope.SELF_ONLY,
        audienceVersion = 1,
        createdAt = "2026-11-20T00:00:00.000Z",
        updatedAt = "2026-11-20T00:00:00.000Z",
    )

    private fun viewModel(
        conversations: ConversationFeedGateway,
        moments: MomentFeedGateway,
    ): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> ListIdleConnection(key) })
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
            conversationFeed = conversations,
            momentFeed = moments,
        )
        vm.switchAccount(alice)
        return vm
    }

    /** Holds selected calls (by call index) until the test releases them. */
    private class ControllableConversationFeed : ConversationFeedGateway {
        private val next = AtomicInteger()
        private val gates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val replies = ConcurrentHashMap<Int, ApiResult<Paged<ConversationListPage>>>()
        private val returns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        var callCount: Int = 0
            private set

        fun hold(index: Int) {
            gates[index] = CompletableDeferred()
        }

        fun respond(index: Int, result: ApiResult<Paged<ConversationListPage>>) {
            replies[index] = result
        }

        fun release(index: Int) {
            gates[index]?.complete(Unit)
        }

        fun returned(index: Int): CompletableDeferred<Unit> =
            returns.computeIfAbsent(index) { CompletableDeferred() }

        override suspend fun conversations(
            baseUrl: String,
            token: String,
            cursor: String?,
        ): ApiResult<Paged<ConversationListPage>> {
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

    private class ControllableMomentFeed : MomentFeedGateway {
        private val next = AtomicInteger()
        private val gates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val replies = ConcurrentHashMap<Int, ApiResult<Paged<MomentListPage>>>()
        private val returns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        var callCount: Int = 0
            private set

        fun hold(index: Int) {
            gates[index] = CompletableDeferred()
        }

        fun respond(index: Int, result: ApiResult<Paged<MomentListPage>>) {
            replies[index] = result
        }

        fun release(index: Int) {
            gates[index]?.complete(Unit)
        }

        fun returned(index: Int): CompletableDeferred<Unit> =
            returns.computeIfAbsent(index) { CompletableDeferred() }

        override suspend fun moments(
            baseUrl: String,
            token: String,
            cursor: String?,
        ): ApiResult<Paged<MomentListPage>> {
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

private class ListIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
