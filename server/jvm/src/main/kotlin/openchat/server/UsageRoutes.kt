package openchat.server

import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import openchat.contracts.ApiVersions
import openchat.contracts.model.UsagePage
import openchat.contracts.model.UsageRequestView
import openchat.core.infra.ApiRequestAuditReader
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter

/**
 * `/api/agent/v1/usage` 自身用量与审计查询 HTTP 层（规格 12.2 第 12 项 / 手册 2.13
 * 查询面 / T-P2-09 / CHG-008）。
 *
 * 判据锚点：
 * - 手册 2.13「审计查询只返回调用方有权查看的范围」：服务端按调用账号过滤 api_request
 *   审计行，无跨账号查询面；管理命令审计行（account_id 为空）不在本面出现；
 * - 审计行覆盖到达认证之后的每个请求（成功 ok / 失败 OCH- 码，D-A-026）；读路由不经
 *   标准写管线不产生审计行，本查询面如实反映该口径（契约 description 同口径登记）；
 * - 按 request_id（UUID v7，字典序 = 时间单调序）升序 keyset 游标分页（手册 2.6）；
 * - 仅 Agent 凭证（agentOnly 装配侧保证，设备会话 OCH-2001）；
 * - 读路由输入门与 AppRoutes 同口径（版本门 / 查询参数白名单 OCH-1005 / limit CFG-40
 *   上限 OCH-1004 / 游标验签 OCH-4004）。
 */
fun Route.agentUsageV1(
    authResolver: CallerAuthResolver,
    auditReader: ApiRequestAuditReader,
    cursorCodec: OpaqueCursorCodec,
    maxLimit: Int,
) {
    route("${ApiVersions.AGENT_V1}/usage") {
        get {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = setOf("cursor", "limit"),
                limitDefault = 100,
                limitMax = maxLimit,
                cursorCodec = cursorCodec,
                resultSerializer = UsagePage.serializer(),
            ) { caller, params ->
                val afterId = params.cursorFields?.get("a")
                if (params.cursorFields != null && afterId == null) {
                    throw OpaqueCursorCodec.CursorInvalidException("游标载荷字段不完整")
                }
                val fetched = auditReader.forAccount(caller.accountId, afterId ?: "", params.limit + 1)
                val hasMore = fetched.size > params.limit
                val pageItems = fetched.take(params.limit)
                val data = UsagePage(
                    items = pageItems.map { row ->
                        UsageRequestView(
                            requestId = row.requestId,
                            endpoint = row.endpoint,
                            result = row.result,
                            idempotencyKey = row.idempotencyKey,
                            serverSeq = row.serverSeq,
                            occurredAt = row.occurredAt,
                        )
                    },
                )
                data to {
                    copy(
                        cursor = params.rawCursor,
                        hasMore = hasMore,
                        nextCursor = if (hasMore && pageItems.isNotEmpty()) {
                            cursorCodec.encode(mapOf("k" to "usage", "a" to pageItems.last().requestId))
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }
}
