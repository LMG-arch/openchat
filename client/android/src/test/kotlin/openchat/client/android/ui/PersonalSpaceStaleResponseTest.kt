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
import openchat.client.android.data.Paged
import openchat.client.android.data.PersonalSpaceGateway
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.MomentAudienceScope
import openchat.contracts.model.MomentListPage
import openchat.contracts.model.MomentView
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-366 (review handoff SUGGESTION-2): a personal-space page belongs to the
 * account that fetched it *and* to the target account the user had open. A slow
 * page from the previous account must not fill the next account's space, a late
 * failure must not poison it, and switching accounts must drop the target
 * context so "load more" cannot pair the new account's token with the old
 * target's account id.
 */
class PersonalSpaceStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C1C1C1C1C1C1C1C1C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late page from the previous account does not fill the new account`(): Unit = runBlocking {
        val spaces = ControllablePersonalSpaceFeed()
        spaces.hold(0)
        spaces.respond(0, success(momentPage(listOf(moment("alice-moment")), "cursor-a", true)))
        val vm = viewModel(spaces)

        vm.openPersonalSpace("target-x")
        withTimeout(5_000) { while (spaces.callCount < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

        spaces.release(0)
        withTimeout(5_000) { spaces.returned(0).await() }
        delay(200)

        vm.state.value.personalSpace shouldBe null
        vm.state.value.personalSpaceAccountId shouldBe null
        vm.state.value.personalSpaceCursor shouldBe null
        vm.state.value.personalSpaceHasMore shouldBe false
        vm.state.value.personalSpaceLoadingMore shouldBe false
    }

    @Test
    fun `a late failure from the previous account does not poison the new account`(): Unit = runBlocking {
        val spaces = ControllablePersonalSpaceFeed()
        spaces.hold(0)
        spaces.respond(0, ApiResult.Failure(ApiFailure.Server(500, "OCH-9001", "internal")))
        spaces.respond(1, success(momentPage(listOf(moment("bob-moment")), "cursor-b", false)))
        val vm = viewModel(spaces)

        vm.openPersonalSpace("target-x")
        withTimeout(5_000) { while (spaces.callCount < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }
        vm.openPersonalSpace("target-y")
        withTimeout(5_000) {
            while ((vm.state.value.personalSpace as? UiState.Content)?.value?.map { it.momentId } !=
                listOf("bob-moment")
            ) delay(10)
        }

        spaces.release(0)
        withTimeout(5_000) { spaces.returned(0).await() }
        delay(200)

        val page = vm.state.value.personalSpace.shouldBeInstanceOf<UiState.Content<List<MomentView>>>()
        page.value.map { it.momentId } shouldBe listOf("bob-moment")
        vm.state.value.personalSpaceAccountId shouldBe "target-y"
    }

    @Test
    fun `switching accounts drops the target context so load-more cannot reuse it`(): Unit = runBlocking {
        val spaces = ControllablePersonalSpaceFeed()
        spaces.hold(0)
        spaces.respond(0, success(momentPage(listOf(moment("alice-moment")), "cursor-a", true)))
        val vm = viewModel(spaces)

        vm.openPersonalSpace("target-x")
        withTimeout(5_000) { while (spaces.callCount < 1) delay(10) }
        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

        vm.state.value.personalSpaceAccountId shouldBe null
        // With no target left, load-more must not issue a request at all.
        vm.loadPersonalSpace(loadMore = true)
        delay(200)
        spaces.callCount shouldBe 1

        spaces.release(0)
        withTimeout(5_000) { spaces.returned(0).await() }
        delay(200)
        vm.state.value.personalSpace shouldBe null
    }

    @Test
    fun `normal personal-space pages still apply and load-more merges`(): Unit = runBlocking {
        val spaces = ControllablePersonalSpaceFeed()
        spaces.respond(0, success(momentPage(listOf(moment("m-1")), "cursor-1", true)))
        spaces.respond(1, success(momentPage(listOf(moment("m-2")), "cursor-2", false)))
        val vm = viewModel(spaces)

        vm.openPersonalSpace("target-x")
        withTimeout(5_000) {
            while ((vm.state.value.personalSpace as? UiState.Content)?.value?.map { it.momentId } !=
                listOf("m-1")
            ) delay(10)
        }
        vm.state.value.personalSpaceAccountId shouldBe "target-x"
        vm.state.value.personalSpaceCursor shouldBe "cursor-1"
        vm.state.value.personalSpaceHasMore shouldBe true

        vm.loadPersonalSpace(loadMore = true)
        withTimeout(5_000) {
            while ((vm.state.value.personalSpace as? UiState.Content)?.value?.map { it.momentId }?.toSet() !=
                setOf("m-1", "m-2")
            ) delay(10)
        }
        vm.state.value.personalSpaceCursor shouldBe "cursor-2"
        vm.state.value.personalSpaceHasMore shouldBe false
        vm.state.value.personalSpaceLoadingMore shouldBe false
    }

    private fun moment(id: String) = MomentView(
        momentId = id,
        authorAccountId = "target-x",
        content = "hello",
        audienceScope = MomentAudienceScope.SELF_ONLY,
        audienceVersion = 1,
        createdAt = "2026-11-28T00:00:00.000Z",
        updatedAt = "2026-11-28T00:00:00.000Z",
    )

    private fun momentPage(
        items: List<MomentView>,
        cursor: String?,
        hasMore: Boolean,
    ) = Paged(value = MomentListPage(items = items), nextCursor = cursor, hasMore = hasMore)

    private fun success(
        value: Paged<MomentListPage>,
    ): ApiResult<Paged<MomentListPage>> = ApiResult.Success(value)

    private fun viewModel(spaces: PersonalSpaceGateway): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> PersonalSpaceIdleConnection(key) })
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
            personalSpaceFeed = spaces,
        )
        vm.switchAccount(alice)
        return vm
    }

    /** Holds selected calls (by call index) until the test releases them. */
    private class ControllablePersonalSpaceFeed : PersonalSpaceGateway {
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

        override suspend fun personalSpace(
            baseUrl: String,
            token: String,
            accountId: String,
            cursor: String?,
            limit: Int,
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

private class PersonalSpaceIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
