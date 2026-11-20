package openchat.client.android.data

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.ConversationListPage
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.ErrorBody
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaUploadRequest
import openchat.contracts.model.MessageHistoryPage
import openchat.contracts.model.MessageView
import openchat.contracts.model.ReadPosition
import openchat.contracts.model.ReadPositionRequest
import openchat.contracts.model.RelationList
import openchat.contracts.model.RelationRequestCreateRequest
import openchat.contracts.model.RelationRequestView
import openchat.contracts.model.ServerMetadata
import openchat.contracts.model.UpdateAccountProfileRequest

/**
 * Decoded resource plus the envelope's paging metadata. [nextCursor] is the
 * server-issued keyset cursor; [hasMore] is set only by the server.
 */
data class Paged<T>(
    val value: T,
    val nextCursor: String? = null,
    val hasMore: Boolean = false,
)

/**
 * HTTP client for the app surface. Only routes registered in
 * `contracts/routes.allowlist.yaml` are called; every write carries a UUID v7
 * idempotency key and the contract version header.
 */
class OpenchatApiClient(
    private val http: HttpClient,
    private val apiVersion: String = CONTRACT_VERSION,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    suspend fun checkServer(baseUrl: String): ApiResult<ServerMetadata> =
        call(baseUrl, HttpMethod.Get, "/api/server/v1/metadata", token = null)

    suspend fun register(
        baseUrl: String,
        request: HumanRegistrationRequest,
        idempotencyKey: String,
    ): ApiResult<AccountRegistrationView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/auth/registrations",
            token = null,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(HumanRegistrationRequest.serializer(), request),
        )

    suspend fun login(baseUrl: String, request: HumanLoginRequest): ApiResult<HumanLoginView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/auth/sessions",
            token = null,
            idempotencyKey = openchat.client.android.core.UuidV7.newId(),
            body = json.encodeToString(HumanLoginRequest.serializer(), request),
        )

    suspend fun profile(baseUrl: String, accessToken: String): ApiResult<AccountProfileView> =
        call(baseUrl, HttpMethod.Get, "/api/app/v1/accounts/me/profile", accessToken)

    suspend fun updateProfile(
        baseUrl: String,
        accessToken: String,
        request: UpdateAccountProfileRequest,
        idempotencyKey: String,
    ): ApiResult<AccountProfileView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Patch,
            path = "/api/app/v1/accounts/me/profile",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(UpdateAccountProfileRequest.serializer(), request),
        )

    suspend fun createRelationRequest(
        baseUrl: String,
        accessToken: String,
        request: RelationRequestCreateRequest,
        idempotencyKey: String,
    ): ApiResult<RelationRequestView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/relations/requests",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(RelationRequestCreateRequest.serializer(), request),
        )

    suspend fun acceptRelationRequest(
        baseUrl: String,
        accessToken: String,
        requestId: String,
        idempotencyKey: String,
    ): ApiResult<RelationRequestView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/relations/requests/$requestId/acceptance",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    suspend fun relations(baseUrl: String, accessToken: String): ApiResult<RelationList> =
        call(baseUrl, HttpMethod.Get, "/api/app/v1/relations", accessToken)

    suspend fun sync(baseUrl: String, accessToken: String): ApiResult<JsonElement> =
        call(baseUrl, HttpMethod.Get, "/api/app/v1/sync", accessToken)

    // ---------------------------------------------------------------- conversations

    suspend fun conversations(
        baseUrl: String,
        accessToken: String,
        cursor: String? = null,
        limit: Int = DEFAULT_PAGE_SIZE,
    ): ApiResult<Paged<ConversationListPage>> =
        callEnvelope(
            baseUrl = baseUrl,
            method = HttpMethod.Get,
            path = "/api/app/v1/conversations",
            token = accessToken,
            query = mapOf("cursor" to cursor, "limit" to limit.toString()),
        )

    suspend fun messages(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        cursor: String? = null,
        limit: Int = DEFAULT_PAGE_SIZE,
    ): ApiResult<Paged<MessageHistoryPage>> =
        callEnvelope(
            baseUrl = baseUrl,
            method = HttpMethod.Get,
            path = "/api/app/v1/conversations/$conversationId/messages",
            token = accessToken,
            query = mapOf("cursor" to cursor, "limit" to limit.toString()),
        )

    suspend fun sendMessage(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        request: ConversationSendMessageRequest,
        idempotencyKey: String,
    ): ApiResult<MessageView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/conversations/$conversationId/messages",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(ConversationSendMessageRequest.serializer(), request),
        )

    suspend fun markRead(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        lastReadSeq: Long,
        idempotencyKey: String,
    ): ApiResult<ReadPosition> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Patch,
            path = "/api/app/v1/conversations/$conversationId/read_position",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(
                ReadPositionRequest.serializer(),
                ReadPositionRequest(lastReadSeq),
            ),
        )

    // ---------------------------------------------------------------- media

    /** FR-MED-004 step one: register an image asset and receive its media_id. */
    suspend fun requestMediaUpload(
        baseUrl: String,
        accessToken: String,
        request: MediaUploadRequest,
        idempotencyKey: String,
    ): ApiResult<MediaAssetView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/media/uploads",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(MediaUploadRequest.serializer(), request),
        )

    /** FR-MED-004 step two: post the raw bytes; server re-measures everything. */
    suspend fun uploadMediaContent(
        baseUrl: String,
        accessToken: String,
        mediaId: String,
        bytes: ByteArray,
        idempotencyKey: String,
    ): ApiResult<MediaAssetView> =
        when (
            val paged = callEnvelope<MediaAssetView>(
                baseUrl = baseUrl,
                method = HttpMethod.Post,
                path = "/api/app/v1/media/uploads/$mediaId/content",
                token = accessToken,
                idempotencyKey = idempotencyKey,
                rawBody = bytes,
            )
        ) {
            is ApiResult.Success -> ApiResult.Success(paged.value.value, paged.status)
            is ApiResult.Failure -> paged
        }

    /** Registered read route: media metadata (voice duration, type, status). */
    suspend fun getMedia(
        baseUrl: String,
        accessToken: String,
        mediaId: String,
    ): ApiResult<MediaAssetView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Get,
            path = "/api/app/v1/media/$mediaId",
            token = accessToken,
        )

    /**
     * Registered controlled read channel: raw media bytes. A received voice
     * message is played from these bytes; nothing about the local path leaks.
     */
    suspend fun downloadMediaContent(
        baseUrl: String,
        accessToken: String,
        mediaId: String,
    ): ApiResult<ByteArray> {
        val response = try {
            http.request(join(baseUrl, "/api/app/v1/media/$mediaId/content")) {
                method = HttpMethod.Get
                header(API_VERSION_HEADER, apiVersion)
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                accept(ContentType.Application.OctetStream)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return ApiResult.Failure(ApiFailure.Network(failure.message ?: "network unavailable"))
        }
        if (response.status.isSuccess()) {
            return try {
                ApiResult.Success(response.body<ByteArray>(), response.status.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ApiResult.Failure(ApiFailure.Decode(failure.message ?: "unexpected response shape"))
            }
        }
        return ApiResult.Failure(errorFrom(response))
    }

    private suspend inline fun <reified T> call(
        baseUrl: String,
        method: HttpMethod,
        path: String,
        token: String?,
        idempotencyKey: String? = null,
        body: String? = null,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<T> =
        when (val paged = callEnvelope<T>(baseUrl, method, path, token, idempotencyKey, body, query)) {
            is ApiResult.Success -> ApiResult.Success(paged.value.value, paged.status)
            is ApiResult.Failure -> paged
        }

    /**
     * One registered HTTP call. Successful bodies are unwrapped from the
     * `{data, meta, error}` envelope; the paging cursor stays available to the
     * caller so list screens never guess a next page.
     */
    private suspend inline fun <reified T> callEnvelope(
        baseUrl: String,
        method: HttpMethod,
        path: String,
        token: String?,
        idempotencyKey: String? = null,
        body: String? = null,
        query: Map<String, String?> = emptyMap(),
        rawBody: ByteArray? = null,
    ): ApiResult<Paged<T>> {
        val response = try {
            http.request(join(baseUrl, path)) {
                this.method = method
                header(API_VERSION_HEADER, apiVersion)
                accept(ContentType.Application.Json)
                if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                if (idempotencyKey != null) header(IDEMPOTENCY_HEADER, idempotencyKey)
                query.forEach { (name, value) -> if (!value.isNullOrBlank()) parameter(name, value) }
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                if (rawBody != null) {
                    contentType(ContentType.Application.OctetStream)
                    setBody(rawBody)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return ApiResult.Failure(ApiFailure.Network(failure.message ?: "network unavailable"))
        }

        if (response.status.isSuccess()) {
            val raw = try {
                response.bodyAsText()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                return ApiResult.Failure(ApiFailure.Decode(failure.message ?: "unexpected response shape"))
            }
            return when (val parsed = ApiEnvelope.decode(raw, json, serializer<T>())) {
                is EnvelopeResult.Ok -> ApiResult.Success(
                    Paged(parsed.value, parsed.meta.nextCursor, parsed.meta.hasMore),
                    response.status.value,
                )
                is EnvelopeResult.Invalid -> ApiResult.Failure(ApiFailure.Decode(parsed.reason))
            }
        }
        return ApiResult.Failure(errorFrom(response))
    }

    private suspend fun errorFrom(response: HttpResponse): ApiFailure {
        val status = response.status
        val raw = runCatching { response.bodyAsText() }.getOrNull().orEmpty()
        val body = ApiEnvelope.errorBody(raw, json, ErrorBody.serializer())
        val message = body?.message ?: "HTTP ${status.value}"
        val code = body?.code
        return when (status.value) {
            401 -> ApiFailure.Unauthorized(message, code)
            403 -> ApiFailure.Forbidden(message, code)
            409 -> if (code == VERSION_GATE_CODE) {
                ApiFailure.VersionIncompatible(message, code)
            } else {
                ApiFailure.Server(status.value, code.orEmpty(), message, body?.retryable ?: false)
            }
            else -> ApiFailure.Server(status.value, code.orEmpty(), message, body?.retryable ?: false)
        }
    }

    private fun join(baseUrl: String, path: String): String = baseUrl.trimEnd('/') + path

    companion object {
        const val CONTRACT_VERSION = "0.1.0"
        const val API_VERSION_HEADER = "X-Openchat-Api-Version"
        const val IDEMPOTENCY_HEADER = "X-Openchat-Idempotency-Key"

        /** Contract default page size (CFG-42 fallback CFG-39). */
        const val DEFAULT_PAGE_SIZE = 30

        /** Registered version-gate code for an API version mismatch. */
        private const val VERSION_GATE_CODE = "OCH-4003"

        fun defaultHttpClient(): HttpClient = HttpClient(CIO) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            expectSuccess = false
        }
    }
}
