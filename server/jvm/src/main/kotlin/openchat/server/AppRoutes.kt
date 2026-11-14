package openchat.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import openchat.contracts.ApiVersions
import openchat.contracts.OpenchatJson
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.ConversationListPage
import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.MessageHistoryPage
import openchat.contracts.model.MessageView
import openchat.contracts.model.Meta
import openchat.contracts.model.ReadPosition as ReadPositionView
import openchat.contracts.model.ReadPositionRequest
import openchat.contracts.model.SendMessageRequest
import openchat.contracts.model.SendMessageResult
import openchat.contracts.model.SyncChange
import openchat.contracts.model.SyncChangeKind
import openchat.contracts.model.SyncPage
import openchat.core.conversation.ConversationListReadModel
import openchat.core.conversation.ConversationService
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.CallerContext
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.core.infra.carriedErrorCode
import openchat.core.message.ConversationSyncService
import openchat.core.message.MessageService
import openchat.core.message.ReadPosition as ReadPositionRow
import openchat.core.message.ReadPositionService
import openchat.persistence.UuidV7

/**
 * `/api/app/v1` 会话与消息 HTTP 层（FG-08 / FG-09 / CT-08 / CT-09 / T-P2-02）。
 *
 * 判据锚点：
 * - 契约先行：五个端点全部在 `contracts/routes.allowlist.yaml` 与
 *   `contracts/openapi/openchat.app.v1.yaml` 登记（CHG-003），白名单外不实现；
 * - 读路由（会话列表 / 历史 / 同步）：版本门（OCH-4003）→ 查询参数白名单（未登记
 *   过滤参数 OCH-1005，手册 2.6）→ limit 校验（CFG-40 上限 OCH-1004，缺省 CFG-42
 *   回落 CFG-39）→ 游标验签（畸形 / 伪造 OCH-4004）→ 认证（OCH-2001—2004）→ 领域读；
 * - 写路由（发送消息 / 推进已读）：一律走 [WritePipeline] 八步标准序列（计划书 4.2），
 *   幂等键必填；发送消息幂等指纹含全部请求参数，先 ensureDirect 定位会话再 sendText，
 *   同一双方无既有会话时随本次发送建立（FR-MSG-012）；
 * - 已读位置服务端唯一事实源、单调不回退（FR-MSG-019 / FG-08）：任何设备推进对所有
 *   设备立即生效；
 * - 输入门（body 解析 / 查询参数校验）发生在管线认证之前：与版本门同口径，请求尚无
 *   可归属的完整调用方上下文，不产生审计行（手册 2.13 口径，D-A-037）；
 * - source / credential_id 出参统一受 CFG-34 门控：关闭时不回显，审计行与落库留痕
 *   一条不少（T-P1-08 [WritePipeline.Outcome.sourceTag] 同口径）。
 */

/** 路径主版本（手册 2.1）。 */
private const val APP_API_VERSION = "v1"

/** 契约登记的正文长度上限（message.schema.json MessageContent maxLength）。 */
private const val MESSAGE_CONTENT_MAX_LENGTH = 4000

/** 读路由输入非法（错误码由构造点指定：OCH-1004 / 1005 / 1007 / 4004 均已登记）。 */
private class RouteInputException(message: String, override val errorCode: OchErrorCode) :
    RuntimeException(message), WritePipeline.ErrorCodeCarrier

/** 读路由分页参数（校验通过后传给领域调用）。 */
private class ReadPageParams(
    val limit: Int,
    val rawCursor: String?,
    val cursorFields: Map<String, String>?,
)

/** 输入门统一出口（版本门之后的 pre-stage 失败同样映射为稳定错误响应）。 */
private suspend fun ApplicationCall.respondMappedError(exc: Throwable) {
    val code = carriedErrorCode(exc) ?: OchErrorCode.OCH_7002
    // 手册 2.5：已登记码回显领域语义，未登记码回显稳定文案，不泄露内部细节
    respondError(code) { exc.message ?: code.code }
}

/** 路径参数 conversation_id 必须为 UUID v7（契约登记）；非法 OCH-1007。 */
private fun requireConversationId(call: ApplicationCall): String {
    val value = call.parameters["conversation_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("conversation_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

/** 解析 JSON 请求体为契约模型；缺失 / 畸形 / 类型不符映射 OCH-1001 / OCH-1007（输入门，D-A-037）。 */
private suspend fun <T : Any> parseJsonBody(call: ApplicationCall, serializer: KSerializer<T>): T {
    val text = try {
        call.receiveText()
    } catch (_: Exception) {
        throw RouteInputException("请求体缺失或不可读", OchErrorCode.OCH_1001)
    }
    if (text.isBlank()) {
        throw RouteInputException("请求体缺失（必填 JSON 对象）", OchErrorCode.OCH_1001)
    }
    return try {
        OpenchatJson.decodeFromString(serializer, text)
    } catch (exc: SerializationException) {
        throw RouteInputException(
            "请求体不符合契约结构（必填字段缺失或类型不符）: ${exc.message?.take(80) ?: "<解析失败>"}",
            OchErrorCode.OCH_1007,
        )
    }
}

/**
 * 读路由统一胶水：版本门 → 查询参数白名单 → limit 校验 → 游标验签 → 认证 → 领域读 →
 * 统一三段封装（手册 2.4）。失败统一映射为登记错误码响应（领域异常携带的登记码透传，
 * 未登记码回显稳定文案 OCH-7002）。
 */
private suspend fun <T : Any> ApplicationCall.executeStandardRead(
    authResolver: CallerAuthResolver,
    allowedQueryParams: Set<String>,
    limitDefault: Int,
    limitMax: Int,
    cursorCodec: OpaqueCursorCodec,
    resultSerializer: KSerializer<T>,
    domainCall: suspend (caller: CallerContext, params: ReadPageParams) -> Pair<T, Meta.() -> Meta>,
) {
    // ---- 版本门（手册 2.3：头与路径主版本不一致拒绝，不静默降级） ----
    val headerVersion = request.headers["X-Openchat-Api-Version"]
    if (headerVersion?.trim() != APP_API_VERSION) {
        respondError(OchErrorCode.OCH_4003) {
            "X-Openchat-Api-Version 头缺失或与路径主版本 $APP_API_VERSION 不一致: " +
                (headerVersion?.trim() ?: "<缺失>")
        }
        return
    }
    try {
        // ---- 查询参数白名单（手册 2.6：未登记过滤参数一律拒绝 OCH-1005） ----
        val unregistered = request.queryParameters.names().filterNot { it in allowedQueryParams }
        if (unregistered.isNotEmpty()) {
            throw RouteInputException(
                "查询参数未登记（OCH-1005）: ${unregistered.sorted().joinToString(", ")}",
                OchErrorCode.OCH_1005,
            )
        }
        // ---- limit 校验：缺省 CFG-42（回落 CFG-39），上限 CFG-40（OCH-1004 不静默截断） ----
        val limitRaw = request.queryParameters["limit"]
        val limit = when {
            limitRaw == null -> limitDefault
            else -> {
                val parsed = limitRaw.toLongOrNull()
                    ?: throw RouteInputException(
                        "limit 必须为正整数: $limitRaw",
                        OchErrorCode.OCH_1007,
                    )
                if (parsed < 1) {
                    throw RouteInputException("limit 必须为正整数: $limitRaw", OchErrorCode.OCH_1007)
                }
                if (parsed > limitMax) {
                    throw RouteInputException(
                        "limit 超过 OCH_PAGINATION_MAX_LIMIT（CFG-40）上限 $limitMax: $parsed",
                        OchErrorCode.OCH_1004,
                    )
                }
                parsed.toInt()
            }
        }
        // ---- 游标验签（畸形 / 伪造 OCH-4004；缺省从首页开始） ----
        val rawCursor = request.queryParameters["cursor"]?.trim()?.takeIf { it.isNotEmpty() }
        val cursorFields = rawCursor?.let { cursorCodec.decode(it) }

        // ---- 认证（统一中间件，OCH-2001—2004） ----
        val caller = authResolver.resolve(request.headers["Authorization"])

        val (data, metaExtras) = domainCall(caller, ReadPageParams(limit, rawCursor, cursorFields))
        val meta = metaExtras(
            Meta(
                requestId = request.headers["X-Openchat-Request-Id"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: UuidV7.generate(),
                apiVersion = APP_API_VERSION,
            ),
        )
        respondEnvelope(HttpStatusCode.OK, meta, data, resultSerializer)
    } catch (exc: Throwable) {
        respondMappedError(exc)
    }
}

fun Route.appV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    conversations: ConversationService,
    messages: MessageService,
    readPositions: ReadPositionService,
    conversationList: ConversationListReadModel,
    syncService: ConversationSyncService,
    cursorCodec: OpaqueCursorCodec,
    sessionDefaultLimit: Int,
    maxLimit: Int,
    sourceTagEnabled: Boolean,
) {
    route(ApiVersions.APP_V1) {

        // ---- GET /conversations：会话列表（FR-MSG-010 / 019，keyset 游标分页） ----
        get("/conversations") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = setOf("cursor", "limit"),
                limitDefault = sessionDefaultLimit,
                limitMax = maxLimit,
                cursorCodec = cursorCodec,
                resultSerializer = ConversationListPage.serializer(),
            ) { caller, params ->
                val sortKey = params.cursorFields?.get("s")
                val conversationId = params.cursorFields?.get("c")
                if (params.cursorFields != null && (sortKey == null || conversationId == null)) {
                    throw OpaqueCursorCodec.CursorInvalidException("游标载荷字段不完整")
                }
                val page = conversationList.pageFor(caller.accountId, sortKey, conversationId, params.limit)
                val data = ConversationListPage(items = page.items.map { it.toSummary(sourceTagEnabled) })
                data to {
                    val lastSortKey = page.lastSortKey
                    val lastConversationId = page.lastConversationId
                    copy(
                        cursor = params.rawCursor,
                        hasMore = page.hasMore,
                        nextCursor = if (page.hasMore && lastSortKey != null && lastConversationId != null) {
                            cursorCodec.encode(mapOf("k" to "conv", "s" to lastSortKey, "c" to lastConversationId))
                        } else {
                            null
                        },
                    )
                }
            }
        }

        // ---- GET /conversations/{id}/messages：历史游标分页 + 已读位置 / 未读数 ----
        get("/conversations/{conversation_id}/messages") {
            try {
                val conversationId = requireConversationId(call)
                call.executeStandardRead(
                    authResolver = authResolver,
                    allowedQueryParams = setOf("cursor", "limit"),
                    limitDefault = sessionDefaultLimit,
                    limitMax = maxLimit,
                    cursorCodec = cursorCodec,
                    resultSerializer = MessageHistoryPage.serializer(),
                ) { caller, params ->
                    // 成员资格是读取授权底线（附录 F / OCH-3001），先于任何数据读取
                    conversations.requireMember(conversationId, caller.accountId)
                    val beforeSeq = params.cursorFields?.get("b")?.toLongOrNull()
                    if (params.cursorFields != null && beforeSeq == null) {
                        throw OpaqueCursorCodec.CursorInvalidException("游标载荷字段不完整")
                    }
                    val fetched = messages.history(conversationId, beforeSeq, params.limit + 1)
                    val hasMore = fetched.size > params.limit
                    val pageItems = fetched.take(params.limit)
                    val readPosition = readPositions.byConversationAndAccount(conversationId, caller.accountId)
                    val data = MessageHistoryPage(
                        items = pageItems.map { it.toView(sourceTagEnabled) },
                        readPosition = readPosition?.let { it.toView(sourceTagEnabled) },
                        unreadCount = readPositions.unreadCount(conversationId, caller.accountId),
                    )
                    data to {
                        copy(
                            cursor = params.rawCursor,
                            hasMore = hasMore,
                            nextCursor = if (hasMore && pageItems.isNotEmpty()) {
                                cursorCodec.encode(mapOf("k" to "hist", "b" to pageItems.last().serverSeq.toString()))
                            } else {
                                null
                            },
                        )
                    }
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- PATCH /conversations/{id}/read_position：推进已读位置（标准写管线） ----
        patch("/conversations/{conversation_id}/read_position") {
            try {
                val conversationId = requireConversationId(call)
                val body = parseJsonBody(call, ReadPositionRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "PATCH $ApiVersions.APP_V1/conversations/{conversation_id}/read_position",
                    paramFields = listOf("last_read_seq"),
                    paramsDigestSeed = "conversation_id=$conversationId|last_read_seq=${body.lastReadSeq}",
                    resultSerializer = ReadPositionView.serializer(),
                ) { context ->
                    val row = readPositions.markRead(
                        connection = context.connection,
                        conversationId = conversationId,
                        accountId = context.caller.accountId,
                        upToSeq = body.lastReadSeq,
                        writeServerSeq = context.serverSeq,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                    )
                    row.toView(sourceTagEnabled)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /messages：发送文字消息（标准写管线，幂等重放返回首次结果） ----
        post("/messages") {
            try {
                val body = parseJsonBody(call, SendMessageRequest.serializer())
                if (body.content.length > MESSAGE_CONTENT_MAX_LENGTH) {
                    throw RouteInputException(
                        "消息正文超过契约上限 $MESSAGE_CONTENT_MAX_LENGTH 字符: ${body.content.length}",
                        OchErrorCode.OCH_1007,
                    )
                }
                if (!UuidV7.isValid(body.toAccountId)) {
                    throw RouteInputException(
                        "to_account_id 必须为 UUID v7: ${body.toAccountId}",
                        OchErrorCode.OCH_1007,
                    )
                }
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $ApiVersions.APP_V1/messages",
                    paramFields = listOf("to_account_id", "content"),
                    paramsDigestSeed = "to_account_id=${body.toAccountId}|content=${body.content}",
                    resultSerializer = SendMessageResult.serializer(),
                ) { context ->
                    // 无既有会话随本次发送建立（FR-MSG-012）；关系 / 屏蔽 / 状态守卫在领域层实时判定
                    val conversation =
                        conversations.ensureDirect(context.caller.accountId, body.toAccountId, context.now)
                    val message = messages.sendText(
                        connection = context.connection,
                        conversationId = conversation.conversationId,
                        senderAccountId = context.caller.accountId,
                        content = body.content,
                        serverSeq = context.serverSeq,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                    )
                    SendMessageResult(
                        messageId = message.messageId,
                        conversationId = message.conversationId,
                        serverSeq = message.serverSeq,
                        createdAt = message.createdAt,
                        source = if (sourceTagEnabled) message.source else null,
                        credentialId = if (sourceTagEnabled) message.credentialId else null,
                    )
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /sync：多设备同步补拉（FR-MSG-019，全局序号游标） ----
        get("/sync") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = setOf("cursor", "limit"),
                limitDefault = sessionDefaultLimit,
                limitMax = maxLimit,
                cursorCodec = cursorCodec,
                resultSerializer = SyncPage.serializer(),
            ) { caller, params ->
                val afterSeq = params.cursorFields?.get("a")?.toLongOrNull()
                if (params.cursorFields != null && afterSeq == null) {
                    throw OpaqueCursorCodec.CursorInvalidException("游标载荷字段不完整")
                }
                val page = syncService.changesAfter(caller.accountId, afterSeq ?: 0L, params.limit)
                val data = SyncPage(
                    items = page.items.map { change ->
                        SyncChange(
                            kind = when (change.kind) {
                                "message" -> SyncChangeKind.MESSAGE
                                "read_position" -> SyncChangeKind.READ_POSITION
                                else -> throw IllegalStateException("同步变更类别非法: ${change.kind}")
                            },
                            serverSeq = change.serverSeq,
                            message = change.message?.let { it.toView(sourceTagEnabled) },
                            readPosition = change.readPosition?.let { it.toView(sourceTagEnabled) },
                        )
                    },
                )
                data to {
                    copy(
                        cursor = params.rawCursor,
                        hasMore = page.hasMore,
                        nextCursor = if (page.hasMore && page.nextCursor != null) {
                            cursorCodec.encode(mapOf("k" to "sync", "a" to page.nextCursor.toString()))
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }
}

// ---------- 领域行 → 契约出参映射（source / credential_id 统一受 CFG-34 门控） ----------

private fun openchat.core.message.Message.toView(sourceTagEnabled: Boolean): MessageView = MessageView(
    messageId = messageId,
    conversationId = conversationId,
    senderAccountId = senderAccountId,
    type = type,
    content = content,
    serverSeq = serverSeq,
    status = status,
    source = if (sourceTagEnabled) source else null,
    credentialId = if (sourceTagEnabled) credentialId else null,
    createdAt = createdAt,
)

private fun ReadPositionRow.toView(sourceTagEnabled: Boolean): ReadPositionView = ReadPositionView(
    conversationId = conversationId,
    accountId = accountId,
    lastReadSeq = lastReadSeq,
    serverSeq = serverSeq,
    source = if (sourceTagEnabled) source else null,
    credentialId = if (sourceTagEnabled) credentialId else null,
    updatedAt = updatedAt,
)

private fun ConversationListReadModel.ConversationSummaryItem.toSummary(
    sourceTagEnabled: Boolean,
): ConversationSummary = ConversationSummary(
    conversationId = conversationId,
    type = type,
    counterpartAccountId = counterpartAccountId,
    lastSeq = lastSeq,
    lastMessageAt = lastMessageAt,
    lastMessageSenderAccountId = lastMessageSenderAccountId,
    lastMessageContent = lastMessageContent,
    unreadCount = unreadCount,
    readPosition = readPosition?.let { it.toView(sourceTagEnabled) },
    createdAt = createdAt,
)
