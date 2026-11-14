package openchat.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Meta
import openchat.contracts.model.WebhookDeliveryListPage
import openchat.contracts.model.WebhookDeliveryView
import openchat.contracts.model.WebhookReplayResult
import openchat.contracts.model.WebhookSubscribeRequest
import openchat.contracts.model.WebhookSubscriptionListPage
import openchat.contracts.model.WebhookSubscriptionView
import openchat.core.event.AgentSubscriptionService
import openchat.core.event.SubscriptionRow
import openchat.core.event.WebhookDeliveryService
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.persistence.UuidV7

/**
 * `/api/agent/v1/webhooks` 事件订阅与投递管理 HTTP 层（FG-15 / CT-15 / T-P2-09 / CHG-008）。
 *
 * 判据锚点：
 * - 规格 12.2 第 11 项「管理 Webhook 或 WebSocket 事件订阅、查询投递、确认或重放事件」；
 * - url 强制 https 于创建侧（D-A-050 补齐，规格 7.8；运行期非法目标首投即死信兜底不变）；
 * - event_types 过滤清单必须全部为登记事件 id（CK-04），清单只收窄 Webhook 投递面
 *   （D-A-054）；投递行只服务 Webhook 通道（WebSocket 连接驱动直读 event 表）；
 * - 手工补投只对本人死信行适用（D-A-048：重置预算、同一事件 ID 不产生新投递行 H20）；
 *   补投转换发射 agent.webhook_status_changed（T-P2-08 / D-A-055，同源豁免不经本通道投递）；
 * - 写路由经标准写管线（幂等键必填，计划书 4.2）；仅 Agent 凭证（agentOnly 装配侧保证，
 *   设备会话 OCH-2001）；
 * - 输入门与 AppRoutes 同口径（版本门 / 输入解析先于管线认证，D-A-037）。
 */

/** 路径参数 event_id 必须 UUID v7（契约登记）；非法 OCH-1007。 */
private fun requireEventId(call: ApplicationCall): String {
    val value = call.parameters["event_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("event_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

private fun SubscriptionRow.toView(): WebhookSubscriptionView = WebhookSubscriptionView(
    subscriptionId = subscriptionId,
    channel = channel,
    status = status,
    targetConfig = runCatching { Json.parseToJsonElement(targetConfig) }.getOrDefault(buildJsonObject {}),
    eventTypes = eventTypes ?: emptyList(),
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private fun openchat.core.event.AccountDeliveryRow.toView(): WebhookDeliveryView = WebhookDeliveryView(
    eventId = delivery.eventId,
    subscriptionId = delivery.subscriptionId,
    eventType = eventType,
    serverSeq = serverSeq,
    status = delivery.status,
    attempts = delivery.attempts.toLong(),
    nextRetryAt = delivery.nextRetryAt,
    error = delivery.error,
    createdAt = delivery.createdAt,
    updatedAt = delivery.updatedAt,
)

fun Route.agentWebhookV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: openchat.core.infra.CallerAuthResolver,
    subscriptions: AgentSubscriptionService,
    deliveries: WebhookDeliveryService,
    events: openchat.core.event.EventService,
    cursorCodec: OpaqueCursorCodec,
    maxLimit: Int,
) {
    route("${ApiVersions.AGENT_V1}/webhooks") {

        // ---- GET /subscriptions：本人订阅列表（附录 F；规格 12.2 第 11 项） ----
        get("/subscriptions") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = emptySet(),
                limitDefault = 0,
                limitMax = maxLimit,
                cursorCodec = cursorCodec,
                resultSerializer = WebhookSubscriptionListPage.serializer(),
            ) { caller, _ ->
                val items = subscriptions.forAccount(caller.accountId).map { it.toView() }
                WebhookSubscriptionListPage(items = items) to { this }
            }
        }

        // ---- POST /subscriptions：创建 webhook 订阅（url 强制 https D-A-050） ----
        post("/subscriptions") {
            try {
                val body = parseJsonBody(call, WebhookSubscribeRequest.serializer())
                val targetConfig = buildJsonObject {
                    put("url", body.url)
                }.toString()
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $ApiVersions.AGENT_V1/webhooks/subscriptions",
                    paramFields = listOf("url", "event_types"),
                    paramsDigestSeed = "url=${body.url}|event_types=${body.eventTypes?.joinToString(",") ?: "-"}",
                    resultSerializer = WebhookSubscriptionView.serializer(),
                ) { context ->
                    // https / 通道 / 过滤清单守卫在领域层实时判定（OCH-1007 / CK-04）
                    subscriptions.create(
                        accountId = context.caller.accountId,
                        channel = "webhook",
                        targetConfig = targetConfig,
                        eventTypes = body.eventTypes,
                        now = context.now,
                    ).toView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /deliveries：本人投递记录（附录 E；按事件 server_seq 升序 keyset 分页） ----
        get("/deliveries") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = setOf("cursor", "limit"),
                limitDefault = 100,
                limitMax = maxLimit,
                cursorCodec = cursorCodec,
                resultSerializer = WebhookDeliveryListPage.serializer(),
            ) { caller, params ->
                val afterSeq = params.cursorFields?.get("a")?.toLongOrNull()
                if (params.cursorFields != null && afterSeq == null) {
                    throw OpaqueCursorCodec.CursorInvalidException("游标载荷字段不完整")
                }
                val fetched = events.deliveriesForAccount(caller.accountId, afterSeq ?: 0L, params.limit + 1)
                val hasMore = fetched.size > params.limit
                val pageItems = fetched.take(params.limit)
                val data = WebhookDeliveryListPage(items = pageItems.map { it.toView() })
                data to {
                    copy(
                        cursor = params.rawCursor,
                        hasMore = hasMore,
                        nextCursor = if (hasMore && pageItems.isNotEmpty()) {
                            cursorCodec.encode(mapOf("k" to "dlv", "a" to pageItems.last().serverSeq.toString()))
                        } else {
                            null
                        },
                    )
                }
            }
        }

        // ---- POST /deliveries/{event_id}/replay：手工补投死信（D-A-048 / H20） ----
        post("/deliveries/{event_id}/replay") {
            try {
                val eventId = requireEventId(call)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $ApiVersions.AGENT_V1/webhooks/deliveries/{event_id}/replay",
                    paramFields = listOf("event_id"),
                    paramsDigestSeed = "event_id=$eventId",
                    resultSerializer = WebhookReplayResult.serializer(),
                ) { context ->
                    // 只补投调用账号名下订阅的死信行（服务端过滤）；无本人投递行
                    // OCH-3001、无死信态 OCH-4005；补投转换发射状态事件由领域层同事务
                    // 完成（D-A-055）；requeueOwned 返回本次重置为 requeued 的联查行
                    WebhookReplayResult(
                        items = deliveries.requeueOwned(eventId, context.caller.accountId, now = context.now)
                            .map { it.toView() },
                    )
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}
