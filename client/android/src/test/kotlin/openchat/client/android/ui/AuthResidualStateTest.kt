package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import openchat.client.android.core.ApiResult
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AccountSummary
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.AuthGateway
import openchat.client.android.data.ConversationFeedGateway
import openchat.client.android.data.DraftStore
import openchat.client.android.data.HttpConversationFeedGateway
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Paged
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.ConversationListPage
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-505 (code review SUGGESTION-1).
 *
 * `auth` is account-level UI state: after a successful login it holds
 * `UiState.Content(AccountSummary)`, and `AuthScreen` renders it through
 * `MessageBanner`, which prints the data-class `toString()`. Sign-out and
 * account switch used to clear every other account-level field but leave
 * `auth` behind, so the login page of a shared device displayed the previous
 * account's key, display name and username.
 */
class AuthResidualStateTest {
    private val server = ServerProfile(
        "0190a000-0000-7000-8000-00000000000a",
        "本地",
        "http://127.0.0.1:1",
    )
    private val aliceKey = ServerAccountKey(server.serverId, "0190a000-0000-7000-8000-0000000000a1")
    private val bobKey = ServerAccountKey(server.serverId, "0190a000-0000-7000-8000-0000000000b1")
    private val bob = AccountSummary(bobKey, "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `signing out clears the login banner of the previous account`(): Unit = runBlocking {
        val vm = viewModel()
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.signOut()

        vm.state.value.auth shouldBe null
        vm.state.value.screen shouldBe AppScreen.Auth
    }

    @Test
    fun `switching accounts clears the login banner of the previous account`(): Unit = runBlocking {
        val vm = viewModel()
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.switchAccount(bob)

        vm.state.value.auth shouldBe null
        vm.state.value.screen shouldBe AppScreen.Home
    }

    @Test
    fun `signing out clears group drafts and the inactive-member filter`(): Unit = runBlocking {
        // D-A-507: group-form drafts are account-level text. The group list clears its
        // loaded data on switch but used to keep the previous account's typed group
        // name / member ids / invite id and its inactive-member filter.
        val vm = viewModel()
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.onGroupNewNameChange("前账号群名")
        vm.onGroupNewMembersChange("alice-id, bob-id")
        vm.onGroupJoinDraftChange("conv-previous")
        vm.toggleGroupInactive()
        vm.state.value.groupIncludeInactive shouldBe true

        vm.signOut()

        vm.state.value.groupNewNameDraft shouldBe ""
        vm.state.value.groupNewMembersDraft shouldBe ""
        vm.state.value.groupJoinDraft shouldBe ""
        vm.state.value.groupIncludeInactive shouldBe false
    }

    @Test
    fun `switching accounts clears the previous list paging context`(): Unit = runBlocking {
        // D-A-507: the visible lists were cleared but their cursor / has-more /
        // in-flight flag were not. A dropped page (token bumped by the switch) left
        // `conversationsLoadingMore` stuck true, and the previous cursor could page
        // the next account before its first refresh answered.
        val vm = viewModel(conversationFeed = FirstPageThenHangFeed())
        vm.selectServer(server)
        vm.login("alice", "pw")
        awaitAuthContent(vm)

        vm.openConversations()
        withTimeout(5_000) { while (vm.state.value.conversationCursor == null) delay(10) }
        vm.state.value.conversationHasMore shouldBe true
        vm.loadConversations(loadMore = true)
        withTimeout(5_000) { while (!vm.state.value.conversationsLoadingMore) delay(10) }

        vm.switchAccount(bob)

        vm.state.value.conversationCursor shouldBe null
        vm.state.value.conversationHasMore shouldBe false
        vm.state.value.conversationsLoadingMore shouldBe false
    }

    private suspend fun awaitAuthContent(vm: AppViewModel) {
        withTimeout(5_000) { while (vm.state.value.auth !is UiState.Content) delay(10) }
        vm.state.value.auth.shouldBeInstanceOf<UiState.Content<AccountSummary>>()
    }

    private fun viewModel(conversationFeed: ConversationFeedGateway? = null): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(AccountSummary(aliceKey, "Alice", "alice"))
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, _, _ -> IdleConnection(key) },
        )
        // Bob must have a readable stored session so the switch really lands home.
        sessions.activate(bobKey)
        sessions.saveSession(
            StoredDeviceSession(
                "session-bob",
                "token-bob",
                "refresh-bob",
                "2030-01-01T00:00:00Z",
            ),
        )
        val api = OpenchatApiClient(HttpClient(CIO))
        return AppViewModel(
            api = api,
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
            auth = SucceedingAuth(),
            conversationFeed = conversationFeed ?: HttpConversationFeedGateway(api),
        )
    }

    /** Serves one page with a server cursor, then holds the more-page open (D-A-507). */
    private class FirstPageThenHangFeed : ConversationFeedGateway {
        private val calls = AtomicInteger()

        override suspend fun conversations(
            baseUrl: String,
            token: String,
            cursor: String?,
        ): ApiResult<Paged<ConversationListPage>> =
            if (calls.getAndIncrement() == 0) {
                ApiResult.Success(
                    Paged(
                        value = ConversationListPage(items = emptyList()),
                        nextCursor = "cursor-alice",
                        hasMore = true,
                    ),
                )
            } else {
                awaitCancellation()
            }
    }

    private class SucceedingAuth : AuthGateway {
        override suspend fun login(
            baseUrl: String,
            request: HumanLoginRequest,
        ): ApiResult<HumanLoginView> = ApiResult.Success(
            HumanLoginView(
                accountId = "0190a000-0000-7000-8000-0000000000a1",
                sessionId = "session-alice",
                accessToken = "token-alice",
                refreshToken = "refresh-alice",
                expiresAt = "2030-01-01T00:00:00Z",
            ),
        )

        override suspend fun register(
            baseUrl: String,
            request: HumanRegistrationRequest,
            idempotencyKey: String,
        ): ApiResult<AccountRegistrationView> = error("register is not used in this test")
    }

    private class IdleConnection(override val key: ServerAccountKey) : LiveConnection {
        override var isOpen: Boolean = false
            private set

        override fun open() {
            isOpen = true
        }

        override fun close() {
            isOpen = false
        }
    }
}