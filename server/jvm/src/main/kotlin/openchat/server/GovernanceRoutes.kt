package openchat.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.AccountBanLiftRequest
import openchat.contracts.model.AccountBanRequest
import openchat.contracts.model.AccountBanView
import openchat.contracts.model.AdminReportPage
import openchat.contracts.model.AdminReportView
import openchat.contracts.model.AdminSessionIssued
import openchat.contracts.model.AdminSessionRequest
import openchat.contracts.model.BlockListPage
import openchat.contracts.model.BlockRequest
import openchat.contracts.model.BlockView
import openchat.contracts.model.Meta
import openchat.contracts.model.ModerationActionView
import openchat.contracts.model.ModerationResolutionRequest
import openchat.contracts.model.ReportPage
import openchat.contracts.model.ReportRequest
import openchat.contracts.model.ReportView
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.carriedErrorCode
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.governance.AccountBan
import openchat.governance.AdminAuthService
import openchat.governance.AdminPrincipal
import openchat.governance.BlockResult
import openchat.governance.BlockService
import openchat.governance.CursorKey
import openchat.governance.GovernanceAdminAuthException
import openchat.governance.GovernanceFieldException
import openchat.governance.ModerationActionType
import openchat.governance.ModerationDecision
import openchat.governance.ModerationService
import openchat.governance.Report
import openchat.governance.ReportReasonCode
import openchat.governance.ReportResourceType
import openchat.governance.ReportService
import openchat.governance.ReportStatus
import openchat.persistence.UuidV7
import openchat.contracts.model.ModerationActionType as ContractAction
import openchat.contracts.model.ModerationDecision as ContractDecision
import openchat.contracts.model.ReportReasonCode as ContractReason
import openchat.contracts.model.ReportResourceType as ContractResource
import openchat.contracts.model.ReportStatus as ContractStatus

/**
 * 治理 HTTP 层（FG-17 / FG-14 / CT-17 / CT-14 / FR-GOV-001—005 / SEC-009 / SEC-021 /
 * H17 / AC-13 / AC-37 / T-P6-09）。
 *
 * 判据锚点：
 * - **能力对等**（R06 / 手册 2.12 / CT-21）：举报与屏蔽在 `/api/app/v1` 与 `/api/agent/v1`
 *   是**同一实现**（[governanceV1] 单份代码，仅路径前缀与认证适配层不同），零第二套逻辑；
 * - **双向适用**（FR-GOV-001 / AC-37）：本层不做任何账号类型分支，四种主体组合同一判定；
 * - **管理员面独立**（H08）：`/api/admin/v1` 只接受 [AdminAuthService] 签发的令牌——
 *   设备会话 / Agent 凭证在该前缀下一律 OCH-2001，反之管理员令牌在 app / agent 面无效；
 * - **处置不冒充**（SEC-021 / 本任务 DoD）：管理面处置只写 `moderation_action` 流水 + 举报状态，
 *   不产生任何 message / moment 业务行；
 * - 写面全部走 [executeStandardWrite]（版本门 / 认证 / 幂等 / 限流 / 事务 / 审计同事务），
 *   读面走 [executeStandardRead]；错误经 [respondMappedError] 统一三段封装。
 */
private const val GOVERNANCE_API_VERSION = "v1"

/** 路径参数 report_id / account_id 必须为 UUID v7（契约登记）；非法 OCH-1007。 */
private fun requireGovernanceUuid(call: ApplicationCall, name: String): String {
    val value = call.parameters[name] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("$name 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

/** 游标解码（`created_at|id`，HMAC 验签由 [OpaqueCursorCodec] 保证；畸形 OCH-4004）。 */
private fun decodeCursor(
    codec: OpaqueCursorCodec,
    raw: String?,
): CursorKey? {
    val fields = raw?.takeIf { it.isNotBlank() }?.let { codec.decode(it) } ?: return null
    val createdAt = fields["created_at"] ?: throw RouteInputException(
        "游标缺少 created_at 字段", OchErrorCode.OCH_4004,
    )
    val id = fields["report_id"] ?: fields["account_id"] ?: throw RouteInputException(
        "游标缺少 id 字段", OchErrorCode.OCH_4004,
    )
    return CursorKey(createdAt, id)
}

/** App 面入口（设备会话 + Agent 凭证完整解析）。 */
fun Route.governanceAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    reports: ReportService,
    moderation: ModerationService,
    blocks: BlockService,
    cursorCodec: OpaqueCursorCodec,
    readDefaultLimit: Int,
    maxLimit: Int,
) = governanceV1(
    ApiVersions.APP_V1, pipeline, rateLimiter, authResolver, reports, moderation, blocks,
    cursorCodec, readDefaultLimit, maxLimit,
)

/** Agent 面入口：与 App 面同一实现（R06 / 手册 2.12），仅 Agent 凭证。 */
fun Route.governanceAgentV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    reports: ReportService,
    moderation: ModerationService,
    blocks: BlockService,
    cursorCodec: OpaqueCursorCodec,
    readDefaultLimit: Int,
    maxLimit: Int,
) = governanceV1(
    ApiVersions.AGENT_V1, pipeline, rateLimiter, authResolver, reports, moderation, blocks,
    cursorCodec, readDefaultLimit, maxLimit,
)

private fun Route.governanceV1(
    apiPath: String,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    reports: ReportService,
    moderation: ModerationService,
    blocks: BlockService,
    cursorCodec: OpaqueCursorCodec,
    readDefaultLimit: Int,
    maxLimit: Int,
) {
    route(apiPath) {

        // ---- POST /reports：提交举报（FR-GOV-001 / 003，四种主体组合同一判定） ----
        post("/reports") {
            try {
                val body = parseJsonBody(call, ReportRequest.serializer())
                val resourceType = body.resourceType.toDomain()
                val reasonCode = body.reasonCode.toDomain()
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/reports",
                    pathVersion = GOVERNANCE_API_VERSION,
                    paramFields = listOf("resource_type", "resource_id", "reason_code", "reason_detail", "conversation_id"),
                    paramsDigestSeed = "type=${body.resourceType}|resource=${body.resourceId}" +
                        "|reason=${body.reasonCode}|conversation=${body.conversationId ?: "-"}",
                    resultSerializer = ReportView.serializer(),
                ) { context ->
                    reports.submit(
                        connection = context.connection,
                        reporterAccountId = context.caller.accountId,
                        resourceType = resourceType,
                        resourceId = body.resourceId,
                        reasonCode = reasonCode,
                        reasonDetail = body.reasonDetail,
                        conversationId = body.conversationId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                    ).report.toReportView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /reports：我提交的举报（FR-GOV-003） ----
        get("/reports") {
            try {
                call.executeStandardRead(
                    authResolver = authResolver,
                    allowedQueryParams = setOf("cursor", "limit"),
                    limitDefault = readDefaultLimit,
                    limitMax = maxLimit,
                    cursorCodec = cursorCodec,
                    resultSerializer = ReportPage.serializer(),
                ) { caller, params ->
                    val after = decodeCursor(cursorCodec, params.rawCursor)
                    val rows = reports.listMine(caller.accountId, params.limit, after)
                    val nextCursor = rows.lastOrNull()?.takeIf { rows.size == params.limit }?.let {
                        cursorCodec.encode(linkedMapOf("created_at" to it.createdAt, "report_id" to it.reportId))
                    }
                    ReportPage(items = rows.map { it.toReportView() }, nextCursor = nextCursor) to { this }
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /reports/{report_id}：撤回举报（仅本人，open → withdrawn） ----
        delete("/reports/{report_id}") {
            try {
                val reportId = requireGovernanceUuid(call, "report_id")
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/reports/{report_id}",
                    pathVersion = GOVERNANCE_API_VERSION,
                    paramFields = listOf("report_id"),
                    paramsDigestSeed = "report=$reportId",
                    resultSerializer = ReportView.serializer(),
                ) { context ->
                    reports.withdraw(context.connection, context.caller.accountId, reportId, context.now)
                        .toReportView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /interactions/blocks：屏蔽账号（FR-GOV-004 / FR-CON-009） ----
        post("/interactions/blocks") {
            try {
                val body = parseJsonBody(call, BlockRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/interactions/blocks",
                    pathVersion = GOVERNANCE_API_VERSION,
                    paramFields = listOf("account_id"),
                    paramsDigestSeed = "blocked=${body.accountId}",
                    resultSerializer = BlockView.serializer(),
                ) { context ->
                    blocks.block(
                        blockerAccountId = context.caller.accountId,
                        targetAccountId = body.accountId,
                        now = context.now,
                        source = context.caller.source,
                        traceId = context.requestId,
                    ).toBlockView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /interactions/blocks：我屏蔽的账号列表（FR-GOV-004） ----
        get("/interactions/blocks") {
            try {
                call.executeStandardRead(
                    authResolver = authResolver,
                    allowedQueryParams = setOf("cursor", "limit"),
                    limitDefault = readDefaultLimit,
                    limitMax = maxLimit,
                    cursorCodec = cursorCodec,
                    resultSerializer = BlockListPage.serializer(),
                ) { caller, params ->
                    val after = decodeCursor(cursorCodec, params.rawCursor)
                    val rows = blocks.listMine(caller.accountId, params.limit, after)
                    val nextCursor = rows.lastOrNull()?.takeIf { rows.size == params.limit }?.let {
                        cursorCodec.encode(linkedMapOf("created_at" to (it.blockedAt ?: ""), "account_id" to it.accountId))
                    }
                    BlockListPage(items = rows.map { it.toBlockView() }, nextCursor = nextCursor) to { this }
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /interactions/blocks/{account_id}：解除屏蔽（幂等） ----
        delete("/interactions/blocks/{account_id}") {
            try {
                val accountId = requireGovernanceUuid(call, "account_id")
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/interactions/blocks/{account_id}",
                    pathVersion = GOVERNANCE_API_VERSION,
                    paramFields = listOf("account_id"),
                    paramsDigestSeed = "blocked=$accountId",
                    resultSerializer = BlockView.serializer(),
                ) { context ->
                    blocks.unblock(context.caller.accountId, accountId, context.now).toBlockView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}

// ==================== 管理面（/api/admin/v1，独立鉴权） ====================

/**
 * 管理员面入口（H08 / FG-17）：**只接受 [AdminAuthService] 令牌**。
 *
 * 管理面写操作不经 [WritePipeline]（该管线以账号凭证为调用方主体，管理面没有账号主体），
 * 但审计不缺席：每次写操作在业务事务内追加一条 `api_request` 审计行（`source=admin`、
 * `account_id=null`、`credential_id=管理员令牌标识`），与手册 2.13「管理命令与接口写操作
 * 共用同一审计模型」同口径（D-A-122）。
 */
fun Route.governanceAdminV1(
    db: openchat.persistence.SqliteDatabase,
    adminAuth: AdminAuthService,
    reports: ReportService,
    moderation: ModerationService,
    cursorCodec: OpaqueCursorCodec,
    readDefaultLimit: Int,
    maxLimit: Int,
) {
    val audit = ApiRequestAuditWriter()

    route("/api/admin/v1") {

        // ---- POST /sessions：管理员登录（CFG-05 + 口令 → 无状态 HMAC 令牌） ----
        post("/sessions") {
            try {
                requireAdminVersionHeader(call)
                val body = parseJsonBody(call, AdminSessionRequest.serializer())
                val requestId = call.request.headers["X-Openchat-Request-Id"]
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: UuidV7.generate()
                val idempotencyKey = call.request.headers["X-Openchat-Idempotency-Key"]
                    ?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw RouteInputException("缺少幂等键（OCH-1002）", OchErrorCode.OCH_1002)
                val client = call.request.headers["X-Openchat-Client"]
                val issuedAt = openchat.persistence.UtcClock.now()
                val (token, expiresAt) = try {
                    adminAuth.issueToken(body.username, body.password, issuedAt)
                } catch (exc: Throwable) {
                    recordFailureAuditQuietly(
                        db,
                        audit,
                        auditRecord(
                            requestId, null, null, "POST /api/admin/v1/sessions",
                            carriedCode(exc), idempotencyKey, client, listOf("username"), issuedAt,
                        ),
                    )
                    throw exc
                }
                recordSuccessAuditQuietly(
                    db,
                    audit,
                    auditRecord(
                        requestId, null, "admin-token:${body.username}", "POST /api/admin/v1/sessions",
                        "ok", idempotencyKey, client, listOf("username"), issuedAt,
                    ),
                )
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = requestId, apiVersion = GOVERNANCE_API_VERSION),
                    AdminSessionIssued(adminToken = token, expiresAt = expiresAt),
                    AdminSessionIssued.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // 受保护治理管理路由统一挂在 requireAdminAuth 透明子路由下（POST /sessions 登录路由除外）
        route("/moderation") {
            requireAdminAuth(adminAuth, GOVERNANCE_API_VERSION) {

            // ---- GET /moderation/reports：举报队列（FG-17 / CT-17） ----
            get("/reports") {
                try {
                    val unregistered = call.request.queryParameters.names()
                        .filterNot { it in setOf("status", "cursor", "limit") }
                    if (unregistered.isNotEmpty()) {
                        throw RouteInputException(
                            "查询参数未登记（OCH-1005）: ${unregistered.sorted().joinToString(", ")}",
                            OchErrorCode.OCH_1005,
                        )
                    }
                    val limit = call.request.queryParameters["limit"]?.let {
                        val parsed = it.toLongOrNull() ?: throw RouteInputException(
                            "limit 必须为正整数: $it", OchErrorCode.OCH_1007,
                        )
                        if (parsed < 1) throw RouteInputException("limit 必须为正整数: $it", OchErrorCode.OCH_1007)
                        if (parsed > maxLimit) throw RouteInputException(
                            "limit 超过上限 $maxLimit: $parsed", OchErrorCode.OCH_1004,
                        )
                        parsed.toInt()
                    } ?: readDefaultLimit
                    val statusFilter = call.request.queryParameters["status"]?.trim()?.takeIf { it.isNotEmpty() }
                        ?.let { ReportStatus.fromWire(it) }
                    val after = decodeCursor(cursorCodec, call.request.queryParameters["cursor"])
                    val rows = reports.listForAdmin(statusFilter, limit, after)
                    val nextCursor = rows.lastOrNull()?.takeIf { rows.size == limit }?.let {
                        cursorCodec.encode(linkedMapOf("created_at" to it.createdAt, "report_id" to it.reportId))
                    }
                    val requestId = call.request.headers["X-Openchat-Request-Id"]
                        ?.trim()?.takeIf { it.isNotEmpty() } ?: UuidV7.generate()
                    call.respondEnvelope(
                        HttpStatusCode.OK,
                        Meta(requestId = requestId, apiVersion = GOVERNANCE_API_VERSION),
                        AdminReportPage(items = rows.map { it.toAdminReportView() }, nextCursor = nextCursor),
                        AdminReportPage.serializer(),
                    )
                } catch (exc: Throwable) {
                    call.respondMappedError(exc)
                }
            }

            // ---- POST /moderation/reports/{report_id}/resolution：处置（处置不冒充） ----
            post("/reports/{report_id}/resolution") {
                try {
                    val requestId = call.request.headers["X-Openchat-Request-Id"]
                        ?.trim()?.takeIf { it.isNotEmpty() } ?: UuidV7.generate()
                    val idempotencyKey = call.request.headers["X-Openchat-Idempotency-Key"]
                        ?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw RouteInputException("缺少幂等键（OCH-1002）", OchErrorCode.OCH_1002)
                    val client = call.request.headers["X-Openchat-Client"]
                    val reportId = requireGovernanceUuid(call, "report_id")
                    val principal = call.adminPrincipal()
                    val body = parseJsonBody(call, ModerationResolutionRequest.serializer())
                    val decision = body.decision.toDomain()
                    val action = body.action?.toDomain()
                    val now = openchat.persistence.UtcClock.now()
                    val actionRow = db.transaction { connection ->
                        val result = moderation.resolve(
                            connection = connection,
                            reportId = reportId,
                            decision = decision,
                            action = action,
                            reason = body.reason,
                            actedBy = principal.accountId,
                            credentialId = principal.credentialRef,
                            occurredAt = now,
                        )
                        audit.record(
                            connection,
                            auditRecord(
                                requestId, principal.accountId, principal.credentialRef,
                                "POST /api/admin/v1/moderation/reports/{report_id}/resolution", "ok",
                                idempotencyKey, client, listOf("decision", "action", "reason"), now,
                            ),
                        )
                        result
                    }
                    val view = actionRow?.toModerationView()
                        ?: ModerationActionView(
                            actionId = reportId,
                            reportId = reportId,
                            action = ContractAction.WARN,
                            targetAccountId = null,
                            reason = body.reason,
                            occurredAt = now,
                        )
                    call.respondEnvelope(
                        HttpStatusCode.OK,
                        Meta(requestId = requestId, apiVersion = GOVERNANCE_API_VERSION),
                        view,
                        ModerationActionView.serializer(),
                    )
                } catch (exc: Throwable) {
                    call.respondMappedError(exc)
                }
            }

            // ---- POST /moderation/accounts/{account_id}/ban：封禁（即时生效） ----
            post("/accounts/{account_id}/ban") {
                try {
                    val requestId = call.request.headers["X-Openchat-Request-Id"]
                        ?.trim()?.takeIf { it.isNotEmpty() } ?: UuidV7.generate()
                    val idempotencyKey = call.request.headers["X-Openchat-Idempotency-Key"]
                        ?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw RouteInputException("缺少幂等键（OCH-1002）", OchErrorCode.OCH_1002)
                    val client = call.request.headers["X-Openchat-Client"]
                    val accountId = requireGovernanceUuid(call, "account_id")
                    val principal = call.adminPrincipal()
                    val body = parseJsonBody(call, AccountBanRequest.serializer())
                    val now = openchat.persistence.UtcClock.now()
                    val ban = db.transaction { connection ->
                        val result = moderation.banAccount(
                            connection = connection,
                            accountId = accountId,
                            reportId = body.reportId,
                            reason = body.reason,
                            actedBy = principal.accountId,
                            credentialId = principal.credentialRef,
                            now = now,
                        )
                        audit.record(
                            connection,
                            auditRecord(
                                requestId, principal.accountId, principal.credentialRef,
                                "POST /api/admin/v1/moderation/accounts/{account_id}/ban", "ok",
                                idempotencyKey, client, listOf("report_id", "reason"), now,
                            ),
                        )
                        result
                    }
                    call.respondEnvelope(
                        HttpStatusCode.OK,
                        Meta(requestId = requestId, apiVersion = GOVERNANCE_API_VERSION),
                        ban.toBanView(),
                        AccountBanView.serializer(),
                    )
                } catch (exc: Throwable) {
                    call.respondMappedError(exc)
                }
            }

            // ---- DELETE /moderation/accounts/{account_id}/ban：解封（追加反向处置） ----
            delete("/accounts/{account_id}/ban") {
                try {
                    val requestId = call.request.headers["X-Openchat-Request-Id"]
                        ?.trim()?.takeIf { it.isNotEmpty() } ?: UuidV7.generate()
                    val idempotencyKey = call.request.headers["X-Openchat-Idempotency-Key"]
                        ?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw RouteInputException("缺少幂等键（OCH-1002）", OchErrorCode.OCH_1002)
                    val client = call.request.headers["X-Openchat-Client"]
                    val accountId = requireGovernanceUuid(call, "account_id")
                    val principal = call.adminPrincipal()
                    val body = parseJsonBody(call, AccountBanLiftRequest.serializer())
                    val now = openchat.persistence.UtcClock.now()
                    val ban = db.transaction { connection ->
                        val result = moderation.liftBan(
                            connection = connection,
                            accountId = accountId,
                            reason = body.reason,
                            actedBy = principal.accountId,
                            now = now,
                        )
                        audit.record(
                            connection,
                            auditRecord(
                                requestId, principal.accountId, principal.credentialRef,
                                "DELETE /api/admin/v1/moderation/accounts/{account_id}/ban", "ok",
                                idempotencyKey, client, listOf("reason"), now,
                            ),
                        )
                        result
                    }
                    call.respondEnvelope(
                        HttpStatusCode.OK,
                        Meta(requestId = requestId, apiVersion = GOVERNANCE_API_VERSION),
                        ban.toBanView(),
                        AccountBanView.serializer(),
                    )
                } catch (exc: Throwable) {
                    call.respondMappedError(exc)
                }
            }
            }
        }
    }
}

/** 管理面版本门（手册 2.3：头与路径主版本不一致 OCH-4003，不静默降级）。 */
private fun requireAdminVersionHeader(call: ApplicationCall) {
    val headerVersion = call.request.headers["X-Openchat-Api-Version"]
    if (headerVersion?.trim() != GOVERNANCE_API_VERSION) {
        throw RouteInputException(
            "X-Openchat-Api-Version 头缺失或与路径主版本 $GOVERNANCE_API_VERSION 不一致: " +
                (headerVersion?.trim() ?: "<缺失>"),
            OchErrorCode.OCH_4003,
        )
    }
}

private fun carriedCode(exc: Throwable): String =
    carriedErrorCode(exc)?.code ?: OchErrorCode.OCH_7002.code

private fun auditRecord(
    requestId: String,
    accountId: String?,
    credentialId: String?,
    endpoint: String,
    result: String,
    idempotencyKey: String?,
    client: String?,
    paramFields: List<String>,
    occurredAt: String,
): ApiRequestAuditWriter.Record = ApiRequestAuditWriter.Record(
    requestId = requestId,
    accountId = accountId,
    credentialId = credentialId,
    source = openchat.contracts.model.Source.ADMIN,
    endpoint = endpoint,
    result = result,
    idempotencyKey = idempotencyKey,
    serverSeq = null,
    client = client,
    paramFields = paramFields,
    paramsDigest = java.security.MessageDigest.getInstance("SHA-256")
        .digest((requestId + endpoint + result).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) },
    occurredAt = occurredAt,
)

// ---------------- 视图映射（契约 DTO ↔ 领域模型） ----------------

/**
 * 枚举跨层映射：域枚举是「持久化四态 / 五态封闭清单」的事实源，契约枚举是生成物（只读）。
 * 两侧一一对应但不可互转（生成物禁止手改），故逐值显式映射——新增取值时编译器会报错，
 * 不会静默漏配（白名单硬门禁的反向守卫）。
 */
// 反向映射（契约 DTO → 域枚举）：同样逐值显式，编译器兜底防漏配。
private fun ContractResource.toDomain(): ReportResourceType = when (this) {
    ContractResource.MESSAGE -> ReportResourceType.MESSAGE
    ContractResource.MOMENT -> ReportResourceType.MOMENT
    ContractResource.ACCOUNT -> ReportResourceType.ACCOUNT
}

private fun ContractReason.toDomain(): ReportReasonCode = when (this) {
    ContractReason.SPAM -> ReportReasonCode.SPAM
    ContractReason.HARASSMENT -> ReportReasonCode.HARASSMENT
    ContractReason.ILLEGAL -> ReportReasonCode.ILLEGAL
    ContractReason.IMPERSONATION -> ReportReasonCode.IMPERSONATION
    ContractReason.OTHER -> ReportReasonCode.OTHER
}

private fun ContractDecision.toDomain(): ModerationDecision = when (this) {
    ContractDecision.RESOLVED -> ModerationDecision.RESOLVED
    ContractDecision.DISMISSED -> ModerationDecision.DISMISSED
}

private fun ContractAction.toDomain(): ModerationActionType = when (this) {
    ContractAction.WARN -> ModerationActionType.WARN
    ContractAction.REMOVE_CONTENT -> ModerationActionType.REMOVE_CONTENT
    ContractAction.MUTE -> ModerationActionType.MUTE
    ContractAction.SUSPEND -> ModerationActionType.SUSPEND
    ContractAction.BAN -> ModerationActionType.BAN
}

private fun reportStatusToContract(value: ReportStatus): ContractStatus = when (value) {
    ReportStatus.OPEN -> ContractStatus.OPEN
    ReportStatus.RESOLVED -> ContractStatus.RESOLVED
    ReportStatus.DISMISSED -> ContractStatus.DISMISSED
    ReportStatus.WITHDRAWN -> ContractStatus.WITHDRAWN
}

private fun reportResourceToContract(value: ReportResourceType): ContractResource = when (value) {
    ReportResourceType.MESSAGE -> ContractResource.MESSAGE
    ReportResourceType.MOMENT -> ContractResource.MOMENT
    ReportResourceType.ACCOUNT -> ContractResource.ACCOUNT
}

private fun reportReasonToContract(value: ReportReasonCode): ContractReason = when (value) {
    ReportReasonCode.SPAM -> ContractReason.SPAM
    ReportReasonCode.HARASSMENT -> ContractReason.HARASSMENT
    ReportReasonCode.ILLEGAL -> ContractReason.ILLEGAL
    ReportReasonCode.IMPERSONATION -> ContractReason.IMPERSONATION
    ReportReasonCode.OTHER -> ContractReason.OTHER
}

private fun moderationActionToContract(value: ModerationActionType): ContractAction = when (value) {
    ModerationActionType.WARN -> ContractAction.WARN
    ModerationActionType.REMOVE_CONTENT -> ContractAction.REMOVE_CONTENT
    ModerationActionType.MUTE -> ContractAction.MUTE
    ModerationActionType.SUSPEND -> ContractAction.SUSPEND
    ModerationActionType.BAN -> ContractAction.BAN
}

private fun Report.toReportView() = ReportView(
    reportId = reportId,
    reportStatus = reportStatusToContract(status),
    resourceType = reportResourceToContract(resourceType),
    resourceId = resourceId,
    reasonCode = reportReasonToContract(reasonCode),
    createdAt = createdAt,
)

private fun Report.toAdminReportView() = AdminReportView(
    reportId = reportId,
    reportStatus = reportStatusToContract(status),
    resourceType = reportResourceToContract(resourceType),
    resourceId = resourceId,
    conversationId = conversationId,
    reporterAccountId = reporterAccountId,
    targetAccountId = targetAccountId,
    reasonCode = reportReasonToContract(reasonCode),
    reasonDetail = reasonDetail,
    createdAt = createdAt,
    resolvedAt = if (status == ReportStatus.OPEN) null else updatedAt,
)

private fun BlockResult.toBlockView() = BlockView(
    accountId = accountId,
    blocked = blocked,
    blockedAt = blockedAt,
)

private fun AccountBan.toBanView() = AccountBanView(
    accountId = accountId,
    banned = active,
    bannedAt = bannedAt,
    liftedAt = liftedAt,
    reason = banReason,
)

private fun openchat.governance.ModerationAction.toModerationView() = ModerationActionView(
    actionId = actionId,
    reportId = reportId,
    action = moderationActionToContract(action),
    targetAccountId = targetAccountId,
    reason = reason,
    occurredAt = occurredAt,
)
