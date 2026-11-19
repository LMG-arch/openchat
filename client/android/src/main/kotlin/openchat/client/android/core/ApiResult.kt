package openchat.client.android.core

/**
 * Result of one registered API call. Failure variants are deliberately closed:
 * a status or error code the client does not know about must surface as a
 * visible [ApiFailure.Server] failure, never as silent success.
 */
sealed interface ApiResult<out T> {
    data class Success<T>(val value: T, val status: Int = 200) : ApiResult<T>
    data class Failure(val error: ApiFailure) : ApiResult<Nothing>
}

sealed interface ApiFailure {
    val message: String

    /** Connection refused, DNS failure, timeout, TLS failure. */
    data class Network(override val message: String) : ApiFailure

    /** HTTP 401: missing / expired device session. */
    data class Unauthorized(override val message: String, val code: String? = null) : ApiFailure

    /** HTTP 403: authenticated but not permitted (blocked, wrong owner, ...). */
    data class Forbidden(override val message: String, val code: String? = null) : ApiFailure

    /** HTTP 409 / 412 / 422 ...: version gate, conflict, validation. */
    data class VersionIncompatible(override val message: String, val code: String) : ApiFailure

    /** Any other non-2xx response carrying a whitelisted OCH error code. */
    data class Server(
        val status: Int,
        val code: String,
        override val message: String,
        val retryable: Boolean = false,
    ) : ApiFailure

    /** Response body could not be decoded into the contract shape. */
    data class Decode(override val message: String) : ApiFailure
}

/** Marker used when an operation is blocked locally (for example duplicate submit). */
class DuplicateSubmitBlocked : IllegalStateException("another submit is already in flight")
