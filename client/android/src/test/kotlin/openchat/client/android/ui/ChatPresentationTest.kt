package openchat.client.android.ui

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaType
import openchat.contracts.model.MessageMediaRefView
import openchat.contracts.model.MessageStatus
import openchat.contracts.model.MessageView
import openchat.contracts.model.Source
import org.junit.jupiter.api.Test

class ChatPresentationTest {
    private fun message(
        id: String,
        seq: Long,
        sender: String = "acc-2",
        content: String = "hello",
        status: MessageStatus = MessageStatus.SENT,
        source: Source? = Source.APP,
        quoteSummary: String? = null,
    ) = MessageView(
        messageId = id,
        conversationId = "conv-1",
        senderAccountId = sender,
        type = "text",
        content = content,
        serverSeq = seq,
        status = status,
        source = source,
        quoteSummary = quoteSummary,
        createdAt = "2026-11-19T00:00:00.000Z",
    )

    private fun summary(id: String, unread: Long = 0) = ConversationSummary(
        conversationId = id,
        type = "direct",
        counterpartAccountId = "acc-$id",
        unreadCount = unread,
        createdAt = "2026-11-19T00:00:00.000Z",
    )

    @Test
    fun `every source has a distinct visible label including unknown`() {
        val labels = listOf(
            sourceLabel(Source.APP),
            sourceLabel(Source.AGENT),
            sourceLabel(Source.WEB),
            sourceLabel(Source.ADMIN),
            sourceLabel(null),
        )
        labels.toSet().size shouldBe 5
        labels.forEach { it.contains("来源") shouldBe true }
    }

    @Test
    fun `recalled message never renders its original text`() {
        val line = presentMessage(
            message("m-1", 1, content = "secret", status = MessageStatus.RECALLED),
            selfAccountId = "acc-1",
        )
        line.content shouldBe RECALLED_TEXT
        line.content.shouldNotContain("secret")
        line.recalled shouldBe true
    }

    @Test
    fun `own sent message shows platform acceptance not read state`() {
        val line = presentMessage(message("m-1", 1, sender = "acc-1"), selfAccountId = "acc-1")
        line.mine shouldBe true
        line.deliveryLabel shouldBe "已发送（平台已受理）"
        line.deliveryLabel!!.shouldNotContain("已读")
        line.deliveryLabel!!.shouldNotContain("已理解")
    }

    @Test
    fun `received message carries no delivery state`() {
        val line = presentMessage(message("m-1", 1, sender = "acc-2"), selfAccountId = "acc-1")
        line.mine shouldBe false
        line.deliveryLabel.shouldBeNull()
        line.sourceLabel shouldBe "来源：App"
    }

    @Test
    fun `delivery labels never imply the peer understood the message`() {
        OutgoingDelivery.entries.forEach { delivery ->
            val label = deliveryLabel(delivery)
            label.shouldNotContain("已读")
            label.shouldNotContain("已理解")
        }
        deliveryLabel(OutgoingDelivery.ACCEPTED) shouldBe "已发送（平台已受理）"
        deliveryLabel(OutgoingDelivery.SENDING) shouldBe "发送中…"
        deliveryLabel(OutgoingDelivery.FAILED) shouldBe "发送失败，可重试"
    }

    @Test
    fun `read position only moves forward`() {
        advanceReadPosition(null, 5) shouldBe 5L
        advanceReadPosition(5, 7) shouldBe 7L
        advanceReadPosition(7, 5) shouldBe 7L
        advanceReadPosition(7, null) shouldBe 7L
        advanceReadPosition(null, null).shouldBeNull()
    }

    @Test
    fun `history pages deduplicate and render oldest first`() {
        val merged = mergeHistory(
            current = listOf(message("m-2", 2), message("m-1", 1)),
            page = listOf(message("m-3", 3), message("m-2", 2)),
        )
        merged.map { it.messageId } shouldContainExactly listOf("m-1", "m-2", "m-3")
    }

    @Test
    fun `conversation pages keep server order without duplicates`() {
        val merged = mergeConversations(
            current = listOf(summary("a"), summary("b")),
            page = listOf(summary("b"), summary("c")),
        )
        merged.map { it.conversationId } shouldContainExactly listOf("a", "b", "c")
    }

    @Test
    fun `outgoing rows disappear once the server carries them`() {
        val confirmed = OutgoingMessage(
            localId = "local-1",
            conversationId = "conv-1",
            content = "sent",
            idempotencyKey = "k1",
            delivery = OutgoingDelivery.ACCEPTED,
            serverMessageId = "m-1",
        )
        val failed = OutgoingMessage(
            localId = "local-2",
            conversationId = "conv-1",
            content = "retry me",
            idempotencyKey = "k2",
            delivery = OutgoingDelivery.FAILED,
        )
        val other = confirmed.copy(localId = "local-3", conversationId = "conv-other")

        val lines = mergeOutgoing(
            messages = listOf(message("m-1", 1)),
            outgoing = listOf(confirmed, failed, other),
            selfAccountId = "acc-1",
            conversationId = "conv-1",
        )

        lines.map { it.messageId } shouldContainExactly listOf("m-1", "local-2")
        lines.last().deliveryLabel shouldBe "发送失败，可重试"
    }

    @Test
    fun `pending outgoing row renders when server history is empty`() {
        val pending = OutgoingMessage(
            localId = "local-1",
            conversationId = "conv-1",
            content = "first message",
            idempotencyKey = "k1",
            delivery = OutgoingDelivery.ACCEPTED,
        )
        val lines = mergeOutgoing(
            messages = emptyList(),
            outgoing = listOf(pending),
            selfAccountId = "acc-1",
            conversationId = "conv-1",
        )
        lines.map { it.messageId } shouldContainExactly listOf("local-1")
        lines.single().deliveryLabel shouldBe "已发送（平台已受理）"
    }

    @Test
    fun `received voice message keeps media kind and renders as voice`() {
        val line = presentMessage(
            message("m-v", 3, content = "").copy(
                type = "voice",
                media = MessageMediaRefView(
                    mediaId = "media-v",
                    mediaType = MediaType.VOICE,
                    format = MediaFormat.MP4,
                    byteSize = 1_024,
                    position = 0,
                    durationMs = 5_000,
                ),
            ),
            selfAccountId = "acc-1",
        )
        line.content shouldBe VOICE_PLACEHOLDER
        line.mediaId shouldBe "media-v"
        line.mediaKind shouldBe "voice"
    }

    @Test
    fun `pending outgoing voice row renders as playable voice not empty text`() {
        val lines = mergeOutgoing(
            messages = emptyList(),
            outgoing = listOf(
                OutgoingMessage(
                    localId = "local-v",
                    conversationId = "conv-1",
                    content = "",
                    idempotencyKey = "k-v",
                    delivery = OutgoingDelivery.SENDING,
                    mediaId = "media-v",
                    mediaKind = "voice",
                ),
            ),
            selfAccountId = "acc-1",
            conversationId = "conv-1",
        )
        lines.single().content shouldBe VOICE_PLACEHOLDER
        lines.single().mediaKind shouldBe "voice"
    }

    @Test
    fun `unread badge hides zero and caps large counts`() {
        unreadBadge(0).shouldBeNull()
        unreadBadge(-1).shouldBeNull()
        unreadBadge(3) shouldBe "3"
        unreadBadge(200) shouldBe "99+"
    }

    @Test
    fun `group messages preserve distinct senderAccountId for speaker attribution`() {
        val alice = presentMessage(message("m-a", 1, sender = "acc-alice", content = "hi"), selfAccountId = "acc-self")
        val bob = presentMessage(message("m-b", 2, sender = "acc-bob", content = "hey"), selfAccountId = "acc-self")
        val self = presentMessage(message("m-s", 3, sender = "acc-self", content = "yo"), selfAccountId = "acc-self")

        alice.senderAccountId shouldBe "acc-alice"
        alice.mine shouldBe false
        bob.senderAccountId shouldBe "acc-bob"
        bob.mine shouldBe false
        self.senderAccountId shouldBe "acc-self"
        self.mine shouldBe true
    }

    @Test
    fun `future timestamp does not format as just now`() {
        val future = java.time.Instant.now().plusSeconds(3600 * 48).toString()
        formatRelativeTime(future).shouldNotContain("刚刚")
    }
}
