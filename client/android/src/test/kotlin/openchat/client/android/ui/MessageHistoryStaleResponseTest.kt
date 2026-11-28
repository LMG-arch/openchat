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
import openchat.client.android.data.MessageHistoryGateway
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Paged
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.MessageHistoryPage
import openchat.contracts.model.MessageStatus
import openchat.contracts.model.MessageView
import openchat.contracts.model.ReadPosition
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * D-A-361: a message-history page belongs to the conversation it was requested
 * for. Opening another conversation while a page (or its read confirmation) is
 * still in flight must not let the old response rewrite the new chat's history,
 * paging cursor or read position.
 */
class MessageHistoryStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "acc-bob"), "Bob", "bob")
    private val conversationA = ConversationSummary(
        conversationId = "conv-1",
        type = "direct",
        counterpartAccountId = "acc-2",
        unreadCount = 0,
        createdAt = "2026-11-20T00:00:00.000Z",
    )
    private val conversationB = conversationA.copy(conversationId = "conv-2")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a late page from the previous conversation does not replace the open chat`(): Unit = runBlocking {
        val gateway = ControllableHistoryGateway()
        gateway.hold("conv-1")
        gateway.respond(
            "conv-1",
            success(page("conv-1", listOf(message("a-1", "conv-1", 10)), cursor = "cursor-a", hasMore = true)),
        )
        gateway.respond(
            "conv-2",
            success(page("conv-2", listOf(message("b-1", "conv-2", 20)), cursor = "cursor-b", hasMore = false)),
        )
        val vm = viewModel(gateway)

        vm.openChat(conversationA)
        withTimeout(5_000) { while (!gateway.pageCalls.contains("conv-1")) delay(10) }
        vm.openChat(conversationB)
        withTimeout(5_000) { while (vm.state.value.messages !is UiState.Content) delay(10) }

        gateway.release("conv-1")
        withTimeout(5_000) { gateway.pageReturned("conv-1").await() }
        delay(200)

        // The stale page must not overwrite B's history or paging cursor.
        val messages = vm.state.value.messages.shouldBeInstanceOf<UiState.Content<List<MessageView>>>()
        messages.value.map { it.messageId } shouldBe listOf("b-1")
        vm.state.value.messageCursor shouldBe "cursor-b"
        vm.state.value.messageHasMore shouldBe false
        vm.state.value.chat?.conversationId shouldBe "conv-2"
        // A stale success must not even trigger a read confirmation for A.
        gateway.readCalls shouldBe listOf("conv-2")
    }

    @Test
    fun `a late failure from the previous conversation does not mark the open chat failed`(): Unit = runBlocking {
        val gateway = ControllableHistoryGateway()
        gateway.hold("conv-1")
        gateway.respond("conv-1", ApiResult.Failure(ApiFailure.Network("stale failure")))
        gateway.respond(
            "conv-2",
            success(page("conv-2", listOf(message("b-1", "conv-2", 20)), cursor = null, hasMore = false)),
        )
        val vm = viewModel(gateway)

        vm.openChat(conversationA)
        withTimeout(5_000) { while (!gateway.pageCalls.contains("conv-1")) delay(10) }
        vm.openChat(conversationB)
        withTimeout(5_000) { while (vm.state.value.messages !is UiState.Content) delay(10) }

        gateway.release("conv-1")
        withTimeout(5_000) { gateway.pageReturned("conv-1").await() }
        delay(200)

        val messages = vm.state.value.messages.shouldBeInstanceOf<UiState.Content<List<MessageView>>>()
        messages.value.map { it.messageId } shouldBe listOf("b-1")
    }

    @Test
    fun `a late read confirmation from the previous conversation does not move the open chat cursor`(): Unit = runBlocking {
        val gateway = ControllableHistoryGateway()
        gateway.holdRead("conv-1")
        gateway.respond(
            "conv-1",
            success(page("conv-1", listOf(message("a-1", "conv-1", 50)), cursor = null, hasMore = false)),
        )
        gateway.respond(
            "conv-2",
            success(page("conv-2", listOf(message("b-1", "conv-2", 10)), cursor = null, hasMore = false)),
        )
        val vm = viewModel(gateway)

        vm.openChat(conversationA)
        // A's page settles immediately, but its read confirmation is held.
        withTimeout(5_000) { while (!gateway.readCalls.contains("conv-1")) delay(10) }
        vm.state.value.chatReadSeq shouldBe 50L

        vm.openChat(conversationB)
        withTimeout(5_000) { while (vm.state.value.chatReadSeq != 10L) delay(10) }

        gateway.releaseRead("conv-1")
        withTimeout(5_000) { gateway.readReturned("conv-1").await() }
        delay(200)

        // Without the guard advanceReadPosition(10, 50) would jump B to 50.
        vm.state.value.chat?.conversationId shouldBe "conv-2"
        vm.state.value.chatReadSeq shouldBe 10L
    }

    @Test
    fun `a late read confirmation from the previous account does not move the new account cursor`(): Unit = runBlocking {
        val gateway = ControllableHistoryGateway()
        // Two accounts on the same server and in the same conversation (a group
        // chat): the conversation id alone cannot prove who confirmed the read.
        gateway.holdRead("conv-1")
        gateway.holdRead("conv-1")
        gateway.respond(
            "conv-1",
            success(page("conv-1", listOf(message("a-1", "conv-1", 100)), cursor = null, hasMore = false)),
        )
        gateway.respond(
            "conv-1",
            success(page("conv-1", listOf(message("b-1", "conv-1", 10)), cursor = null, hasMore = false)),
        )
        val vm = viewModel(gateway, withBob = true)
        val unread = conversationA.copy(unreadCount = 1)

        vm.openChat(unread)
        withTimeout(5_000) { while (!gateway.readCalls.contains("conv-1")) delay(10) }
        vm.state.value.chatReadSeq shouldBe 100L

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }
        vm.openChat(unread)
        withTimeout(5_000) { while (vm.state.value.chatReadSeq != 10L) delay(10) }
        // Bob's own confirmation is still held, so his row keeps its unread count.
        vm.state.value.chat?.readPosition shouldBe null
        vm.state.value.chat?.unreadCount shouldBe 1

        // Alice's confirmation for the same conversation arrives after the switch.
        gateway.releaseRead("conv-1")
        delay(300)

        vm.state.value.activeAccount?.key shouldBe bob.key
        vm.state.value.chatReadSeq shouldBe 10L
        vm.state.value.chat?.unreadCount shouldBe 1
        vm.state.value.chat?.readPosition shouldBe null

        gateway.releaseRead("conv-1")
        delay(50)
    }

    @Test
    fun `the normal page and read confirmation still apply to the open chat`(): Unit = runBlocking {
        val gateway = ControllableHistoryGateway()
        gateway.respond(
            "conv-1",
            success(page("conv-1", listOf(message("a-1", "conv-1", 10)), cursor = "cursor-a", hasMore = true)),
        )
        val vm = viewModel(gateway)

        vm.openChat(conversationA)
        withTimeout(5_000) { while (vm.state.value.chatReadSeq != 10L) delay(10) }

        val messages = vm.state.value.messages.shouldBeInstanceOf<UiState.Content<List<MessageView>>>()
        messages.value.map { it.messageId } shouldBe listOf("a-1")
        vm.state.value.messageCursor shouldBe "cursor-a"
        vm.state.value.messageHasMore shouldBe true
        gateway.pageCalls shouldBe listOf("conv-1")
        gateway.readCalls shouldBe listOf("conv-1")
    }

    private fun page(
        conversationId: String,
        items: List<MessageView>,
        cursor: String?,
        hasMore: Boolean,
    ) = Paged(
        value = MessageHistoryPage(items = items, unreadCount = 0),
        nextCursor = cursor,
        hasMore = hasMore,
    )

    private fun success(value: Paged<MessageHistoryPage>): ApiResult<Paged<MessageHistoryPage>> =
        ApiResult.Success(value)

    private fun message(id: String, conversationId: String, seq: Long) = MessageView(
        messageId = id,
        conversationId = conversationId,
        senderAccountId = "acc-2",
        type = "text",
        content = "hello",
        serverSeq = seq,
        status = MessageStatus.SENT,
        createdAt = "2026-11-20T00:00:00.000Z",
    )

    private fun viewModel(history: MessageHistoryGateway, withBob: Boolean = false): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        if (withBob) registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> IdleConnection(key) })
        sessions.activate(alice.key)
        sessions.saveSession(StoredDeviceSession("s-alice", "alice-token", "r", "2027-01-01T00:00:00Z"))
        if (withBob) {
            sessions.activate(bob.key)
            sessions.saveSession(StoredDeviceSession("s-bob", "bob-token", "r", "2027-01-01T00:00:00Z"))
            sessions.activate(alice.key)
        }
        (history as? ControllableHistoryGateway)?.accountIdsByToken = buildMap {
            put("alice-token", alice.key.accountId)
            if (withBob) put("bob-token", bob.key.accountId)
        }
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
            messageHistory = history,
        )
        // The state's active account is populated by a switch, not by building
        // the session controller; without it context() refuses any message call.
        vm.switchAccount(alice)
        return vm
    }

    /** Holds selected conversations' pages / read calls until the test releases them. */
    private class ControllableHistoryGateway : MessageHistoryGateway {
        val pageCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val readCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        // Each holdRead queues one gate for the next markRead call; a call takes
        // the first queued gate and keeps it in heldReadGates until releaseRead.
        private val readGates = ConcurrentHashMap<String, MutableList<CompletableDeferred<Unit>>>()
        private val heldReadGates = ConcurrentHashMap<String, MutableList<CompletableDeferred<Unit>>>()
        private val pages = ConcurrentHashMap<String, MutableList<ApiResult<Paged<MessageHistoryPage>>>>()
        private val pageReturns = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val readReturns = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        /** Token -> account id; a confirmation must name the account that sent it. */
        @Volatile var accountIdsByToken: Map<String, String> = emptyMap()

        fun hold(conversationId: String) {
            gates[conversationId] = CompletableDeferred()
        }

        fun holdRead(conversationId: String) {
            synchronized(readGates) {
                readGates.getOrPut(conversationId) { mutableListOf() } += CompletableDeferred()
            }
        }

        fun respond(conversationId: String, result: ApiResult<Paged<MessageHistoryPage>>) {
            synchronized(pages) {
                pages.getOrPut(conversationId) { mutableListOf() } += result
            }
        }

        fun release(conversationId: String) {
            gates[conversationId]?.complete(Unit)
        }

        fun releaseRead(conversationId: String) {
            synchronized(heldReadGates) {
                heldReadGates[conversationId]?.removeFirstOrNull()?.complete(Unit)
            }
        }

        fun pageReturned(conversationId: String): CompletableDeferred<Unit> =
            pageReturns.computeIfAbsent(conversationId) { CompletableDeferred() }

        fun readReturned(conversationId: String): CompletableDeferred<Unit> =
            readReturns.computeIfAbsent(conversationId) { CompletableDeferred() }

        override suspend fun page(
            baseUrl: String,
            token: String,
            conversationId: String,
            cursor: String?,
        ): ApiResult<Paged<MessageHistoryPage>> {
            pageCalls += conversationId
            try {
                gates[conversationId]?.await()
                val queued = synchronized(pages) {
                    pages[conversationId]?.removeFirstOrNull()
                }
                return queued
                    ?: ApiResult.Success(Paged(MessageHistoryPage(items = emptyList(), unreadCount = 0)))
            } finally {
                pageReturned(conversationId).complete(Unit)
            }
        }

        override suspend fun markRead(
            baseUrl: String,
            token: String,
            conversationId: String,
            lastReadSeq: Long,
            idempotencyKey: String,
        ): ApiResult<ReadPosition> {
            readCalls += conversationId
            val gate = synchronized(readGates) {
                readGates[conversationId]?.removeFirstOrNull()
            }
            if (gate != null) {
                synchronized(heldReadGates) {
                    heldReadGates.getOrPut(conversationId) { mutableListOf() } += gate
                }
            }
            try {
                gate?.await()
                return ApiResult.Success(
                    ReadPosition(
                        conversationId = conversationId,
                        accountId = accountIdsByToken[token] ?: "acc-1",
                        lastReadSeq = lastReadSeq,
                        serverSeq = lastReadSeq + 1_000,
                        updatedAt = "2026-11-20T00:00:01.000Z",
                    ),
                )
            } finally {
                readReturned(conversationId).complete(Unit)
            }
        }
    }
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
