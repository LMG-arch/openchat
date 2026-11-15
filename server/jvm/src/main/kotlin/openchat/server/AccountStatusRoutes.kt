package openchat.server

import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.route
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source as ContractSource
import openchat.contracts.model.AccountStatusView
import openchat.contracts.model.PresenceState as ContractPresenceState
import openchat.contracts.model.PresenceUpdateState
import openchat.contracts.model.UpdateAccountStatusRequest
import openchat.core.account.AccountPresence
import openchat.core.account.AccountPresenceService
import openchat.core.account.PresenceState as DomainPresenceState
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline

/**
 * `/api/app/v1` + `/api/agent/v1` 账号在线状态 HTTP 层
 * （T-P6-06 / FG-05 / CT-05 / CT-21 / FR-STS-001 / 002）。
 *
 * 判据锚点：
 * - **只能读写调用者自身状态**：路径不带 account_id，账号恒取自认证后的
 *   `caller.accountId`——不存在任何读写他人状态的入口，从形状上消灭水平越权
 *   （SEC-012 / SEC-015；D-A-110）；
 * - **能力对等**（R06 / 手册 2.12 / CT-21）：App 面与 Agent 面同一实现 [accountStatusV1]，
 *   差异只在认证适配层；账号类型不改变任何阈值与能力（SEC-023）；
 * - **FR-STS-001**：状态变更必须生成事件并记录来源——写面走 [executeStandardWrite]
 *   八步管线（幂等 / 限流 / 审计 / 序号 / 事件同事务），事件为既有登记的
 *   `account.status_changed`，接收面 = 账号自身，载荷含 status / visible / source / changed_at；
 * - **FR-STS-002**：离线 / 隐身只改变在线可见性与推送行为，不删除任何业务数据、
 *   不改变任何授权与投递判定；`visible` 由领域层 [AccountPresenceService.isVisible] 单点派生，
 *   路由层不自行判定（`offline` 与 `invisible` 对外同形）；
 * - 不新增错误码：非法 status 取值 OCH-1007（字段范围，由契约枚举 + 输入门拒绝），
 *   已注销账号设状态 OCH-1007（领域 [openchat.core.account.AccountStateException]
 *   携带的既有码），认证类错误沿用 401 / 403。
 */
private const val STATUS_API_VERSION = "v1"

/** App 面入口（设备会话 + Agent 凭证完整解析）。 */
fun Route.accountStatusAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    presence: AccountPresenceService,
) = accountStatusV1(ApiVersions.APP_V1, pipeline, rateLimiter, authResolver, presence)

/** Agent 面入口：与 App 面同一实现（R06 / 手册 2.12），仅 Agent 凭证。 */
fun Route.accountStatusAgentV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    presence: AccountPresenceService,
) = accountStatusV1(ApiVersions.AGENT_V1, pipeline, rateLimiter, authResolver, presence)

private fun Route.accountStatusV1(
    apiPath: String,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    presence: AccountPresenceService,
) {
    route(apiPath) {

        // ---- GET /accounts/status：读取自身在线状态（FR-STS-001） ----
        get("/accounts/status") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = emptySet(),
                limitDefault = 1,
                limitMax = 1,
                cursorCodec = OpaqueCursorCodec("account-status".toByteArray()),
                resultSerializer = AccountStatusView.serializer(),
            ) { caller, _ ->
                val record = presence.byId(caller.accountId)
                record.toView(presence) to { this }
            }
        }

        // ---- PATCH /accounts/status：变更自身在线状态（FR-STS-001 / 002） ----
        patch("/accounts/status") {
            try {
                val body = parseJsonBody(call, UpdateAccountStatusRequest.serializer())
                val target = when (body.status) {
                    PresenceUpdateState.ONLINE -> DomainPresenceState.ONLINE
                    PresenceUpdateState.OFFLINE -> DomainPresenceState.OFFLINE
                    PresenceUpdateState.INVISIBLE -> DomainPresenceState.INVISIBLE
                }
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "PATCH $apiPath/accounts/status",
                    pathVersion = STATUS_API_VERSION,
                    paramFields = listOf("status"),
                    paramsDigestSeed = "status=${body.status.name.lowercase()}",
                    resultSerializer = AccountStatusView.serializer(),
                ) { context ->
                    val changed = presence.setPresenceInWrite(
                        connection = context.connection,
                        accountId = context.caller.accountId,
                        state = target,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        writeServerSeq = context.serverSeq,
                        traceId = context.requestId,
                        now = context.now,
                    )
                    changed.toView(presence)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}

/**
 * 领域状态 → 契约视图。`visible` 由领域层单点派生（offline 与 invisible 对外同形），
 * `source` 为本次变更的真实调用来源（FR-STS-001「记录来源」）。
 */
private fun AccountPresence.toView(presence: AccountPresenceService): AccountStatusView =
    AccountStatusView(
        accountId = accountId,
        status = when (presenceState) {
            DomainPresenceState.ONLINE -> ContractPresenceState.ONLINE
            DomainPresenceState.OFFLINE -> ContractPresenceState.OFFLINE
            DomainPresenceState.INVISIBLE -> ContractPresenceState.INVISIBLE
            DomainPresenceState.DEACTIVATING -> ContractPresenceState.DEACTIVATING
        },
        visible = presence.isVisible(presenceState),
        source = ContractSource.entries.firstOrNull { it.name.lowercase() == source }
            ?: throw RouteInputException("source 取值非法（契约登记枚举）: $source", OchErrorCode.OCH_1007),
        changedAt = updatedAt,
    )
