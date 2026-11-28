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
import openchat.client.android.data.ProfileDraft
import openchat.client.android.data.ProfileGateway
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.Source
import openchat.contracts.model.UpdateAccountProfileRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-372: persisting the profile is account state. A save started under one
 * account must not write its result into the account signed in afterwards: no
 * foreign profile, no cleared draft, no forced navigation, no banner.
 */
class ProfileSubmitStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C1C1C1C1C1C1C1C1C"), "Bob", "bob")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late save from the previous account does not overwrite the new account or clear its draft`(): Unit =
        runBlocking {
            val profiles = ControllableProfileFeed()
            profiles.holdUpdate(0)
            profiles.respondUpdate(0, ApiResult.Success(profile(bob.key.accountId, "Alice-late")))
            val (vm, drafts) = viewModel(profiles)
            vm.openProfileEditor()
            vm.editDraft(ProfileDraft(displayName = "Alice-edit"))
            vm.submitProfile()
            withTimeout(5_000) { while (profiles.updateCount < 1) delay(10) }

            vm.switchAccount(bob)
            vm.openProfileEditor()
            vm.editDraft(ProfileDraft(displayName = "Bob-edit"))
            val before = vm.state.value.actionMessage

            profiles.releaseUpdate(0)
            withTimeout(5_000) { profiles.updateReturned(0).await() }
            delay(200)

            // Alice's save must not land in Bob's session, and Bob's draft stays.
            drafts.load()?.displayName shouldBe "Bob-edit"
            vm.state.value.screen shouldBe AppScreen.ProfileEdit
            (vm.state.value.profile as? UiState.Content)?.value?.displayName shouldBe null
            vm.state.value.actionMessage shouldBe before
            vm.state.value.submitting shouldBe false
        }

    @Test
    fun `a late save failure from the previous account does not raise a banner in the new account`(): Unit =
        runBlocking {
            val profiles = ControllableProfileFeed()
            profiles.holdUpdate(0)
            profiles.respondUpdate(0, ApiResult.Failure(ApiFailure.Server(500, "OCH-9001", "internal")))
            val (vm, _) = viewModel(profiles)
            vm.openProfileEditor()
            vm.editDraft(ProfileDraft(displayName = "Alice-edit"))
            vm.submitProfile()
            withTimeout(5_000) { while (profiles.updateCount < 1) delay(10) }

            vm.switchAccount(bob)
            vm.openProfileEditor()
            vm.editDraft(ProfileDraft(displayName = "Bob-edit"))
            val before = vm.state.value.actionMessage

            profiles.releaseUpdate(0)
            withTimeout(5_000) { profiles.updateReturned(0).await() }
            delay(200)

            vm.state.value.actionMessage shouldBe before
            vm.state.value.screen shouldBe AppScreen.ProfileEdit
        }

    @Test
    fun `a save that finishes after leaving the editor does not rewrite the screen`(): Unit = runBlocking {
        val profiles = ControllableProfileFeed()
        profiles.holdUpdate(0)
        profiles.respondUpdate(0, ApiResult.Success(profile(alice.key.accountId, "Alice-late")))
        val (vm, _) = viewModel(profiles)
        vm.openProfileEditor()
        vm.editDraft(ProfileDraft(displayName = "Alice-edit"))
        vm.submitProfile()
        withTimeout(5_000) { while (profiles.updateCount < 1) delay(10) }

        vm.discardDraft()
        vm.state.value.screen shouldBe AppScreen.Profile

        profiles.releaseUpdate(0)
        withTimeout(5_000) { profiles.updateReturned(0).await() }
        delay(200)

        vm.state.value.screen shouldBe AppScreen.Profile
        (vm.state.value.profile as? UiState.Content)?.value?.displayName shouldBe null
        vm.state.value.submitting shouldBe false
    }

    @Test
    fun `a save under the same account still applies`(): Unit = runBlocking {
        val profiles = ControllableProfileFeed()
        profiles.respondUpdate(0, ApiResult.Success(profile(alice.key.accountId, "Alice-v2")))
        val (vm, _) = viewModel(profiles)
        vm.openProfileEditor()
        vm.editDraft(ProfileDraft(displayName = "Alice-edit"))
        vm.submitProfile()
        withTimeout(5_000) {
            while ((vm.state.value.profile as? UiState.Content)?.value?.displayName != "Alice-v2") delay(10)
        }

        vm.state.value.screen shouldBe AppScreen.Profile
        vm.state.value.submitting shouldBe false
        val message = vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Content<String>>()
        message.value shouldBe "资料已保存"
    }

    @Test
    fun `an account switch releases the profile save guard for the next account`(): Unit =
        runBlocking {
            val profiles = ControllableProfileFeed()
            profiles.holdUpdate(0)
            profiles.respondUpdate(0, ApiResult.Success(profile(alice.key.accountId, "Alice-late")))
            profiles.respondUpdate(1, ApiResult.Success(profile(bob.key.accountId, "Bob-saved")))
            val (vm, _) = viewModel(profiles)
            vm.openProfileEditor()
            vm.editDraft(ProfileDraft(displayName = "Alice-edit"))
            vm.submitProfile()
            withTimeout(5_000) { while (profiles.updateCount < 1) delay(10) }

            vm.switchAccount(bob)
            vm.openProfileEditor()
            vm.editDraft(ProfileDraft(displayName = "Bob-edit"))
            vm.submitProfile()

            // Bob's save must reach the gateway instead of being rejected as a
            // duplicate of Alice's abandoned in-flight save (D-A-380).
            withTimeout(5_000) { while (profiles.updateCount < 2) delay(10) }
            withTimeout(5_000) {
                while ((vm.state.value.profile as? UiState.Content)?.value?.displayName != "Bob-saved") delay(10)
            }

            // Alice's late response must not revive her guard or her result.
            profiles.releaseUpdate(0)
            withTimeout(5_000) { profiles.updateReturned(0).await() }
            delay(200)

            (vm.state.value.profile as? UiState.Content)?.value?.displayName shouldBe "Bob-saved"
            vm.state.value.screen shouldBe AppScreen.Profile
            vm.state.value.submitting shouldBe false
        }

    @Test
    fun `a late save from the previous account does not release the new account's save guard`(): Unit =
        runBlocking {
            val profiles = ControllableProfileFeed()
            profiles.holdUpdate(0)
            profiles.holdUpdate(1)
            profiles.respondUpdate(0, ApiResult.Success(profile(alice.key.accountId, "Alice-late")))
            profiles.respondUpdate(1, ApiResult.Success(profile(bob.key.accountId, "Bob-saved")))
            val (vm, _) = viewModel(profiles)
            vm.openProfileEditor()
            vm.editDraft(ProfileDraft(displayName = "Alice-edit"))
            vm.submitProfile()
            withTimeout(5_000) { while (profiles.updateCount < 1) delay(10) }

            vm.switchAccount(bob)
            vm.openProfileEditor()
            vm.editDraft(ProfileDraft(displayName = "Bob-edit"))
            vm.submitProfile()
            withTimeout(5_000) { while (profiles.updateCount < 2) delay(10) }

            profiles.releaseUpdate(0)
            withTimeout(5_000) { profiles.updateReturned(0).await() }

            // Bob's save is still in flight: Alice's stale finally must not
            // unlock the guard and let a second Bob submit through (D-A-380).
            vm.submitProfile()
            delay(100)
            profiles.updateCount shouldBe 2
            val message = vm.state.value.actionMessage.shouldBeInstanceOf<UiState.Failure>()
            message.message shouldBe "提交进行中，请勿重复提交"

            profiles.releaseUpdate(1)
            withTimeout(5_000) { profiles.updateReturned(1).await() }
            delay(200)
            (vm.state.value.profile as? UiState.Content)?.value?.displayName shouldBe "Bob-saved"
        }

    private fun profile(accountId: String, displayName: String) = AccountProfileView(
        accountId = accountId,
        displayName = displayName,
        profileVersion = 1L,
        source = Source.APP,
        createdAt = "2026-11-28T00:00:00.000Z",
        updatedAt = "2026-11-28T00:00:00.000Z",
        rowVersion = 1L,
    )

    private fun viewModel(profiles: ProfileGateway): Pair<AppViewModel, DraftStore> {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> ProfileSubmitIdleConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))
        sessions.activate(bob.key)
        sessions.saveSession(StoredDeviceSession("s-bob", "bob-token", "r", "2027-01-01T00:00:00Z"))
        val drafts = DraftStore(scoped)
        val vm = AppViewModel(
            api = OpenchatApiClient(HttpClient(CIO)),
            sessions = sessions,
            registry = registry,
            drafts = drafts,
            credentials = AgentCredentialStore(scoped),
            network = object : NetworkMonitor {
                override fun isOnline(): Boolean = true
            },
            store = store,
            momentDrafts = MomentDraftStore(scoped),
            scope = scope,
            profileFeed = profiles,
        )
        vm.switchAccount(alice)
        return vm to drafts
    }

    /** Holds selected profile save calls (by update index) until released. */
    private class ControllableProfileFeed : ProfileGateway {
        private val next = AtomicInteger()
        private val updateNext = AtomicInteger()
        private val updateGates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        private val updateReplies = ConcurrentHashMap<Int, ApiResult<AccountProfileView>>()
        private val updateReturns = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        @Volatile
        var callCount: Int = 0
            private set

        @Volatile
        var updateCount: Int = 0
            private set

        fun holdUpdate(index: Int) {
            updateGates[index] = CompletableDeferred()
        }

        fun respondUpdate(index: Int, result: ApiResult<AccountProfileView>) {
            updateReplies[index] = result
        }

        fun releaseUpdate(index: Int) {
            updateGates[index]?.complete(Unit)
        }

        fun updateReturned(index: Int): CompletableDeferred<Unit> =
            updateReturns.computeIfAbsent(index) { CompletableDeferred() }

        override suspend fun profile(
            baseUrl: String,
            token: String,
        ): ApiResult<AccountProfileView> {
            val index = next.getAndIncrement()
            callCount = index + 1
            return ApiResult.Failure(ApiFailure.Server(500, "OCH-9001", "unexpected profile read"))
        }

        override suspend fun updateProfile(
            baseUrl: String,
            token: String,
            request: UpdateAccountProfileRequest,
            idempotencyKey: String,
        ): ApiResult<AccountProfileView> {
            val index = updateNext.getAndIncrement()
            updateCount = index + 1
            try {
                updateGates[index]?.await()
                return updateReplies.getValue(index)
            } finally {
                updateReturned(index).complete(Unit)
            }
        }
    }
}

private class ProfileSubmitIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
