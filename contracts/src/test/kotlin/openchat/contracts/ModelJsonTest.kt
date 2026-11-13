package openchat.contracts

import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.error.OchErrorCode
import openchat.contracts.event.EventType
import openchat.contracts.model.EventEnvelope
import openchat.contracts.model.ResponseEnvelope
import openchat.contracts.model.Source
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import io.kotest.matchers.shouldBe

/**
 * Contract-level decoding guarantees (manual 2.9 / appendix D):
 * unknown optional fields never break decoding; required structure is enforced.
 */
class ModelJsonTest {

    private val envelopeJson = """
        {
          "event_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e",
          "event_type": "message.recalled",
          "event_version": 1,
          "server_id": "srv-local-01",
          "occurred_at": "2026-11-14T08:30:00.123Z",
          "server_cursor": 4212,
          "recipient_account_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4f",
          "actor_account_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d50",
          "source": "agent",
          "resource_type": "message",
          "resource_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d51",
          "signature": "sig-1f2e3d",
          "trace_id": "req-9c8b7a",
          "payload": {
            "recalled_by": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d50",
            "field_added_in_later_version": {"nested": true},
            "another_future_optional_field": 42
          }
        }
    """.trimIndent()

    @Test
    fun `event envelope decodes with unknown optional payload fields`() {
        // decoding throws -> test fails; unknown optional payload fields must not throw
        val envelope = OpenchatJson.decodeFromString<EventEnvelope>(envelopeJson)

        envelope.eventType shouldBe "message.recalled"
        envelope.serverCursor shouldBe 4212L
        envelope.source shouldBe Source.AGENT
        // unknown payload fields survive as open JSON (appendix D: payload only gains optional fields)
        val payload = envelope.payload!!.jsonObject
        payload.containsKey("field_added_in_later_version") shouldBe true
        payload.containsKey("another_future_optional_field") shouldBe true
        payload["another_future_optional_field"]!!.jsonPrimitive.content shouldBe "42"
    }

    @Test
    fun `event envelope with unknown top-level field decodes and is ignored`() {
        // Decoder-level tolerance (manual 2.9). Strict envelope-level rejection of
        // unknown fields is enforced by schema validation (tests/contract, Python).
        val mutated = envelopeJson.replaceFirst(
            "{",
            "{ \"unknown_top_level_field\": 1,"
        )
        val envelope = OpenchatJson.decodeFromString<EventEnvelope>(mutated)
        envelope.eventType shouldBe "message.recalled"
    }

    @Test
    fun `event envelope missing a required field is rejected`() {
        val broken = envelopeJson.replace("\"server_cursor\": 4212,", "")
        assertThrows(SerializationException::class.java) {
            OpenchatJson.decodeFromString<EventEnvelope>(broken)
        }
    }

    @Test
    fun `response envelope decodes with unknown optional meta field`() {
        val json = """
            {
              "data": {"items": [], "some_future_optional_field": "ignored"},
              "meta": {
                "request_id": "req-1",
                "api_version": "v1",
                "has_more": false,
                "meta_field_added_in_later_version": true
              },
              "error": null
            }
        """.trimIndent()
        val envelope = OpenchatJson.decodeFromString<ResponseEnvelope<JsonObject>>(json)
        (envelope.data!!.jsonObject["items"] as JsonArray).size shouldBe 0
        envelope.meta.requestId shouldBe "req-1"
        envelope.meta.apiVersion shouldBe "v1"
        envelope.meta.hasMore shouldBe false
        assertNull(envelope.error)
    }

    @Test
    fun `error code registry resolves registered OCH codes`() {
        val conflict = OchErrorCode.fromCode("OCH-4002")
        conflict?.httpStatus shouldBe 409
        conflict?.retryable shouldBe false
        OchErrorCode.fromCode("OCH-5001")?.retryable shouldBe true
        assertNull(OchErrorCode.fromCode("OCH-9999"))
    }

    @Test
    fun `event type registry covers appendix D groups`() {
        val recalled = EventType.fromId("message.recalled")
        recalled?.group shouldBe "message"
        recalled?.version shouldBe 1
        // full appendix D registry: count is part of the contract baseline (CK-12)
        EventType.entries.size shouldBe 66
        assertNull(EventType.fromId("not.registered"))
    }

    @Test
    fun `api version constants match the registered prefixes`() {
        ApiVersions.CONTRACT_VERSION shouldBe "0.1.0"
        ApiVersions.APP_V1 shouldBe "/api/app/v1"
        ApiVersions.AGENT_V1 shouldBe "/api/agent/v1"
        ApiVersions.WS_AGENT_V1 shouldBe "/ws/agent/v1"
        ApiVersions.EVENT_CONTRACT_VERSION shouldBe 1
    }
}
