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
import openchat.client.android.data.MessageSendGateway
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Paged
import openchat.client.android.data.Registry
import openchat.client.android.data.ServerAccountKey
import openchat.client.android.data.ServerProfile
import openchat.client.android.data.SessionController
import openchat.client.android.data.StoredDeviceSession
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.MessageHistoryPage
import openchat.contracts.model.MessageStatus
import openchat.contracts.model.MessageView
import openchat.contracts.model.ReadPosition
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-368: a send result belongs to the account and conversation it was
 * started for. Leaving the chat, or switching account, drops the pending row;
 * a late result from that old context must not clear the new chat's `sending`
 * flag or show a delivery banner in it.
 */
class MessageSendStaleResponseTest {
    private val server = ServerProfile("01H8ZY0A1A0A0A0A0A0A0A0A0A", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B1B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C1C1C1C1C1C1C1C1C1C"), "Bob", "bob")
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
    fun `a late success from the previous conversation does not end the new chat's send`(): Unit = runBlocking {
        val sender = ControllableSendGateway()
        sender.hold("conv-1", 0)
        sender.respond("conv-1", 0, ApiResult.Success(message("srv-a", "conv-1")))
        sender.hold("conv-2", 0)
        sender.respond("conv-2", 0, ApiResult.Success(message("srv-b", "conv-2")))
        val vm = viewModel(sender)

        vm.openChat(conversationA)
        vm.editChatDraft("hello a")
        vm.sendMessage()
        withTimeout(5_000) { while (sender.callCount("conv-1") < 1) delay(10) }

        vm.openChat(conversationB)
        vm.editChatDraft("hello b")
        vm.sendMessage()
        withTimeout(5_000) { while (sender.callCount("conv-2") < 1) delay(10) }
        vm.state.value.sending shouldBe true

        sender.release("conv-1", 0)
        withTimeout(5_000) { sender.returned("conv-1", 0).await() }
        delay(200)

        // The stale success must not clear B's in-flight send or show A's banner.
        vm.state.value.sending shouldBe true
        vm.state.value.chatAction shouldBe null
        vm.state.value.outgoing.single().delivery shouldBe OutgoingDelivery.SENDING

        sender.release("conv-2", 0)
        withTimeout(5_000) { sender.returned("conv-2", 0).await() }
        withTimeout(5_000) { while (vm.state.value.sending) delay(10) }
        vm.state.value.outgoing.single().delivery shouldBe OutgoingDelivery.ACCEPTED
        vm.state.value.outgoing.single().serverMessageId shouldBe "srv-b"
        vm.state.value.chatAction.shouldBeInstanceOf<UiState.Content<String>>()
    }

    @Test
    fun `a late failure from the previous account does not show a banner in the new account`(): Unit = runBlocking {
        val sender = ControllableSendGateway()
        sender.hold("conv-1", 0)
        sender.respond("conv-1", 0, ApiResult.Failure(ApiFailure.Network("stale failure")))
        val vm = viewModel(sender)

        vm.openChat(conversationA)
        vm.editChatDraft("hello a")
        vm.sendMessage()
        withTimeout(5_000) { while (sender.callCount("conv-1") < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

        sender.release("conv-1", 0)
        withTimeout(5_000) { sender.returned("conv-1", 0).await() }
        delay(200)

        vm.state.value.chatAction shouldBe null
        vm.state.value.outgoing shouldBe emptyList()
        vm.state.value.sending shouldBe false
    }

    @Test
    fun `a late success from the previous account does not touch the new account`(): Unit = runBlocking {
        val sender = ControllableSendGateway()
        sender.hold("conv-1", 0)
        sender.respond("conv-1", 0, ApiResult.Success(message("srv-a", "conv-1")))
        val vm = viewModel(sender)

        vm.openChat(conversationA)
        vm.editChatDraft("hello a")
        vm.sendMessage()
        withTimeout(5_000) { while (sender.callCount("conv-1") < 1) delay(10) }

        vm.switchAccount(bob)
        withTimeout(5_000) { while (vm.state.value.activeAccount?.key != bob.key) delay(10) }

        sender.release("conv-1", 0)
        withTimeout(5_000) { sender.returned("conv-1", 0).await() }
        delay(200)

        vm.state.value.chatAction shouldBe null
        vm.state.value.outgoing shouldBe emptyList()
        vm.state.value.sending shouldBe false
    }

    @Test
    fun `the normal send path still confirms and reports failure in the open chat`(): Unit = runBlocking {
        val sender = ControllableSendGateway()
        sender.respond("conv-1", 0, ApiResult.Success(message("srv-1", "conv-1")))
        sender.respond("conv-1", 1, ApiResult.Failure(ApiFailure.Network("offline")))
        val vm = viewModel(sender)

        vm.openChat(conversationA)
        vm.editChatDraft("hello")
        vm.sendMessage()
        withTimeout(5_000) { while (vm.state.value.sending) delay(10) }

        val accepted = vm.state.value.outgoing.single()
        accepted.delivery shouldBe OutgoingDelivery.ACCEPTED
        accepted.serverMessageId shouldBe "srv-1"
        vm.state.value.chatAction.shouldBeInstanceOf<UiState.Content<String>>()

        vm.editChatDraft("again")
        vm.sendMessage()
        withTimeout(5_000) { while (vm.state.value.outgoing.size < 2) delay(10) }
        withTimeout(5_000) {
            while (vm.state.value.outgoing.none { it.delivery == OutgoingDelivery.FAILED }) delay(10)
        }
        vm.state.value.sending shouldBe false
        vm.state.value.chatAction.shouldBeInstanceOf<UiState.Offline>()
    }

    private fun message(id: String, conversationId: String) = MessageView(
        messageId = id,
        conversationId = conversationId,
        senderAccountId = "acc-1",
        type = "text",
        content = "hello",
        serverSeq = 1,
        status = MessageStatus.SENT,
        createdAt = "2026-11-20T00:00:00.000Z",
    )

    private fun viewModel(sender: MessageSendGateway): AppViewModel {
        val store = InMemoryKeyValueStore()
        val registry = Registry(store)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val scoped = AccountScopedStore(store)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> SendIdleConnection(key) })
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
            messageHistory = EmptyHistoryGateway,
            messageSender = sender,
        )
        vm.switchAccount(alice)
        return vm
    }

    private object EmptyHistoryGateway : MessageHistoryGateway {
        override suspend fun page(
            baseUrl: String,
            token: String,
            conversationId: String,
            cursor: String?,
        ): ApiResult<Paged<MessageHistoryPage>> =
            ApiResult.Success(Paged(MessageHistoryPage(items = emptyList(), unreadCount = 0)))

        override suspend fun markRead(
            baseUrl: String,
            token: String,
            conversationId: String,
            lastReadSeq: Long,
            idempotencyKey: String,
        ): ApiResult<ReadPosition> = ApiResult.Success(
            ReadPosition(
                conversationId = conversationId,
                accountId = "acc-1",
                lastReadSeq = lastReadSeq,
                serverSeq = lastReadSeq + 1_000,
                updatedAt = "2026-11-20T00:00:01.000Z",
            ),
        )
    }

    /** Holds each (conversation, call index) until released; records completions. */
    private class ControllableSendGateway : MessageSendGateway {
        private val next = ConcurrentHashMap<String, AtomicInteger>()
        private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val replies = ConcurrentHashMap<String, ApiResult<MessageView>>()
        private val returns = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        fun hold(conversationId: String, index: Int) {
            gates[key(conversationId, index)] = CompletableDeferred()
        }

        fun respond(conversationId: String, index: Int, result: ApiResult<MessageView>) {
            replies[key(conversationId, index)] = result
        }

        fun release(conversationId: String, index: Int) {
            gates[key(conversationId, index)]?.complete(Unit)
        }

        fun returned(conversationId: String, index: Int): CompletableDeferred<Unit> =
            returns.computeIfAbsent(key(conversationId, index)) { CompletableDeferred() }

        fun callCount(conversationId: String): Int = calls.count { it == conversationId }

        override suspend fun sendMessage(
            baseUrl: String,
            token: String,
            conversationId: String,
            request: ConversationSendMessageRequest,
            idempotencyKey: String,
        ): ApiResult<MessageView> {
            calls += conversationId
            val index = next.computeIfAbsent(conversationId) { AtomicInteger() }.getAndIncrement()
            val key = key(conversationId, index)
            try {
                gates[key]?.await()
                return replies[key] ?: ApiResult.Success(message(conversationId, index))
            } finally {
                returned(conversationId, index).complete(Unit)
            }
        }

        private fun key(conversationId: String, index: Int) = "$conversationId#$index"

        private fun message(conversationId: String, index: Int) = MessageView(
            messageId = "srv-$conversationId-$index",
            conversationId = conversationId,
            senderAccountId = "acc-1",
            type = "text",
            content = "hello",
            serverSeq = index.toLong(),
            status = MessageStatus.SENT,
            createdAt = "2026-11-20T00:00:00.000Z",
        )
    }
}

private class SendIdleConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
