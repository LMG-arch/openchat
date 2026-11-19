package openchat.client.android.data

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.accept
import io.ktor.client.request.header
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.ErrorBody
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.RelationList
import openchat.contracts.model.RelationRequestCreateRequest
import openchat.contracts.model.RelationRequestView
import openchat.contracts.model.ServerMetadata
import openchat.contracts.model.UpdateAccountProfileRequest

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

    private suspend inline fun <reified T> call(
        baseUrl: String,
        method: HttpMethod,
        path: String,
        token: String?,
        idempotencyKey: String? = null,
        body: String? = null,
    ): ApiResult<T> {
        val response = try {
            http.request(join(baseUrl, path)) {
                this.method = method
                header(API_VERSION_HEADER, apiVersion)
                accept(ContentType.Application.Json)
                if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                if (idempotencyKey != null) header(IDEMPOTENCY_HEADER, idempotencyKey)
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return ApiResult.Failure(ApiFailure.Network(failure.message ?: "network unavailable"))
        }

        if (response.status.isSuccess()) {
            return try {
                ApiResult.Success(response.body<T>(), response.status.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ApiResult.Failure(ApiFailure.Decode(failure.message ?: "unexpected response shape"))
            }
        }
        return ApiResult.Failure(errorFrom(response))
    }

    private suspend fun errorFrom(response: HttpResponse): ApiFailure {
        val status = response.status
        val raw = runCatching { response.bodyAsText() }.getOrNull().orEmpty()
        val body = runCatching { json.decodeFromString(ErrorBody.serializer(), raw) }.getOrNull()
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
