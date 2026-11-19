package openchat.client.android.data

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import openchat.contracts.model.ErrorBody

/**
 * Paging metadata carried in the envelope's `meta` segment (manual 2.4).
 * Absent fields mean "no more pages", never a fabricated cursor.
 */
data class PageMeta(
    val nextCursor: String? = null,
    val hasMore: Boolean = false,
)

sealed interface EnvelopeResult<out T> {
    data class Ok<T>(val value: T, val meta: PageMeta) : EnvelopeResult<T>
    data class Invalid(val reason: String) : EnvelopeResult<Nothing>
}

/**
 * The server wraps every response in `{ "data": ..., "meta": ..., "error": ... }`
 * (`ServerRoutes.respondEnvelope`). Decoding the resource object directly from
 * the response body always failed on a real server; this codec unwraps the
 * `data` segment and reads paging cursors from `meta`.
 *
 * The `data` fallback keeps the server-metadata surface (which is not wrapped)
 * working without a second client code path.
 */
object ApiEnvelope {
    fun <T> decode(
        raw: String,
        json: Json,
        deserializer: DeserializationStrategy<T>,
    ): EnvelopeResult<T> {
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
            ?: return EnvelopeResult.Invalid("response is not valid JSON")
        val obj = root as? JsonObject
            ?: return EnvelopeResult.Invalid("response is not a JSON object")
        val hasData = obj.containsKey("data")
        if (!hasData && obj["error"] is JsonObject) {
            return EnvelopeResult.Invalid("response carries an error instead of data")
        }
        val data: JsonElement = if (hasData) obj.getValue("data") else root
        val value = runCatching { json.decodeFromJsonElement(deserializer, data) }.getOrElse {
            return EnvelopeResult.Invalid(it.message ?: "unexpected response shape")
        }
        return EnvelopeResult.Ok(value, meta(root))
    }

    fun meta(root: JsonElement): PageMeta {
        val metaObject = (root as? JsonObject)?.get("meta") as? JsonObject
            ?: return PageMeta()
        val cursor = (metaObject["next_cursor"] as? JsonPrimitive)?.contentOrNull
        val hasMore = (metaObject["has_more"] as? JsonPrimitive)?.booleanOrNull ?: false
        return PageMeta(nextCursor = cursor, hasMore = hasMore)
    }

    /**
     * Error bodies live in the envelope's `error` segment; a bare error body is
     * still tolerated for non-enveloped surfaces.
     */
    fun errorBody(
        raw: String,
        json: Json,
        deserializer: DeserializationStrategy<ErrorBody>,
    ): ErrorBody? {
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return null
        val obj = root as? JsonObject ?: return null
        val candidate = (obj["error"] as? JsonObject) ?: obj
        return runCatching { json.decodeFromJsonElement(deserializer, candidate) }.getOrNull()
    }
}
