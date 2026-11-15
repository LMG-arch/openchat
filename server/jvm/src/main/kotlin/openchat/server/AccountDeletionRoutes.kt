package openchat.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.AccountDeletionView
import openchat.contracts.model.DeletionConfirmationIssued
import openchat.contracts.model.DeletionStatus as ContractDeletionStatus
import openchat.core.account.AccountDeletion
import openchat.core.account.AccountDeletionService
import openchat.core.account.DeletionStatus as DomainDeletionStatus
import openchat.core.account.IssuedConfirmation
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock

/**
 * `/api/app/v1` + `/api/agent/v1` 账号自助注销 HTTP 层
 * （T-P6-07 / FR-STS-003 / FR-STS-004 / FR-ACC-016 / CFG-29 / H15 / 13.7 / 附录 K）。
 *
 * 判据锚点：
 * - **不强制真人二次确认**（FR-STS-003）：二次确认是**机器可校验的第二步**（一次性确认凭证），
 *   不是人工审批环节；Agent 与真人同一四条能力，无任何类型分档（SEC-023）；
 * - **路径不带 account_id**：四条能力都只能作用于调用者自身，从形状上消灭水平越权
 *   （SEC-012 / SEC-015，T-P6-06 同口径）；
 * - **能力对等**（R06 / 手册 2.12 / CT-21）：App 面与 Agent 面同一实现 [accountDeletionV1]，
 *   差异只在认证适配层；
 * - **写面走标准写管线**（幂等 / 限流 / 审计 / 序号 / 事件同事务）：签发确认凭证、正式申请、
 *   撤销三条都是写路由；事件为既有登记的 `account.deletion_started` / `deletion_completed`，
 *   接收面 = 账号自身（零新增事件类型）；
 * - **读面惰性推进**（D-A-113）：GET 在返回前把已到期的冷却推进完成——「到期未撤销即完成」
 *   不依赖调用者再回来，后台轮次另有一路。
 */
private const val DELETION_API_VERSION = "v1"

/** 不可恢复提示原文（FR-STS-004 强制展示；服务端下发以免各客户端自行拟稿产生漂移）。 */
internal const val IRREVERSIBLE_NOTICE: String =
    "注销不可恢复：冷却期结束后账号进入已注销终态，全部 Agent 凭证与设备会话立即吊销，" +
        "账号资料、关系、动态、媒体与群成员资格会被清理，且无法通过任何接口恢复。" +
        "冷却期内可随时撤销本次申请；平台不会替你做决定，也不会要求真人二次确认。"

/** 影响范围（机器可读清单，供 Agent 自行判断；平台不替 Agent 做决定，FR-STS-003）。 */
internal val AFFECTED_SCOPE: List<String> = listOf(
    "account_profile", "account_remark", "relation", "relation_request", "relation_block",
    "moment", "moment_media", "moment_comment", "moment_like", "moment_draft",
    "media_asset", "group_member", "agent_credential", "device_session",
    "password_credential", "agent_subscription", "message_read_position",
)

/** App 面入口（设备会话 + Agent 凭证完整解析）。 */
fun Route.accountDeletionAppV1(
    db: SqliteDatabase,
    deletions: AccountDeletionService,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
) = accountDeletionV1(ApiVersions.APP_V1, db, deletions, pipeline, rateLimiter, authResolver)

/** Agent 面入口：与 App 面同一实现（R06 / 手册 2.12），仅 Agent 凭证。 */
fun Route.accountDeletionAgentV1(
    db: SqliteDatabase,
    deletions: AccountDeletionService,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
) = accountDeletionV1(ApiVersions.AGENT_V1, db, deletions, pipeline, rateLimiter, authResolver)

private fun Route.accountDeletionV1(
    apiPath: String,
    db: SqliteDatabase,
    deletions: AccountDeletionService,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
) {
    route(apiPath) {

        // ---- POST /accounts/deletion/confirmation：签发幂等二次确认凭证（FR-STS-004 / H15） ----
        post("/accounts/deletion/confirmation") {
            try {
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/accounts/deletion/confirmation",
                    pathVersion = DELETION_API_VERSION,
                    paramFields = emptyList(),
                    paramsDigestSeed = "scope=deletion_confirmation",
                    resultSerializer = DeletionConfirmationIssued.serializer(),
                ) { context ->
                    val issued = deletions.issueConfirmation(
                        connection = context.connection,
                        accountId = context.caller.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                    )
                    issued.toView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /accounts/deletion：正式申请注销并进入冷却期（FR-STS-004 / CFG-29） ----
        post("/accounts/deletion") {
            try {
                val body = parseJsonBody(call, openchat.contracts.model.AccountDeletionRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/accounts/deletion",
                    pathVersion = DELETION_API_VERSION,
                    paramFields = listOf("confirmation_token"),
                    paramsDigestSeed = "confirmation_token=${body.confirmationToken}",
                    resultSerializer = AccountDeletionView.serializer(),
                ) { context ->
                    deletions.requestDeletion(
                        connection = context.connection,
                        accountId = context.caller.accountId,
                        confirmationToken = body.confirmationToken,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        writeServerSeq = context.serverSeq,
                        traceId = context.requestId,
                        now = context.now,
                    ).toView(context.now)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /accounts/deletion：冷却期内撤销申请（AC-36 / CFG-29） ----
        delete("/accounts/deletion") {
            try {
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/accounts/deletion",
                    pathVersion = DELETION_API_VERSION,
                    paramFields = emptyList(),
                    paramsDigestSeed = "scope=deletion_cancel",
                    resultSerializer = AccountDeletionView.serializer(),
                ) { context ->
                    deletions.cancel(
                        connection = context.connection,
                        accountId = context.caller.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                    )
                    // 撤销后回到「无进行中注销」形态（status = none）
                    emptyView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /accounts/deletion：读取自身注销状态（FR-STS-004 / 13.7） ----
        get("/accounts/deletion") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = emptySet(),
                limitDefault = 1,
                limitMax = 1,
                cursorCodec = OpaqueCursorCodec("account-deletion".toByteArray()),
                resultSerializer = AccountDeletionView.serializer(),
            ) { caller, _ ->
                // D-A-113 惰性推进：到期未撤销即完成，不依赖调用者再回来
                if (caller.accountId.isNotBlank()) {
                    runCatching { deletions.completeDue(UtcClock.now()) }
                }
                val now = UtcClock.now()
                val current = deletions.findByAccount(caller.accountId)
                (current?.toView(now) ?: emptyView()) to { this }
            }
        }
    }
}

/** 领域申请行 → 契约视图。 */
private fun AccountDeletion.toView(now: String): AccountDeletionView = AccountDeletionView(
    status = when (status) {
        DomainDeletionStatus.COOLING -> ContractDeletionStatus.COOLING
        DomainDeletionStatus.COMPLETED -> ContractDeletionStatus.COMPLETED
    },
    startedAt = startedAt,
    cooldownEndsAt = cooldownEndsAt,
    cooldownSeconds = cooldownSeconds,
    remainingSeconds = remainingSeconds(now),
    completedAt = completedAt,
    irreversibleNotice = IRREVERSIBLE_NOTICE,
)

/** 无进行中注销申请（读取 / 撤销后同一形态）。 */
private fun emptyView(): AccountDeletionView = AccountDeletionView(
    status = ContractDeletionStatus.NONE,
    irreversibleNotice = IRREVERSIBLE_NOTICE,
)

private fun IssuedConfirmation.toView(): DeletionConfirmationIssued = DeletionConfirmationIssued(
    confirmationToken = confirmationToken,
    expiresAt = expiresAt,
    irreversibleNotice = IRREVERSIBLE_NOTICE,
    affectedScope = AFFECTED_SCOPE,
)
