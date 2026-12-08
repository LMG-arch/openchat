package openchat.client.android.data

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.decodeFromJsonElement
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.contracts.model.AccountDeletionRequest
import openchat.contracts.model.AccountDeletionView
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.AccountStatusView
import openchat.contracts.model.ConversationListPage
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.DeletionConfirmationIssued
import openchat.contracts.model.ErrorBody
import openchat.contracts.model.GroupCreateRequest
import openchat.contracts.model.GroupInviteAcceptRequest
import openchat.contracts.model.GroupInviteRequest
import openchat.contracts.model.GroupListPage
import openchat.contracts.model.GroupMemberList
import openchat.contracts.model.GroupMemberView
import openchat.contracts.model.GroupRenameRequest
import openchat.contracts.model.GroupRoleChangeRequest
import openchat.contracts.model.GroupView
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaUploadRequest
import openchat.contracts.model.MessageHistoryPage
import openchat.contracts.model.MomentAudienceSpec
import openchat.contracts.model.MomentCommentRequest
import openchat.contracts.model.MomentCommentView
import openchat.contracts.model.MomentDraftSaveRequest
import openchat.contracts.model.MomentDraftView
import openchat.contracts.model.MomentLikeRequest
import openchat.contracts.model.MomentLikeView
import openchat.contracts.model.MomentListPage
import openchat.contracts.model.MomentPublishRequest
import openchat.contracts.model.MomentView
import openchat.contracts.model.ReadPosition
import openchat.contracts.model.ReadPositionRequest
import openchat.contracts.model.RelationList
import openchat.contracts.model.RelationRequestCreateRequest
import openchat.contracts.model.RelationRequestList
import openchat.contracts.model.RelationRequestView
import openchat.contracts.model.SendMessageRequest
import openchat.contracts.model.SendMessageResult
import openchat.contracts.model.ServerMetadata
import openchat.contracts.model.UpdateAccountProfileRequest
import openchat.contracts.model.UpdateAccountStatusRequest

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
    // Manual 2.1: the header carries the path-major version ("v1"), not the semver
    // contract version. Sending "0.1.0" made every registered route answer OCH-4003.
    private val apiVersion: String = API_MAJOR_VERSION,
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
    ): ApiResult<SendMessageResult> =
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
            return ApiResult.Failure(ApiFailure.Network(formatNetworkFailure(baseUrl, failure)))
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

    // ---------------------------------------------------------------- moments (T-P4-06)

    suspend fun publishMoment(
        baseUrl: String,
        accessToken: String,
        request: MomentPublishRequest,
        idempotencyKey: String,
    ): ApiResult<MomentView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/moments",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(MomentPublishRequest.serializer(), request),
        )

    /** FR-MOM-004 feed: newest first, keyset cursor carried in the envelope meta. */
    suspend fun momentsFeed(
        baseUrl: String,
        accessToken: String,
        cursor: String? = null,
        limit: Int = DEFAULT_PAGE_SIZE,
    ): ApiResult<Paged<MomentListPage>> =
        callEnvelope(
            baseUrl = baseUrl,
            method = HttpMethod.Get,
            path = "/api/app/v1/moments",
            token = accessToken,
            query = mapOf("cursor" to cursor, "limit" to limit.toString()),
        )

    suspend fun momentDetail(
        baseUrl: String,
        accessToken: String,
        momentId: String,
    ): ApiResult<MomentView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Get,
            path = "/api/app/v1/moments/$momentId",
            token = accessToken,
        )

    /** FR-MOM-005 personal space of any account, authorized row by row. */
    suspend fun personalSpace(
        baseUrl: String,
        accessToken: String,
        accountId: String,
        cursor: String? = null,
        limit: Int = DEFAULT_PAGE_SIZE,
    ): ApiResult<Paged<MomentListPage>> =
        callEnvelope(
            baseUrl = baseUrl,
            method = HttpMethod.Get,
            path = "/api/app/v1/accounts/$accountId/moments",
            token = accessToken,
            query = mapOf("cursor" to cursor, "limit" to limit.toString()),
        )

    suspend fun updateMomentAudience(
        baseUrl: String,
        accessToken: String,
        momentId: String,
        spec: MomentAudienceSpec,
        idempotencyKey: String,
    ): ApiResult<MomentView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Patch,
            path = "/api/app/v1/moments/$momentId/audience",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(MomentAudienceSpec.serializer(), spec),
        )

    suspend fun deleteMoment(
        baseUrl: String,
        accessToken: String,
        momentId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Delete,
            path = "/api/app/v1/moments/$momentId",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    /** Draft presence is carried by `data`: null means "no saved draft". */
    suspend fun momentDraft(
        baseUrl: String,
        accessToken: String,
    ): ApiResult<MomentDraftView?> =
        when (
            val paged = callEnvelope<JsonElement>(
                baseUrl = baseUrl,
                method = HttpMethod.Get,
                path = "/api/app/v1/moment_drafts",
                token = accessToken,
            )
        ) {
            is ApiResult.Success -> {
                val data = paged.value.value
                if (data is JsonNull) {
                    ApiResult.Success(null, paged.status)
                } else {
                    runCatching {
                        json.decodeFromJsonElement(MomentDraftView.serializer(), data)
                    }.fold(
                        onSuccess = { ApiResult.Success(it, paged.status) },
                        onFailure = { ApiResult.Failure(ApiFailure.Decode(it.message ?: "unexpected draft shape")) },
                    )
                }
            }
            is ApiResult.Failure -> paged
        }

    suspend fun saveMomentDraft(
        baseUrl: String,
        accessToken: String,
        request: MomentDraftSaveRequest,
        idempotencyKey: String,
    ): ApiResult<MomentDraftView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/moment_drafts",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(MomentDraftSaveRequest.serializer(), request),
        )

    suspend fun deleteMomentDraft(
        baseUrl: String,
        accessToken: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Delete,
            path = "/api/app/v1/moment_drafts",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    // ---------------------------------------------------------------- groups (T-P6-10)

    suspend fun groups(
        baseUrl: String,
        accessToken: String,
    ): ApiResult<GroupListPage> =
        call(baseUrl, HttpMethod.Get, "/api/app/v1/groups", accessToken)

    suspend fun group(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
    ): ApiResult<GroupView> =
        call(baseUrl, HttpMethod.Get, "/api/app/v1/groups/$conversationId", accessToken)

    suspend fun createGroup(
        baseUrl: String,
        accessToken: String,
        request: GroupCreateRequest,
        idempotencyKey: String,
    ): ApiResult<GroupView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/groups",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(GroupCreateRequest.serializer(), request),
        )

    suspend fun renameGroup(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        request: GroupRenameRequest,
        idempotencyKey: String,
    ): ApiResult<GroupView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Patch,
            path = "/api/app/v1/groups/$conversationId",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(GroupRenameRequest.serializer(), request),
        )

    suspend fun dissolveGroup(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Delete,
            path = "/api/app/v1/groups/$conversationId",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    suspend fun groupMembers(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        includeInactive: Boolean = false,
    ): ApiResult<GroupMemberList> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Get,
            path = "/api/app/v1/groups/$conversationId/members",
            token = accessToken,
            query = mapOf("include_inactive" to includeInactive.toString()),
        )

    suspend fun changeGroupMemberRole(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        accountId: String,
        request: GroupRoleChangeRequest,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Patch,
            path = "/api/app/v1/groups/$conversationId/members/$accountId/role",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(GroupRoleChangeRequest.serializer(), request),
        )

    suspend fun removeGroupMember(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        accountId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Delete,
            path = "/api/app/v1/groups/$conversationId/members/$accountId",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    suspend fun inviteGroupMember(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        request: GroupInviteRequest,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/groups/$conversationId/invites",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(GroupInviteRequest.serializer(), request),
        )

    suspend fun acceptGroupInvite(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        request: GroupInviteAcceptRequest,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/groups/$conversationId/invites/accept",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(GroupInviteAcceptRequest.serializer(), request),
        )

    suspend fun leaveGroup(
        baseUrl: String,
        accessToken: String,
        conversationId: String,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/groups/$conversationId/leave",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    // ---------------------------------------------------------------- account status / deletion (T-P6-10)

    suspend fun accountStatus(
        baseUrl: String,
        accessToken: String,
    ): ApiResult<AccountStatusView> =
        call(baseUrl, HttpMethod.Get, "/api/app/v1/accounts/status", accessToken)

    suspend fun updateAccountStatus(
        baseUrl: String,
        accessToken: String,
        request: UpdateAccountStatusRequest,
        idempotencyKey: String,
    ): ApiResult<AccountStatusView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Patch,
            path = "/api/app/v1/accounts/status",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(UpdateAccountStatusRequest.serializer(), request),
        )

    suspend fun requestDeletionConfirmation(
        baseUrl: String,
        accessToken: String,
        idempotencyKey: String,
    ): ApiResult<DeletionConfirmationIssued> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/accounts/deletion/confirmation",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    suspend fun requestAccountDeletion(
        baseUrl: String,
        accessToken: String,
        request: AccountDeletionRequest,
        idempotencyKey: String,
    ): ApiResult<AccountDeletionView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/accounts/deletion",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(AccountDeletionRequest.serializer(), request),
        )

    suspend fun cancelAccountDeletion(
        baseUrl: String,
        accessToken: String,
        idempotencyKey: String,
    ): ApiResult<AccountDeletionView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Delete,
            path = "/api/app/v1/accounts/deletion",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    suspend fun accountDeletion(
        baseUrl: String,
        accessToken: String,
    ): ApiResult<AccountDeletionView> =
        call(baseUrl, HttpMethod.Get, "/api/app/v1/accounts/deletion", accessToken)

    // ---------------------------------------------------------------- moments interactions & parity helpers

    suspend fun likeMoment(
        baseUrl: String,
        accessToken: String,
        momentId: String,
        idempotencyKey: String,
    ): ApiResult<MomentLikeView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/interactions/likes",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(MomentLikeRequest.serializer(), MomentLikeRequest(momentId = momentId)),
        )

    suspend fun unlikeMoment(
        baseUrl: String,
        accessToken: String,
        momentId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Delete,
            path = "/api/app/v1/interactions/likes/$momentId",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    suspend fun commentMoment(
        baseUrl: String,
        accessToken: String,
        momentId: String,
        content: String,
        idempotencyKey: String,
    ): ApiResult<MomentCommentView> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/interactions/comments",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(
                MomentCommentRequest.serializer(),
                MomentCommentRequest(momentId = momentId, content = content),
            ),
        )

    suspend fun deleteMomentComment(
        baseUrl: String,
        accessToken: String,
        commentId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Delete,
            path = "/api/app/v1/interactions/comments/$commentId",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    suspend fun relationRequests(
        baseUrl: String,
        accessToken: String,
    ): ApiResult<RelationRequestList> =
        call(baseUrl, HttpMethod.Get, "/api/app/v1/relations/requests", accessToken)

    suspend fun sendDirectMessage(
        baseUrl: String,
        accessToken: String,
        request: SendMessageRequest,
        idempotencyKey: String,
    ): ApiResult<SendMessageResult> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Post,
            path = "/api/app/v1/messages",
            token = accessToken,
            idempotencyKey = idempotencyKey,
            body = json.encodeToString(SendMessageRequest.serializer(), request),
        )

    suspend fun recallMessage(
        baseUrl: String,
        accessToken: String,
        messageId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Delete,
            path = "/api/app/v1/messages/$messageId",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

    suspend fun deleteMessageForSelf(
        baseUrl: String,
        accessToken: String,
        messageId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        call(
            baseUrl = baseUrl,
            method = HttpMethod.Delete,
            path = "/api/app/v1/messages/$messageId/self_view",
            token = accessToken,
            idempotencyKey = idempotencyKey,
        )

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
            return ApiResult.Failure(ApiFailure.Network(formatNetworkFailure(baseUrl, failure)))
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
        val isGatewayError = body == null && status.value in setOf(502, 503, 504)
        val message = when {
            body != null -> body.message
            isGatewayError ->
                "HTTP ${status.value}：网关无法连接服务器（公网穿透地址可能已过期，请刷新穿透地址或改用同一 Wi-Fi 局域网地址）"
            else -> "HTTP ${status.value}"
        }
        val code = body?.code
        val retryable = body?.retryable ?: isGatewayError
        return when (status.value) {
            401 -> ApiFailure.Unauthorized(message, code)
            403 -> ApiFailure.Forbidden(message, code)
            409 -> if (code == VERSION_GATE_CODE) {
                ApiFailure.VersionIncompatible(message, code)
            } else {
                ApiFailure.Server(status.value, code.orEmpty(), message, retryable)
            }
            else -> ApiFailure.Server(status.value, code.orEmpty(), message, retryable)
        }
    }

    private fun join(baseUrl: String, path: String): String = baseUrl.trimEnd('/') + path

    internal fun formatNetworkFailure(baseUrl: String, failure: Throwable): String {
        val cleanBase = baseUrl.trim().trimEnd('/').ifEmpty { "(未知地址)" }
        val chain = generateSequence(failure) { it.cause }.take(6).toList()
        val rawDetail = chain.firstNotNullOfOrNull { it.message?.takeIf(String::isNotBlank) }
            ?: failure::class.simpleName
            ?: "network unavailable"
        val lowerDetail = rawDetail.lowercase()
        val isLoopback = cleanBase.contains("://127.0.0.1") || cleanBase.contains("://localhost")
        val isRefused = chain.any { it is java.net.ConnectException } ||
            lowerDetail.contains("refused") ||
            lowerDetail.contains("econnrefused")
        val isTimeout = chain.any {
            it is java.net.SocketTimeoutException ||
                (it::class.simpleName?.contains("Timeout", ignoreCase = true) == true)
        } || lowerDetail.contains("timed out") || lowerDetail.contains("timeout")

        return when {
            isLoopback && isRefused ->
                "无法连接 $cleanBase（$rawDetail；若为电脑服务器，请改填公网穿透地址或同一 Wi-Fi 局域网地址）"
            isTimeout ->
                "连接 $cleanBase 超时（$rawDetail；公网免费通道可能限速或已失效，请重试或改用局域网地址）"
            else ->
                "无法连接 $cleanBase（$rawDetail）"
        }
    }

    companion object {
        const val CONTRACT_VERSION = "0.1.0"

        /** Value the version gate compares against the path major (manual 2.1). */
        const val API_MAJOR_VERSION = "v1"
        const val API_VERSION_HEADER = "X-Openchat-Api-Version"
        const val IDEMPOTENCY_HEADER = "X-Openchat-Idempotency-Key"

        /** Contract default page size (CFG-42 fallback CFG-39). */
        const val DEFAULT_PAGE_SIZE = 30

        /** Registered version-gate code for an API version mismatch. */
        private const val VERSION_GATE_CODE = "OCH-4003"

        /** TCP / TLS connection establishment budget (D-A-401). */
        const val CONNECT_TIMEOUT_MS = 10_000L

        /**
         * Idle budget while waiting for the next byte (D-A-401). Measured as
         * inactivity rather than total duration so a slow-but-progressing
         * upload / download on a weak network is not aborted midway.
         */
        const val SOCKET_TIMEOUT_MS = 30_000L

        /**
         * Production HTTP client (D-A-401).
         *
         * Weak networks and stalled backends are the T-P8-02 conditions that can
         * be covered on the JVM: without `HttpTimeout` the CIO engine waits
         * forever once the connection is accepted, so every screen stays in a
         * loading state and no retry is possible. Timeouts surface through the
         * existing `catch (failure: Throwable)` as [ApiFailure.Network].
         *
         * A total `requestTimeoutMillis` is deliberately left unset: it bounds
         * the whole exchange and would cancel legitimate large media transfers
         * on slow links. `socketTimeoutMillis` (no bytes flowing) is the
         * correct liveness signal here.
         *
         * Values are parameters so tests can inject a short budget instead of
         * waiting 30 seconds; production call sites keep the defaults.
         */
        fun defaultHttpClient(
            connectTimeoutMillis: Long = CONNECT_TIMEOUT_MS,
            socketTimeoutMillis: Long = SOCKET_TIMEOUT_MS,
            requestTimeoutMillis: Long? = null,
        ): HttpClient = HttpClient(CIO) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            install(HttpTimeout) {
                this.connectTimeoutMillis = connectTimeoutMillis
                this.socketTimeoutMillis = socketTimeoutMillis
                this.requestTimeoutMillis = requestTimeoutMillis
            }
            expectSuccess = false
        }
    }
}
