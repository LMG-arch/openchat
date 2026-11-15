package openchat.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.GroupConversationType
import openchat.contracts.model.GroupCreateRequest
import openchat.contracts.model.GroupInviteAcceptRequest
import openchat.contracts.model.GroupInviteRequest
import openchat.contracts.model.GroupListPage
import openchat.contracts.model.GroupMemberList
import openchat.contracts.model.GroupMemberView
import openchat.contracts.model.GroupRenameRequest
import openchat.contracts.model.GroupRoleChangeRequest
import openchat.contracts.model.GroupView
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.group.Group
import openchat.group.GroupMember
import openchat.group.GroupMemberService
import openchat.group.GroupRole as DomainGroupRole
import openchat.group.GroupService
import openchat.persistence.UuidV7
import openchat.contracts.model.GroupMemberStatus as ContractMemberStatus
import openchat.contracts.model.GroupRole as ContractRole
import openchat.contracts.model.GroupStatus as ContractStatus

/**
 * `/api/app/v1` + `/api/agent/v1` 群会话与成员资格 HTTP 层
 * （FG-10 / CT-10 / CT-21 / FR-GRP-001—008 / FR-MSG-020 / T-P6-02）。
 *
 * 判据锚点：
 * - 能力对等（R06 / 手册 2.12 / CT-21）：App 面与 Agent 面**同一实现**（[groupV1] 单份代码，
 *   仅路径前缀与认证适配层不同），零第二套逻辑；
 * - 100 人 / 每账号 50 群上限（FR-GRP-002）：上限由 [openchat.group.GroupLimits] 注入，
 *   超限由领域层抛 [openchat.group.GroupLimitExceededException]（OCH-1007）明确拒绝，
 *   HTTP 层不截断、不吞错；
 * - 成员资格即时生效（FR-GRP-006 / AC-20）：读面逐次校验 `group_member.status='active'`，
 *   非成员 / 不存在的群 / 已解散一律同形 OCH-3001，不暴露群存在性与成员构成；
 * - 群资料变更（FR-GRP-003）：仅 owner / admin；解散仅 owner；角色变更仅 owner；
 * - 群消息零新增路由：群会话消息完全走既有 `/conversations/{id}/messages`
 *   （H09 / FR-MSG-020），本文件不登记任何消息路径。
 *
 * 写面全部走 [executeStandardWrite]（版本门 / 认证 / 幂等 / 限流 / 事务 / 审计 / 事件同事务），
 * 读面全部走 [executeStandardRead]；错误经 [respondMappedError] 统一三段封装。
 */
private const val GROUP_API_VERSION = "v1"

/** 路径参数 conversation_id / account_id 必须为 UUID v7（契约登记）；非法 OCH-1007。 */
private fun requireGroupConversationId(call: ApplicationCall): String {
    val value = call.parameters["conversation_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("conversation_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

private fun requireGroupAccountId(call: ApplicationCall): String {
    val value = call.parameters["account_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("account_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

/** App 面入口（设备会话 + Agent 凭证完整解析）。 */
fun Route.groupAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    groups: GroupService,
    members: GroupMemberService,
    cursorCodec: OpaqueCursorCodec,
    readDefaultLimit: Int,
    maxLimit: Int,
) = groupV1(
    ApiVersions.APP_V1, pipeline, rateLimiter, authResolver, groups, members,
    cursorCodec, readDefaultLimit, maxLimit,
)

/** Agent 面入口（T-P6-02）：与 App 面同一实现（R06 / 手册 2.12），仅 Agent 凭证。 */
fun Route.groupAgentV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    groups: GroupService,
    members: GroupMemberService,
    cursorCodec: OpaqueCursorCodec,
    readDefaultLimit: Int,
    maxLimit: Int,
) = groupV1(
    ApiVersions.AGENT_V1, pipeline, rateLimiter, authResolver, groups, members,
    cursorCodec, readDefaultLimit, maxLimit,
)

private fun Route.groupV1(
    apiPath: String,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    groups: GroupService,
    members: GroupMemberService,
    cursorCodec: OpaqueCursorCodec,
    readDefaultLimit: Int,
    maxLimit: Int,
) {
    route(apiPath) {

        // ---- POST /groups：建群（FR-GRP-001 / 002，创建者恒为 owner） ----
        post("/groups") {
            try {
                val body = parseJsonBody(call, GroupCreateRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/groups",
                    pathVersion = GROUP_API_VERSION,
                    paramFields = listOf("name", "member_account_ids"),
                    paramsDigestSeed = "name=${body.name}" +
                        "|members=${body.memberAccountIds.joinToString(",")}",
                    resultSerializer = GroupView.serializer(),
                ) { context ->
                    groups.create(
                        connection = context.connection,
                        creatorAccountId = context.caller.accountId,
                        name = body.name,
                        initialMemberRefs = body.memberAccountIds,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    ).toGroupView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /groups：我的群列表（FR-GRP-001，active 成员 + 未解散） ----
        get("/groups") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = emptySet(),
                limitDefault = readDefaultLimit,
                limitMax = maxLimit,
                cursorCodec = cursorCodec,
                resultSerializer = GroupListPage.serializer(),
            ) { caller, _ ->
                GroupListPage(items = groups.listFor(caller.accountId).map { it.toGroupView() }) to { this }
            }
        }

        // ---- GET /groups/{conversation_id}：群详情（FR-GRP-003 / 成员资格逐次校验） ----
        get("/groups/{conversation_id}") {
            try {
                val conversationId = requireGroupConversationId(call)
                call.executeStandardRead(
                    authResolver = authResolver,
                    allowedQueryParams = emptySet(),
                    limitDefault = readDefaultLimit,
                    limitMax = maxLimit,
                    cursorCodec = cursorCodec,
                    resultSerializer = GroupView.serializer(),
                ) { caller, _ ->
                    groups.forMember(conversationId, caller.accountId).toGroupView() to { this }
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /groups/{conversation_id}/members：成员列表（FR-GRP-003 成员记录） ----
        get("/groups/{conversation_id}/members") {
            try {
                val conversationId = requireGroupConversationId(call)
                call.executeStandardRead(
                    authResolver = authResolver,
                    allowedQueryParams = setOf("include_inactive"),
                    limitDefault = readDefaultLimit,
                    limitMax = maxLimit,
                    cursorCodec = cursorCodec,
                    resultSerializer = GroupMemberList.serializer(),
                ) { caller, _ ->
                    val includeInactive = call.request.queryParameters["include_inactive"]
                        ?.trim()?.lowercase() == "true"
                    val rows = members.list(conversationId, caller.accountId, includeInactive)
                    GroupMemberList(
                        items = rows.map { it.toMemberView() },
                        activeMemberCount = rows.count { it.active }.toLong(),
                    ) to { this }
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- PATCH /groups/{conversation_id}：群资料变更（FR-GRP-003，owner / admin） ----
        patch("/groups/{conversation_id}") {
            try {
                val conversationId = requireGroupConversationId(call)
                val body = parseJsonBody(call, GroupRenameRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "PATCH $apiPath/groups/{conversation_id}",
                    pathVersion = GROUP_API_VERSION,
                    paramFields = listOf("name"),
                    paramsDigestSeed = "conversation_id=$conversationId|name=${body.name}",
                    resultSerializer = GroupView.serializer(),
                ) { context ->
                    groups.rename(
                        connection = context.connection,
                        conversationId = conversationId,
                        operatorAccountId = context.caller.accountId,
                        newName = body.name,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    ).toGroupView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /groups/{conversation_id}：解散群（FR-GRP-003 终态，仅 owner） ----
        delete("/groups/{conversation_id}") {
            try {
                val conversationId = requireGroupConversationId(call)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/groups/{conversation_id}",
                    pathVersion = GROUP_API_VERSION,
                    paramFields = listOf("conversation_id"),
                    paramsDigestSeed = "conversation_id=$conversationId|scope=group_dissolve",
                    resultSerializer = GroupView.serializer(),
                ) { context ->
                    groups.dissolve(
                        connection = context.connection,
                        conversationId = conversationId,
                        operatorAccountId = context.caller.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    ).toGroupView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /groups/{conversation_id}/invites：邀请（FR-GRP-001 / 008，邀请即加入） ----
        post("/groups/{conversation_id}/invites") {
            try {
                val conversationId = requireGroupConversationId(call)
                val body = parseJsonBody(call, GroupInviteRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/groups/{conversation_id}/invites",
                    pathVersion = GROUP_API_VERSION,
                    paramFields = listOf("account_id"),
                    paramsDigestSeed = "conversation_id=$conversationId|invitee=${body.accountId}",
                    resultSerializer = GroupMemberView.serializer(),
                ) { context ->
                    members.invite(
                        connection = context.connection,
                        conversationId = conversationId,
                        inviterAccountId = context.caller.accountId,
                        inviteeRef = body.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    ).toMemberView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /groups/{conversation_id}/invites/accept：接受（FR-GRP-005，幂等确认） ----
        post("/groups/{conversation_id}/invites/accept") {
            try {
                val conversationId = requireGroupConversationId(call)
                val body = parseJsonBody(call, GroupInviteAcceptRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/groups/{conversation_id}/invites/accept",
                    pathVersion = GROUP_API_VERSION,
                    paramFields = listOf("account_id"),
                    paramsDigestSeed = "conversation_id=$conversationId|account=${body.accountId}" +
                        "|scope=group_invite_accept",
                    resultSerializer = GroupMemberView.serializer(),
                ) { context ->
                    members.acceptInvite(
                        connection = context.connection,
                        conversationId = conversationId,
                        accepterAccountId = context.caller.accountId,
                        accountId = body.accountId,
                        now = context.now,
                    ).toMemberView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /groups/{conversation_id}/leave：退出（FR-GRP-003 退出记录） ----
        post("/groups/{conversation_id}/leave") {
            try {
                val conversationId = requireGroupConversationId(call)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/groups/{conversation_id}/leave",
                    pathVersion = GROUP_API_VERSION,
                    paramFields = listOf("conversation_id"),
                    paramsDigestSeed = "conversation_id=$conversationId|scope=group_leave",
                    resultSerializer = GroupMemberView.serializer(),
                ) { context ->
                    members.leave(
                        connection = context.connection,
                        conversationId = conversationId,
                        accountId = context.caller.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    ).toMemberView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /groups/{conversation_id}/members/{account_id}：移除成员（AC-20） ----
        delete("/groups/{conversation_id}/members/{account_id}") {
            try {
                val conversationId = requireGroupConversationId(call)
                val targetAccountId = requireGroupAccountId(call)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/groups/{conversation_id}/members/{account_id}",
                    pathVersion = GROUP_API_VERSION,
                    paramFields = listOf("conversation_id", "account_id"),
                    paramsDigestSeed = "conversation_id=$conversationId|target=$targetAccountId" +
                        "|scope=group_member_remove",
                    resultSerializer = GroupMemberView.serializer(),
                ) { context ->
                    members.remove(
                        connection = context.connection,
                        conversationId = conversationId,
                        operatorAccountId = context.caller.accountId,
                        targetAccountId = targetAccountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    ).toMemberView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- PATCH /groups/{...}/members/{account_id}/role：变更角色（仅 owner） ----
        patch("/groups/{conversation_id}/members/{account_id}/role") {
            try {
                val conversationId = requireGroupConversationId(call)
                val targetAccountId = requireGroupAccountId(call)
                val body = parseJsonBody(call, GroupRoleChangeRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "PATCH $apiPath/groups/{conversation_id}/members/{account_id}/role",
                    pathVersion = GROUP_API_VERSION,
                    paramFields = listOf("conversation_id", "account_id", "role"),
                    paramsDigestSeed = "conversation_id=$conversationId|target=$targetAccountId" +
                        "|role=${body.role.name}",
                    resultSerializer = GroupMemberView.serializer(),
                ) { context ->
                    members.changeRole(
                        connection = context.connection,
                        conversationId = conversationId,
                        operatorAccountId = context.caller.accountId,
                        targetAccountId = targetAccountId,
                        newRole = DomainGroupRole.valueOf(body.role.name),
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                    ).toMemberView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}

// ---------- 领域 → 契约视图映射 ----------

private fun Group.toGroupView(): GroupView =
    GroupView(
        conversationId = conversationId,
        type = GroupConversationType.GROUP,
        name = name,
        createdBy = createdBy,
        status = ContractStatus.valueOf(status.name),
        activeMemberCount = activeMemberCount.toLong(),
        lastSeq = lastSeq,
        createdAt = createdAt,
    )

private fun GroupMember.toMemberView(): GroupMemberView =
    GroupMemberView(
        accountId = accountId,
        role = ContractRole.valueOf(role.name),
        status = ContractMemberStatus.valueOf(status.name),
        joinedAt = joinedAt,
        leftAt = leftAt,
        removedAt = removedAt,
        removedBy = removedBy,
    )
