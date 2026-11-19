package openchat.client.android.data

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import openchat.contracts.model.ConversationListPage
import openchat.contracts.model.ErrorBody
import openchat.contracts.model.MessageHistoryPage
import org.junit.jupiter.api.Test

class ApiEnvelopeTest {
    private val json = Json { ignoreUnknownKeys = true }

    private val conversationEnvelope = """
        {
          "data": {
            "items": [
              {
                "conversation_id": "conv-1",
                "type": "direct",
                "counterpart_account_id": "acc-2",
                "unread_count": 3,
                "created_at": "2026-11-19T00:00:00.000Z"
              }
            ]
          },
          "meta": { "next_cursor": "cursor-2", "has_more": true },
          "error": null
        }
    """.trimIndent()

    @Test
    fun `unwraps the data segment and reads paging meta`() {
        val parsed = ApiEnvelope.decode(
            conversationEnvelope,
            json,
            ConversationListPage.serializer(),
        ).shouldBeInstanceOf<EnvelopeResult.Ok<ConversationListPage>>()

        parsed.value.items.single().conversationId shouldBe "conv-1"
        parsed.value.items.single().unreadCount shouldBe 3L
        parsed.meta.nextCursor shouldBe "cursor-2"
        parsed.meta.hasMore shouldBe true
    }

    @Test
    fun `absent meta means no next page instead of a guess`() {
        val raw = """{"data":{"items":[]}}"""
        val parsed = ApiEnvelope.decode(raw, json, ConversationListPage.serializer())
            .shouldBeInstanceOf<EnvelopeResult.Ok<ConversationListPage>>()
        parsed.meta.nextCursor.shouldBeNull()
        parsed.meta.hasMore shouldBe false
    }

    @Test
    fun `message history keeps read position and unread count from data`() {
        val raw = """
            {
              "data": {
                "items": [
                  {
                    "message_id": "m-1",
                    "conversation_id": "conv-1",
                    "sender_account_id": "acc-2",
                    "type": "text",
                    "content": "hello",
                    "server_seq": 7,
                    "status": "sent",
                    "source": "agent",
                    "created_at": "2026-11-19T00:00:00.000Z"
                  }
                ],
                "unread_count": 1
              },
              "meta": { "has_more": false }
            }
        """.trimIndent()
        val parsed = ApiEnvelope.decode(raw, json, MessageHistoryPage.serializer())
            .shouldBeInstanceOf<EnvelopeResult.Ok<MessageHistoryPage>>()
        parsed.value.items.single().content shouldBe "hello"
        parsed.value.readPosition.shouldBeNull()
        parsed.value.unreadCount shouldBe 1L
        parsed.meta.hasMore shouldBe false
    }

    @Test
    fun `unwrapped payload stays readable for the server metadata surface`() {
        val raw = """{"items":[]}"""
        ApiEnvelope.decode(raw, json, ConversationListPage.serializer())
            .shouldBeInstanceOf<EnvelopeResult.Ok<ConversationListPage>>()
    }

    @Test
    fun `an error envelope is not decoded as an empty resource`() {
        val raw = """{"data":null,"error":{"code":"OCH-1007","message":"bad"}}"""
        val parsed = ApiEnvelope.decode(raw, json, ConversationListPage.serializer())
        parsed.shouldBeInstanceOf<EnvelopeResult.Invalid>()
    }

    @Test
    fun `malformed body is an explicit decode failure`() {
        ApiEnvelope.decode("not-json", json, ConversationListPage.serializer())
            .shouldBeInstanceOf<EnvelopeResult.Invalid>()
        ApiEnvelope.decode("[]", json, ConversationListPage.serializer())
            .shouldBeInstanceOf<EnvelopeResult.Invalid>()
    }

    @Test
    fun `error body is read from the envelope error segment`() {
        val raw = """
            {"data":null,"error":{"code":"OCH-1007","message":"bad seq","retryable":false,
            "doc_url":"https://docs.example/errors/OCH-1007"}}
        """.trimIndent()
        val body = ApiEnvelope.errorBody(raw, json, ErrorBody.serializer())
        body?.code shouldBe "OCH-1007"
        body?.message shouldBe "bad seq"
    }

    @Test
    fun `bare error body is still tolerated`() {
        val raw = """
            {"code":"OCH-1001","message":"unauthorized","retryable":false,
            "doc_url":"https://docs.example/errors/OCH-1001"}
        """.trimIndent()
        val body = ApiEnvelope.errorBody(raw, json, ErrorBody.serializer())
        body?.code shouldBe "OCH-1001"
    }
}
