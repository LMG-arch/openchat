package openchat.server

import io.ktor.http.HttpHeaders
import io.ktor.server.routing.Route
import io.ktor.server.websocket.WebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import openchat.core.auth.AgentCredential
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialDeactivatedException
import openchat.core.auth.CredentialExpiredException
import openchat.core.auth.CredentialRevokedException
import openchat.core.auth.InvalidCredentialsException
import openchat.core.event.AgentEventPullService
import openchat.core.event.EventRow
import openchat.core.event.EventService
import openchat.core.infra.ResourceProtectionBus
import openchat.core.event.WsConnectionLimitException
import openchat.core.event.WsConnectionRegistry
import openchat.core.event.WsPullLimitException
import openchat.core.event.WebhookEnvelopeSigner
import openchat.core.event.WebhookSignature
import openchat.core.event.WebhookSignature.signedIdentity
import openchat.core.event.eventEnvelopeJson
import openchat.persistence.UuidV7
import java.time.Instant

/** 实时推送轮询间隔（毫秒）：事件与业务写同事务落库（T-P2-05），连接层按游标轮询
 *  增量推送；at-least-once，接收方按 event_id 去重（H20）。多实例部署随 T-P5-03 一并评估。 */
internal const val WS_LIVE_POLL_MILLIS = 1_000L

/** WS 协议级错误（坏 JSON / 未知 kind / 缺 cursor / 负游标 / 非正 limit）：关闭码 4400（CHG-006）。 */
internal class WsControlFrameException(message: String) : RuntimeException(message)

/**
 * `/ws/agent/v1` Agent 实时事件流（T-P2-07 / FG-16 / CT-16 / 规格 7.8 / CHG-006）。
 *
 * 判据锚点：
 * - 认证：握手 `Authorization: Bearer <Agent 凭证令牌>`；令牌缺失 / 未知关闭码 4401，
 *   已吊销 / 停用 / 过期关闭码 4403（设备会话不适用本通道，不复用 CallerAuthResolver）；
 * - 心跳：由 WebSockets 插件按 CFG-16 执行 RFC 6455 ping/pong（Main 装配），超时未响应
 *   即断线；断线不丢事件——重连后按游标补拉；
 * - 实时推送：连接建立后从当前最大序号起按游标轮询增量推送事件信封帧（at-least-once，
 *   信封与 Webhook 逐字节同构、同一事件 ID，H20）；signature 字段与 Webhook 同口径
 *   （服务器身份密钥签名，D-A-047）；
 * - 补拉：`pull` 控制帧按游标幂等补齐（升序 + `pull_complete` 终止帧）；显式 limit 超
 *   CFG-19 返回错误帧 OCH-5005（retryable + 建议退避 CFG-35），连接不断开；
 * - 连接数（CFG-33）：超限拒绝新连接 OCH-5003 + 关闭码 4429，不踢已有连接；
 * - 吊销断链（H07）：[WsConnectionRegistry] 订阅凭证失效总线，吊销 / 停用 / 轮换立即
 *   以关闭码 4403 断开对应凭证的全部连接。
 */
fun Route.agentWebSocketRoutes(
    agentCredentials: AgentCredentialService,
    registry: WsConnectionRegistry,
    pullService: AgentEventPullService,
    events: EventService,
    signer: WebhookEnvelopeSigner,
    /** CFG-35 建议退避秒数（错误帧 backoff_seconds）。 */
    retryAfterSeconds: Long,
    livePollMillis: Long = WS_LIVE_POLL_MILLIS,
    /** 资源保护事实总线（OCH-5003 / OCH-5005 触发写入资源保护事件，手册 2.10 / T-P5-03）。 */
    protectionBus: ResourceProtectionBus,
) {
    webSocket("/ws/agent/v1") {
        val credential = authenticate(agentCredentials) ?: return@webSocket
        val accountId = credential.accountId

        // 发送互斥：实时推送协程与控制帧处理并发向同一会话写帧，逐帧串行化
        val sendMutex = Mutex()
        suspend fun sendText(text: String) {
            sendMutex.withLock { send(Frame.Text(text)) }
        }

        /** 资源保护触发事实发布（WS 面触发源：连接数 / 补拉两类，接收账号 = 被限流账号）。 */
        fun publishProtection(kind: String, limit: Long, detail: String?) {
            protectionBus.publish(
                ResourceProtectionBus.ProtectionTriggered(
                    accountId = accountId,
                    kind = kind,
                    endpoint = "/ws/agent/v1",
                    limit = limit,
                    retryAfterSeconds = retryAfterSeconds,
                    source = openchat.contracts.model.Source.AGENT,
                    occurredAt = openchat.persistence.UtcClock.now(),
                ),
            )
            if (detail != null) System.err.println("[ws-protection] kind=$kind account=$accountId $detail")
        }

        fun envelopeFrame(event: EventRow): String = eventEnvelopeJson(
            event,
            signer.sign(Instant.now().epochSecond, event.signedIdentity()),
        )

        // 连接登记（CFG-33）；凭证失效（吊销 / 停用 / 轮换）立即关闭 4403（H07）
        val connectionId = UuidV7.generate()
        try {
            registry.register(accountId, credential.credentialId, connectionId) { invalidation ->
                launch { close(CloseReason(4403, "credential invalidated (${invalidation.reason}), H07")) }
            }
        } catch (exc: WsConnectionLimitException) {
            publishProtection("ws_connection", exc.limit.toLong(), exc.message)
            sendText(errorFrame(exc.errorCode.code, retryable = true, backoff = retryAfterSeconds, detail = exc.message))
            close(CloseReason(4429, "connection limit exceeded (${exc.errorCode.code}), CFG-33"))
            return@webSocket
        }

        // 实时推送循环：从建立时刻的最大序号起增量推送（历史缺口由客户端 pull 补齐）
        val liveJob = launch {
            var cursor = events.latestSeqForAccount(accountId)
            while (isActive) {
                delay(livePollMillis)
                try {
                    while (true) {
                        val rows = events.eventsAfter(accountId, cursor, pullService.maxCount())
                        if (rows.isEmpty()) break
                        rows.forEach { sendText(envelopeFrame(it)) }
                        cursor = rows.last().serverSeq
                    }
                } catch (exc: CancellationException) {
                    throw exc
                } catch (exc: Exception) {
                    return@launch // 发送失败 = 连接已断，退出推送循环（finally 负责注销登记）
                }
            }
        }

        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                val (cursor, limit) = parsePullFrame(frame.readText())
                try {
                    val page = pullService.pull(accountId, cursor, limit)
                    page.events.forEach { sendText(envelopeFrame(it)) }
                    sendText(
                        """{"kind":"pull_complete","cursor":${page.nextCursor},""" +
                            """"delivered":${page.events.size}}""",
                    )
                } catch (exc: WsPullLimitException) {
                    publishProtection("event_pull", exc.max.toLong(), exc.message)
                    sendText(errorFrame(exc.errorCode.code, retryable = true, backoff = retryAfterSeconds, detail = exc.message))
                }
            }
        } catch (exc: WsControlFrameException) {
            sendText(errorFrame(code = null, retryable = false, backoff = null, detail = exc.message))
            close(CloseReason(4400, exc.message ?: "invalid control frame"))
        } finally {
            liveJob.cancel()
            registry.unregister(connectionId)
        }
    }
}

/** 逐条连接的认证门（关闭码 4401 / 4403，CHG-006）；失败返回 null 且会话已关闭。 */
private suspend fun WebSocketServerSession.authenticate(
    agentCredentials: AgentCredentialService,
): AgentCredential? {
    val bearer = call.request.headers[HttpHeaders.Authorization] ?: ""
    val token = if (bearer.startsWith("Bearer ")) bearer.substring("Bearer ".length).trim() else ""
    return try {
        if (token.isEmpty()) throw InvalidCredentialsException("缺少 Authorization bearer 凭证")
        agentCredentials.verify(token)
    } catch (exc: CredentialRevokedException) {
        close(CloseReason(4403, "authentication failed (${exc.errorCode.code}), H07"))
        null
    } catch (exc: CredentialDeactivatedException) {
        close(CloseReason(4403, "authentication failed (${exc.errorCode.code}), H07"))
        null
    } catch (exc: CredentialExpiredException) {
        close(CloseReason(4403, "authentication failed (${exc.errorCode.code})"))
        null
    } catch (exc: InvalidCredentialsException) {
        close(CloseReason(4401, "authentication failed (${exc.errorCode.code})"))
        null
    }
}

/** pull 控制帧解析：非法帧抛 [WsControlFrameException]（关闭 4400，CHG-006）。 */
internal fun parsePullFrame(text: String): Pair<Long, Int?> {
    val element = try {
        Json.parseToJsonElement(text).jsonObject
    } catch (exc: Exception) {
        throw WsControlFrameException("控制帧不是合法 JSON 对象")
    }
    when (element["kind"]?.jsonPrimitive?.contentOrNull) {
        "pull" -> {}
        else -> throw WsControlFrameException("未知控制帧 kind（协议登记见 CHG-006）: ${text.take(80)}")
    }
    val cursor = element["cursor"]?.jsonPrimitive?.longOrNull
        ?: throw WsControlFrameException("pull 控制帧缺少合法 cursor")
    if (cursor < 0) throw WsControlFrameException("pull 游标不能为负: $cursor")
    val limit = element["limit"]?.jsonPrimitive?.intOrNull
    if (limit != null && limit <= 0) throw WsControlFrameException("pull limit 必须为正: $limit")
    return cursor to limit
}

/** 错误控制帧（code 为 null 表示协议级错误，不带错误码字段；detail 压缩到 200 字符防帧膨胀）。 */
private fun errorFrame(code: String?, retryable: Boolean, backoff: Long?, detail: String?): String =
    // D-A-527: serialize via buildJsonObject so backslashes, quotes and control characters
    // (e.g. \n, \r) are always escaped into RFC 8259-compliant JSON.
    buildJsonObject {
        put("kind", "error")
        if (code != null) put("code", code)
        put("retryable", retryable)
        if (backoff != null) put("backoff_seconds", backoff)
        if (detail != null) put("detail", detail.take(200))
    }.toString()
