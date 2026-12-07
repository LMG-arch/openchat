package openchat.server

import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Gender as ContractGender
import openchat.contracts.model.Meta
import openchat.contracts.model.RelationList
import openchat.contracts.model.RelationRequestCreateRequest
import openchat.contracts.model.RelationRequestList
import openchat.contracts.model.RelationRequestView
import openchat.contracts.model.RelationStatus as ContractRelationStatus
import openchat.contracts.model.RelationView
import openchat.core.account.AccountProfileService
import openchat.core.account.AccountService
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.core.relation.RelationRequest
import openchat.core.relation.RelationRequestService
import openchat.core.relation.RelationRequestStatus
import openchat.core.relation.RelationService
import openchat.persistence.UuidV7

/**
 * 关系与好友申请 HTTP 层（FG-07 / CT-07 / FR-CON-001—010 / AC-02 / AC-34 / SEC-009 / D-A-124）。
 *
 * 判据锚点：
 * - **能力对等（R06 / 手册 2.12 / CT-21）**：App 面与 Agent 面同一实现 [relationV1]，
 *   差异只在认证适配层；行为、错误码与响应结构逐字段一致。
 * - **主体类型不参与判定（SEC-023 / H11）**：真人↔真人、真人↔AI、AI↔真人、AI↔AI 四种组合
 *   走同一 [RelationRequestService] 序列，路由层不读 `actor_type`。
 * - **只能操作自身关系**：路径不带 `account_id`，观察者 / 发起方恒取自 `caller.accountId`
 *   （SEC-012 防水平越权与账号枚举）。
 * - **屏蔽与解除立即失效（FR-GOV-004 / FR-MOM-014A）**：由领域层实时判定，路由层不缓存。
 * - 零新增事件：`relation.request_created` / `relation.request_accepted` 已在册
 *   （`contracts/events.yaml` 26 / 27 行）；零新增错误码（全部复用既有 41 码）。
 */
private const val RELATION_API_VERSION = "v1"

/** App 面入口（设备会话）。 */
fun Route.relationAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    relations: RelationService,
    requests: RelationRequestService,
    accounts: AccountService,
    profiles: AccountProfileService,
) = relationV1(
    ApiVersions.APP_V1, pipeline, rateLimiter, authResolver, relations, requests, accounts, profiles,
)

/** Agent 面入口：与 App 面同一实现（R06 / 手册 2.12）。 */
fun Route.relationAgentV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    relations: RelationService,
    requests: RelationRequestService,
    accounts: AccountService,
    profiles: AccountProfileService,
) = relationV1(
    ApiVersions.AGENT_V1, pipeline, rateLimiter, authResolver, relations, requests, accounts, profiles,
)

private fun Route.relationV1(
    apiPath: String,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    relations: RelationService,
    requests: RelationRequestService,
    accounts: AccountService,
    profiles: AccountProfileService,
) {
    route(apiPath) {

        // ---- POST /relations/requests：发起好友申请（FR-CON-001） ----
        post("/relations/requests") {
            try {
                val body = parseJsonBody(call, RelationRequestCreateRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/relations/requests",
                    pathVersion = RELATION_API_VERSION,
                    paramFields = listOf("recipient_account_id", "message"),
                    paramsDigestSeed = "recipient=${body.recipientAccountId};message=${body.message ?: ""}",
                    resultSerializer = RelationRequestView.serializer(),
                ) { context ->
                    // 若客户端传入从 01 开始的递增短号，解析为本服真实 UUID v7；未命中时保持原值交由领域层按既有口径拒绝
                    val resolvedRecipientRef = profiles.resolveAccountIdByNo(body.recipientAccountId)
                        ?: body.recipientAccountId
                    // 幂等键取自管线（同一键重放返回同一申请；同键异参 OCH-4001）
                    val created = requests.send(
                        requesterRef = context.caller.accountId,
                        recipientRef = resolvedRecipientRef,
                        idempotencyKey = context.idempotencyKey ?: "",
                        message = body.message,
                        now = context.now,
                        source = context.caller.source,
                        traceId = context.requestId,
                    )
                    created.toView(profiles)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /relations/requests：我的待处理好友申请列表（接收与发起的 pending 条目） ----
        get("/relations/requests") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = emptySet(),
                limitDefault = 1,
                limitMax = 1,
                cursorCodec = OpaqueCursorCodec("relation_requests".toByteArray()),
                resultSerializer = RelationRequestList.serializer(),
            ) { caller, _ ->
                val incoming = requests.listForRecipient(caller.accountId, RelationRequestStatus.PENDING)
                val outgoing = requests.listForRequester(caller.accountId, RelationRequestStatus.PENDING)
                val merged = (incoming + outgoing)
                    .distinctBy { it.requestId }
                    .sortedByDescending { it.createdAt }
                    .map { it.toView(profiles) }
                RelationRequestList(items = merged) to { this }
            }
        }

        // ---- POST /relations/requests/{request_id}/acceptance：接受申请（FR-CON-002） ----
        post("/relations/requests/{request_id}/acceptance") {
            try {
                val requestId = requireRequestId(call)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/relations/requests/{request_id}/acceptance",
                    pathVersion = RELATION_API_VERSION,
                    paramFields = listOf("request_id"),
                    paramsDigestSeed = "request=$requestId",
                    resultSerializer = RelationRequestView.serializer(),
                ) { context ->
                    requests.accept(
                        requestId = requestId,
                        byAccountId = context.caller.accountId,
                        now = context.now,
                        source = context.caller.source,
                        traceId = context.requestId,
                    ).toView(profiles)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /relations：我的好友列表（FR-CON-003） ----
        get("/relations") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = emptySet(),
                limitDefault = 1,
                limitMax = 1,
                cursorCodec = OpaqueCursorCodec("relations".toByteArray()),
                resultSerializer = RelationList.serializer(),
            ) { caller, _ ->
                val items = relations.listEstablishedFor(caller.accountId).map { relation ->
                    val otherId = if (relation.accountAId == caller.accountId) {
                        relation.accountBId
                    } else {
                        relation.accountAId
                    }
                    val profile = runCatching { profiles.byId(otherId) }.getOrNull()
                    RelationView(
                        accountId = caller.accountId,
                        otherAccountId = otherId,
                        otherDisplayName = profile?.displayName,
                        otherAccountNo = runCatching { profiles.accountNoOf(otherId) }.getOrNull(),
                        otherUsername = runCatching { profiles.usernameOf(otherId) }.getOrNull(),
                        otherAvatarMediaId = profile?.avatarMediaId,
                        otherSignature = profile?.signature,
                        otherBio = profile?.bio,
                        otherOnline = runCatching { profiles.publicOnlineOf(otherId) }.getOrNull(),
                        otherCoverMediaId = profile?.coverMediaId,
                        otherGender = profile?.gender?.let { g ->
                            ContractGender.entries.firstOrNull { it.name.lowercase() == g }
                        },
                        otherBirthday = profile?.birthday,
                        otherRegion = profile?.region,
                        otherOccupation = profile?.occupation,
                        otherWebsite = profile?.website,
                        otherTags = profile?.tags,
                        status = ContractRelationStatus.ESTABLISHED,
                        remark = runCatching { relations.remarkFor(caller.accountId, otherId) }.getOrNull(),
                        establishedAt = relation.establishedAt,
                    )
                }
                RelationList(items = items) to { this }
            }
        }
    }
}

/** 路径参数 `request_id` 按 UUID v7 校验，非法 OCH-1007（与各路由既有口径一致）。 */
private fun requireRequestId(call: io.ktor.server.application.ApplicationCall): String {
    val value = call.parameters["request_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("request_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

// ---------------- 视图映射（契约 DTO ↔ 领域模型） ----------------

private fun RelationRequest.toView(profiles: AccountProfileService): RelationRequestView {
    val reqProfile = runCatching { profiles.byId(requesterAccountId) }.getOrNull()
    val recProfile = runCatching { profiles.byId(recipientAccountId) }.getOrNull()
    return RelationRequestView(
        requestId = requestId,
        requesterAccountId = requesterAccountId,
        recipientAccountId = recipientAccountId,
        status = when (status) {
            RelationRequestStatus.PENDING -> openchat.contracts.model.RelationRequestStatus.PENDING
            RelationRequestStatus.ACCEPTED -> openchat.contracts.model.RelationRequestStatus.ACCEPTED
            RelationRequestStatus.REJECTED -> openchat.contracts.model.RelationRequestStatus.REJECTED
            RelationRequestStatus.CANCELLED -> openchat.contracts.model.RelationRequestStatus.CANCELLED
            RelationRequestStatus.EXPIRED -> openchat.contracts.model.RelationRequestStatus.EXPIRED
        },
        message = message,
        requesterDisplayName = reqProfile?.displayName,
        recipientDisplayName = recProfile?.displayName,
        requesterAccountNo = runCatching { profiles.accountNoOf(requesterAccountId) }.getOrNull(),
        recipientAccountNo = runCatching { profiles.accountNoOf(recipientAccountId) }.getOrNull(),
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
