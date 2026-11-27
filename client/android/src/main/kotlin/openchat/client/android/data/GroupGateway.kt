package openchat.client.android.data

import kotlinx.serialization.json.JsonElement
import openchat.client.android.core.ApiResult
import openchat.contracts.model.GroupCreateRequest
import openchat.contracts.model.GroupInviteAcceptRequest
import openchat.contracts.model.GroupInviteRequest
import openchat.contracts.model.GroupListPage
import openchat.contracts.model.GroupMemberList
import openchat.contracts.model.GroupMemberView
import openchat.contracts.model.GroupRenameRequest
import openchat.contracts.model.GroupRoleChangeRequest
import openchat.contracts.model.GroupView

/**
 * Group list, detail and mutation routes (D-A-369).
 *
 * Extracted from [OpenchatApiClient] so a test double can hold one request open
 * while the user switches account or opens another group; production binds the
 * same HTTP client as before, so behavior is unchanged.
 */
interface GroupGateway {
    suspend fun groups(
        baseUrl: String,
        token: String,
    ): ApiResult<GroupListPage>

    suspend fun group(
        baseUrl: String,
        token: String,
        conversationId: String,
    ): ApiResult<GroupView>

    suspend fun groupMembers(
        baseUrl: String,
        token: String,
        conversationId: String,
        includeInactive: Boolean,
    ): ApiResult<GroupMemberList>

    suspend fun createGroup(
        baseUrl: String,
        token: String,
        request: GroupCreateRequest,
        idempotencyKey: String,
    ): ApiResult<GroupView>

    suspend fun acceptGroupInvite(
        baseUrl: String,
        token: String,
        conversationId: String,
        request: GroupInviteAcceptRequest,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView>

    suspend fun renameGroup(
        baseUrl: String,
        token: String,
        conversationId: String,
        request: GroupRenameRequest,
        idempotencyKey: String,
    ): ApiResult<GroupView>

    suspend fun inviteGroupMember(
        baseUrl: String,
        token: String,
        conversationId: String,
        request: GroupInviteRequest,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView>

    suspend fun changeGroupMemberRole(
        baseUrl: String,
        token: String,
        conversationId: String,
        accountId: String,
        request: GroupRoleChangeRequest,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView>

    suspend fun removeGroupMember(
        baseUrl: String,
        token: String,
        conversationId: String,
        accountId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement>

    suspend fun leaveGroup(
        baseUrl: String,
        token: String,
        conversationId: String,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView>

    suspend fun dissolveGroup(
        baseUrl: String,
        token: String,
        conversationId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement>
}

/** Production binding: unchanged [OpenchatApiClient] behavior. */
class HttpGroupGateway(
    private val api: OpenchatApiClient,
) : GroupGateway {
    override suspend fun groups(
        baseUrl: String,
        token: String,
    ): ApiResult<GroupListPage> = api.groups(baseUrl, token)

    override suspend fun group(
        baseUrl: String,
        token: String,
        conversationId: String,
    ): ApiResult<GroupView> = api.group(baseUrl, token, conversationId)

    override suspend fun groupMembers(
        baseUrl: String,
        token: String,
        conversationId: String,
        includeInactive: Boolean,
    ): ApiResult<GroupMemberList> =
        api.groupMembers(baseUrl, token, conversationId, includeInactive)

    override suspend fun createGroup(
        baseUrl: String,
        token: String,
        request: GroupCreateRequest,
        idempotencyKey: String,
    ): ApiResult<GroupView> = api.createGroup(baseUrl, token, request, idempotencyKey)

    override suspend fun acceptGroupInvite(
        baseUrl: String,
        token: String,
        conversationId: String,
        request: GroupInviteAcceptRequest,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView> =
        api.acceptGroupInvite(baseUrl, token, conversationId, request, idempotencyKey)

    override suspend fun renameGroup(
        baseUrl: String,
        token: String,
        conversationId: String,
        request: GroupRenameRequest,
        idempotencyKey: String,
    ): ApiResult<GroupView> =
        api.renameGroup(baseUrl, token, conversationId, request, idempotencyKey)

    override suspend fun inviteGroupMember(
        baseUrl: String,
        token: String,
        conversationId: String,
        request: GroupInviteRequest,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView> =
        api.inviteGroupMember(baseUrl, token, conversationId, request, idempotencyKey)

    override suspend fun changeGroupMemberRole(
        baseUrl: String,
        token: String,
        conversationId: String,
        accountId: String,
        request: GroupRoleChangeRequest,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView> =
        api.changeGroupMemberRole(baseUrl, token, conversationId, accountId, request, idempotencyKey)

    override suspend fun removeGroupMember(
        baseUrl: String,
        token: String,
        conversationId: String,
        accountId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        api.removeGroupMember(baseUrl, token, conversationId, accountId, idempotencyKey)

    override suspend fun leaveGroup(
        baseUrl: String,
        token: String,
        conversationId: String,
        idempotencyKey: String,
    ): ApiResult<GroupMemberView> =
        api.leaveGroup(baseUrl, token, conversationId, idempotencyKey)

    override suspend fun dissolveGroup(
        baseUrl: String,
        token: String,
        conversationId: String,
        idempotencyKey: String,
    ): ApiResult<JsonElement> =
        api.dissolveGroup(baseUrl, token, conversationId, idempotencyKey)
}
