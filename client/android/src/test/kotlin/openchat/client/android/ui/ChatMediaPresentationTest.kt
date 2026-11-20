package openchat.client.android.ui

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaType
import openchat.contracts.model.MessageMediaRefView
import openchat.contracts.model.MessageStatus
import openchat.contracts.model.MessageView
import openchat.contracts.model.Source
import org.junit.jupiter.api.Test

class ChatMediaPresentationTest {
    private val media = MessageMediaRefView(
        mediaId = "media-1",
        mediaType = MediaType.IMAGE,
        format = MediaFormat.JPEG,
        byteSize = 2048,
        position = 0,
    )

    private fun imageMessage(status: MessageStatus = MessageStatus.SENT) = MessageView(
        messageId = "m-1",
        conversationId = "conv-1",
        senderAccountId = "acc-1",
        type = "image",
        content = "",
        serverSeq = 7,
        status = status,
        media = media,
        source = Source.APP,
        createdAt = "2026-11-20T00:00:00.000Z",
    )

    @Test
    fun `a media-only message renders a visible placeholder and keeps its media id`() {
        val line = presentMessage(imageMessage(), selfAccountId = "acc-1")
        line.content shouldBe IMAGE_PLACEHOLDER
        line.mediaId shouldBe "media-1"
        line.mine shouldBe true
    }

    @Test
    fun `a recalled media message shows the recall text and never the original`() {
        val line = presentMessage(imageMessage(MessageStatus.RECALLED), selfAccountId = "acc-1")
        line.content shouldBe RECALLED_TEXT
        line.recalled shouldBe true
    }

    @Test
    fun `a pending local image row shows the placeholder with its delivery label`() {
        val lines = mergeOutgoing(
            messages = emptyList(),
            outgoing = listOf(
                OutgoingMessage(
                    localId = "local-1",
                    conversationId = "conv-1",
                    content = "",
                    idempotencyKey = "key-1",
                    delivery = OutgoingDelivery.ACCEPTED,
                    mediaId = "media-1",
                ),
            ),
            selfAccountId = "acc-1",
            conversationId = "conv-1",
        )
        lines.size shouldBe 1
        lines.single().content shouldBe IMAGE_PLACEHOLDER
        lines.single().mediaId shouldBe "media-1"
        lines.single().deliveryLabel shouldBe deliveryLabel(OutgoingDelivery.ACCEPTED)
        lines.single().quoteSummary.shouldBeNull()
    }
}
