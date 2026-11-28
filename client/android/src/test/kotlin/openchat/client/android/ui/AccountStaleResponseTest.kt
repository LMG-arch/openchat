package openchat.client.android.ui

import io.kotest.matchers.shouldBe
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
import openchat.client.android.account.DeletionFlowState
import openchat.client.android.account.PresenceChoice
import openchat.client.android.core.ApiResult
import openchat.client.android.core.UiState
import openchat.client.android.data.AccountGateway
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
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.AccountDeletionRequest
import openchat.contracts.model.AccountDeletionView
import openchat.contracts.model.AccountStatusView
import openchat.contracts.model.DeletionConfirmationIssued
import openchat.contracts.model.DeletionStatus
import openchat.contracts.model.PresenceState
import openchat.contracts.model.Source
import openchat.contracts.model.UpdateAccountStatusRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-371: presence and deletion are account state. A read or mutation that
 * was started for the account the user has since left must never write its
 * result into the account now signed in.
 */
class AccountStaleResponseTest {
    private val server = ServerProfile("srv-1", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "acc-alice"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "acc-bob"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late presence read from the previous account does not fill the new account`(): Unit =
        runBlocking {
            val actions = ControllableAccountActions()
            actions.statuses.hold(0)
            actions.statuses.respond(0, ApiResult.Success(status("acc-alice", PresenceState.ONLINE)))
            actions.statuses.respond(1, ApiResult.Success(status("acc-bob", PresenceState.INVISIBLE)))
            val vm = viewModel(actions)

            vm.openAccountStatus()
            withTimeout(5_000) { while (actions.statuses.callCount < 1) delay(10) }

            vm.switchAccount(bob)
            withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

            vm.openAccountStatus()
            withTimeout(5_000) {
                while ((vm.state.value.accountStatus as? UiState.Content)?.value?.accountId != "acc-bob") delay(10)
            }

            actions.statuses.release(0)
            withTimeout(5_000) { actions.statuses.returned(0).await() }
            delay(200)

            val shown = (vm.state.value.accountStatus as? UiState.Content)?.value
            shown?.accountId shouldBe "acc-bob"
            shown?.status shouldBe PresenceState.INVISIBLE
        }

    @Test
    fun `a late presence mutation from the previous account does not banner the new account`(): Unit =
        runBlocking {
            val actions = ControllableAccountActions()
            actions.statuses.respond(0, ApiResult.Success(status("acc-alice", PresenceState.ONLINE)))
            actions.statuses.respond(1, ApiResult.Success(status("acc-bob", PresenceState.OFFLINE)))
            actions.updates.hold(0)
            actions.updates.respond(0, ApiResult.Success(status("acc-alice", PresenceState.INVISIBLE)))
            val vm = viewModel(actions)

            vm.openAccountStatus()
            withTimeout(5_000) {
                while ((vm.state.value.accountStatus as? UiState.Content)?.value?.accountId != "acc-alice") delay(10)
            }
            vm.setPresence(PresenceChoice.INVISIBLE)
            withTimeout(5_000) { while (actions.updates.callCount < 1) delay(10) }

            vm.switchAccount(bob)
            withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }
            vm.openAccountStatus()
            withTimeout(5_000) {
                while ((vm.state.value.accountStatus as? UiState.Content)?.value?.accountId != "acc-bob") delay(10)
            }

            actions.updates.release(0)
            withTimeout(5_000) { actions.updates.returned(0).await() }
            delay(200)

            val shown = (vm.state.value.accountStatus as? UiState.Content)?.value
            shown?.accountId shouldBe "acc-bob"
            shown?.status shouldBe PresenceState.OFFLINE
            vm.state.value.accountStatusBusy shouldBe false
        }

    @Test
    fun `a late deletion read from the previous account does not fill the new account`(): Unit =
        runBlocking {
            val actions = ControllableAccountActions()
            actions.deletions.hold(0)
            actions.deletions.respond(0, ApiResult.Success(cooling("Alice")))
            actions.deletions.respond(1, ApiResult.Success(none()))
            val vm = viewModel(actions)

            vm.openAccountDeletion()
            withTimeout(5_000) { while (actions.deletions.callCount < 1) delay(10) }

            vm.switchAccount(bob)
            withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

            vm.openAccountDeletion()
            withTimeout(5_000) {
                while ((vm.state.value.accountDeletion as? UiState.Content)?.value?.status != DeletionStatus.NONE) delay(10)
            }

            actions.deletions.release(0)
            withTimeout(5_000) { actions.deletions.returned(0).await() }
            delay(200)

            (vm.state.value.accountDeletion as? UiState.Content)?.value?.status shouldBe DeletionStatus.NONE
            vm.state.value.deletionFlow shouldBe DeletionFlowState.Idle
        }

    @Test
    fun `normal presence and deletion reads still apply`(): Unit = runBlocking {
        val actions = ControllableAccountActions()
        actions.statuses.respond(0, ApiResult.Success(status("acc-alice", PresenceState.ONLINE)))
        actions.deletions.respond(0, ApiResult.Success(cooling("Alice")))
        val vm = viewModel(actions)

        vm.openAccountStatus()
        withTimeout(5_000) {
            while ((vm.state.value.accountStatus as? UiState.Content)?.value?.accountId != "acc-alice") delay(10)
        }
        vm.openAccountDeletion()
        withTimeout(5_000) {
            while ((vm.state.value.accountDeletion as? UiState.Content)?.value?.status != DeletionStatus.COOLING) delay(10)
        }

        vm.state.value.deletionFlow shouldBe DeletionFlowState.Cooling(600L, "2026-11-28T00:10:00.000Z")
    }

    private fun status(accountId: String, state: PresenceState) = AccountStatusView(
        accountId = accountId,
        status = state,
        visible = state == PresenceState.ONLINE,
        source = Source.APP,
        changedAt = "2026-11-28T00:00:00.000Z",
    )

    private fun none() = AccountDeletionView(
        status = DeletionStatus.NONE,
        irreversibleNotice = "注销后不可恢复",
    )

    private fun cooling(accountId: String) = AccountDeletionView(
        status = DeletionStatus.COOLING,
        startedAt = "2026-11-28T00:00:00.000Z",
        cooldownEndsAt = "2026-11-28T00:10:00.000Z",
        cooldownSeconds = 600,
        remainingSeconds = 600,
        irreversibleNotice = "注销后不可恢复（$accountId）",
    )

    private fun viewModel(actions: AccountGateway): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> AccountIdleConnection(key) })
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
            accountActions = actions,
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

    private class ControllableAccountActions : AccountGateway {
        val statuses = Calls<ApiResult<AccountStatusView>>()
        val updates = Calls<ApiResult<AccountStatusView>>()
        val deletions = Calls<ApiResult<AccountDeletionView>>()
        val confirmations = Calls<ApiResult<DeletionConfirmationIssued>>()
        val requests = Calls<ApiResult<AccountDeletionView>>()
        val cancels = Calls<ApiResult<AccountDeletionView>>()

        override suspend fun accountStatus(baseUrl: String, token: String): ApiResult<AccountStatusView> =
            statuses.reply()

        override suspend fun updateAccountStatus(
            baseUrl: String,
            token: String,
            request: UpdateAccountStatusRequest,
            idempotencyKey: String,
        ): ApiResult<AccountStatusView> = updates.reply()

        override suspend fun accountDeletion(baseUrl: String, token: String): ApiResult<AccountDeletionView> =
            deletions.reply()

        override suspend fun requestDeletionConfirmation(
            baseUrl: String,
            token: String,
            idempotencyKey: String,
        ): ApiResult<DeletionConfirmationIssued> = confirmations.reply()

        override suspend fun requestAccountDeletion(
            baseUrl: String,
            token: String,
            request: AccountDeletionRequest,
            idempotencyKey: String,
        ): ApiResult<AccountDeletionView> = requests.reply()

        override suspend fun cancelAccountDeletion(
            baseUrl: String,
            token: String,
            idempotencyKey: String,
        ): ApiResult<AccountDeletionView> = cancels.reply()
    }
}

private class AccountIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
