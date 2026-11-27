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
import openchat.client.android.data.GroupGateway
import openchat.client.android.data.InMemoryKeyValueStore
import openchat.client.android.data.LiveConnection
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.GroupConversationType
import openchat.contracts.model.GroupCreateRequest
import openchat.contracts.model.GroupInviteAcceptRequest
import openchat.contracts.model.GroupInviteRequest
import openchat.contracts.model.GroupListPage
import openchat.contracts.model.GroupMemberList
import openchat.contracts.model.GroupMemberStatus
import openchat.contracts.model.GroupMemberView
import openchat.contracts.model.GroupRenameRequest
import openchat.contracts.model.GroupRole
import openchat.contracts.model.GroupRoleChangeRequest
import openchat.contracts.model.GroupStatus
import openchat.contracts.model.GroupView
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-369: group list and detail belong to one account, and the detail page
 * belongs to one group. A late read or mutation from the previous account, an
 * older read, or a result for a group the user has since left must never write
 * into the group UI they are looking at now.
 */
class GroupStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C1C1C1C1C1C1C1C1C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `an older group detail read does not overwrite the newer group`(): Unit = runBlocking {
        val actions = ControllableGroupActions()
        actions.details.hold(0)
        actions.details.respond(0, ApiResult.Success(group("g-a")))
        actions.details.respond(1, ApiResult.Success(group("g-b")))
        actions.members.respond(0, ApiResult.Success(membersOf()))
        val vm = viewModel(actions)

        vm.loadGroupDetail("g-a")
        withTimeout(5_000) { while (actions.details.callCount < 1) delay(10) }
        vm.openGroup(group("g-b"))
        withTimeout(5_000) {
            while ((vm.state.value.openedGroup as? UiState.Content)?.value?.conversationId != "g-b" ||
                vm.state.value.groupMembers is UiState.Loading
            ) delay(10)
        }

        actions.details.release(0)
        withTimeout(5_000) { actions.details.returned(0).await() }
        delay(200)

        val opened = vm.state.value.openedGroup.shouldBeInstanceOf<UiState.Content<GroupView>>()
        opened.value.conversationId shouldBe "g-b"
        val members = vm.state.value.groupMembers.shouldBeInstanceOf<UiState.Content<List<GroupMemberView>>>()
        members.value.map { it.accountId } shouldBe listOf(alice.key.accountId)
    }

    @Test
    fun `a late group list from the previous account does not fill the new account`(): Unit = runBlocking {
        val actions = ControllableGroupActions()
        actions.list.hold(0)
        actions.list.respond(0, ApiResult.Success(GroupListPage(listOf(group("g-a")))))
        val vm = viewModel(actions)

        vm.loadGroups()
        withTimeout(5_000) { while (actions.list.callCount < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

        actions.list.release(0)
        withTimeout(5_000) { actions.list.returned(0).await() }
        delay(200)

        vm.state.value.groups shouldBe null
    }

    @Test
    fun `a late group detail from the previous account does not fill the new account`(): Unit = runBlocking {
        val actions = ControllableGroupActions()
        actions.details.hold(0)
        actions.details.respond(0, ApiResult.Success(group("g-a")))
        val vm = viewModel(actions)

        vm.openGroup(group("g-a"))
        withTimeout(5_000) { while (actions.details.callCount < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

        actions.details.release(0)
        withTimeout(5_000) { actions.details.returned(0).await() }
        delay(200)

        vm.state.value.openedGroup shouldBe null
        vm.state.value.groupMembers shouldBe null
    }

    @Test
    fun `a late group mutation from the previous account does not banner the new account`(): Unit = runBlocking {
        val actions = ControllableGroupActions()
        actions.details.respond(0, ApiResult.Success(group("g-a")))
        actions.members.respond(0, ApiResult.Success(membersOf()))
        actions.renames.hold(0)
        actions.renames.respond(0, ApiResult.Success(group("g-a").copy(name = "改过的群名")))
        val vm = viewModel(actions)

        vm.openGroup(group("g-a"))
        withTimeout(5_000) {
            while (vm.state.value.groupMembers is UiState.Loading) delay(10)
        }
        vm.onGroupRenameDraftChange("改过的群名")
        vm.renameOpenedGroup()
        withTimeout(5_000) { while (actions.renames.callCount < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

        actions.renames.release(0)
        withTimeout(5_000) { actions.renames.returned(0).await() }
        delay(200)

        vm.state.value.openedGroup shouldBe null
        vm.state.value.groupAction shouldBe null
        vm.state.value.groupBusy shouldBe false
    }

    @Test
    fun `a stale mutation for a group already left does not close the newly opened group`(): Unit = runBlocking {
        val actions = ControllableGroupActions()
        actions.details.respond(0, ApiResult.Success(group("g-a")))
        actions.details.respond(1, ApiResult.Success(group("g-b")))
        actions.members.respond(0, ApiResult.Success(membersOf()))
        actions.members.respond(1, ApiResult.Success(membersOf()))
        actions.renames.hold(0)
        actions.renames.respond(0, ApiResult.Success(group("g-a").copy(name = "改过的群名")))
        val vm = viewModel(actions)

        vm.openGroup(group("g-a"))
        withTimeout(5_000) { while (vm.state.value.groupMembers is UiState.Loading) delay(10) }
        vm.onGroupRenameDraftChange("改过的群名")
        vm.renameOpenedGroup()
        withTimeout(5_000) { while (actions.renames.callCount < 1) delay(10) }

        vm.openGroup(group("g-b"))
        withTimeout(5_000) {
            while ((vm.state.value.openedGroup as? UiState.Content)?.value?.conversationId != "g-b" ||
                vm.state.value.groupMembers is UiState.Loading
            ) delay(10)
        }

        actions.renames.release(0)
        withTimeout(5_000) { actions.renames.returned(0).await() }
        delay(200)

        val opened = vm.state.value.openedGroup.shouldBeInstanceOf<UiState.Content<GroupView>>()
        opened.value.conversationId shouldBe "g-b"
        vm.state.value.groupAction shouldBe null
        vm.state.value.groupBusy shouldBe false
    }

    @Test
    fun `normal group list detail create and rename still apply`(): Unit = runBlocking {
        val actions = ControllableGroupActions()
        actions.list.respond(0, ApiResult.Success(GroupListPage(listOf(group("g-a")))))
        actions.list.respond(
            1,
            ApiResult.Success(GroupListPage(listOf(group("g-a"), group("g-new")))),
        )
        actions.details.respond(0, ApiResult.Success(group("g-a")))
        actions.members.respond(0, ApiResult.Success(membersOf()))
        actions.creates.respond(0, ApiResult.Success(group("g-new")))
        actions.renames.respond(0, ApiResult.Success(group("g-a").copy(name = "改过的群名")))
        val vm = viewModel(actions)

        vm.loadGroups()
        withTimeout(5_000) {
            while ((vm.state.value.groups as? UiState.Content)?.value?.map { it.conversationId } != listOf("g-a")) {
                delay(10)
            }
        }

        vm.openGroup(group("g-a"))
        withTimeout(5_000) {
            while (vm.state.value.groupMembers is UiState.Loading) delay(10)
        }
        vm.onGroupRenameDraftChange("改过的群名")
        vm.renameOpenedGroup()
        withTimeout(5_000) {
            while ((vm.state.value.openedGroup as? UiState.Content)?.value?.name != "改过的群名") delay(10)
        }

        vm.onGroupNewNameChange("新群")
        vm.createGroup()
        withTimeout(5_000) {
            while ((vm.state.value.groups as? UiState.Content)?.value?.map { it.conversationId }
                    ?.contains("g-new") != true
            ) delay(10)
        }
    }

    private fun group(id: String, name: String = "群$id") = GroupView(
        conversationId = id,
        type = GroupConversationType.GROUP,
        name = name,
        createdBy = "alice",
        status = GroupStatus.ACTIVE,
        activeMemberCount = 1L,
        lastSeq = 1L,
        createdAt = "2026-11-28T00:00:00.000Z",
    )

    private fun membersOf(): GroupMemberList = GroupMemberList(
        items = listOf(
            GroupMemberView(
                accountId = alice.key.accountId,
                role = GroupRole.OWNER,
                status = GroupMemberStatus.ACTIVE,
                joinedAt = "2026-11-28T00:00:00.000Z",
            ),
        ),
        activeMemberCount = 1L,
    )

    private fun viewModel(actions: GroupGateway): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(
            scoped,
            registry,
            connectionFactory = { key, _, _ -> GroupIdleConnection(key) },
        )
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
            groupActions = actions,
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

    private class ControllableGroupActions : GroupGateway {
        val list = Calls<ApiResult<GroupListPage>>()
        val details = Calls<ApiResult<GroupView>>()
        val members = Calls<ApiResult<GroupMemberList>>()
        val creates = Calls<ApiResult<GroupView>>()
        val accepts = Calls<ApiResult<GroupMemberView>>()
        val renames = Calls<ApiResult<GroupView>>()
        val invites = Calls<ApiResult<GroupMemberView>>()
        val roles = Calls<ApiResult<GroupMemberView>>()
        val removes = Calls<ApiResult<JsonElement>>()
        val leaves = Calls<ApiResult<GroupMemberView>>()
        val dissolves = Calls<ApiResult<JsonElement>>()

        override suspend fun groups(
            baseUrl: String,
            token: String,
        ): ApiResult<GroupListPage> = list.reply()

        override suspend fun group(
            baseUrl: String,
            token: String,
            conversationId: String,
        ): ApiResult<GroupView> = details.reply()

        override suspend fun groupMembers(
            baseUrl: String,
            token: String,
            conversationId: String,
            includeInactive: Boolean,
        ): ApiResult<GroupMemberList> = members.reply()

        override suspend fun createGroup(
            baseUrl: String,
            token: String,
            request: GroupCreateRequest,
            idempotencyKey: String,
        ): ApiResult<GroupView> = creates.reply()

        override suspend fun acceptGroupInvite(
            baseUrl: String,
            token: String,
            conversationId: String,
            request: GroupInviteAcceptRequest,
            idempotencyKey: String,
        ): ApiResult<GroupMemberView> = accepts.reply()

        override suspend fun renameGroup(
            baseUrl: String,
            token: String,
            conversationId: String,
            request: GroupRenameRequest,
            idempotencyKey: String,
        ): ApiResult<GroupView> = renames.reply()

        override suspend fun inviteGroupMember(
            baseUrl: String,
            token: String,
            conversationId: String,
            request: GroupInviteRequest,
            idempotencyKey: String,
        ): ApiResult<GroupMemberView> = invites.reply()

        override suspend fun changeGroupMemberRole(
            baseUrl: String,
            token: String,
            conversationId: String,
            accountId: String,
            request: GroupRoleChangeRequest,
            idempotencyKey: String,
        ): ApiResult<GroupMemberView> = roles.reply()

        override suspend fun removeGroupMember(
            baseUrl: String,
            token: String,
            conversationId: String,
            accountId: String,
            idempotencyKey: String,
        ): ApiResult<JsonElement> = removes.reply()

        override suspend fun leaveGroup(
            baseUrl: String,
            token: String,
            conversationId: String,
            idempotencyKey: String,
        ): ApiResult<GroupMemberView> = leaves.reply()

        override suspend fun dissolveGroup(
            baseUrl: String,
            token: String,
            conversationId: String,
            idempotencyKey: String,
        ): ApiResult<JsonElement> = dissolves.reply()
    }
}

private class GroupIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
