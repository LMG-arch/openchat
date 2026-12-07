package openchat.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import openchat.contracts.ApiVersions
import openchat.contracts.OpenchatJson
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaType
import openchat.contracts.model.Meta
import openchat.contracts.model.MomentAudienceScope
import openchat.contracts.model.MomentDraftView
import openchat.contracts.model.MomentListPage
import openchat.contracts.model.MomentMediaRefView
import openchat.contracts.model.MomentPublishRequest
import openchat.contracts.model.MomentView
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.CallerContext
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.core.media.MediaService
import openchat.core.moment.Moment
import openchat.core.moment.MomentAudienceScope as DomainMomentAudienceScope
import openchat.core.moment.MomentAudienceSpec as DomainMomentAudienceSpec
import openchat.core.moment.MomentService
import openchat.persistence.UuidV7

/**
 * `/api/app/v1` 空间动态 HTTP 层（FG-13 / CT-13 / FR-MOM-001—009 / 012—014 / T-P4-02）。
 * 发布 / 修改受众 / 详情 / 动态流 / 个人空间 / 删除 / 草稿九条路由，全部走标准读 / 写胶水。
 *
 * 判据锚点：
 * - 发布（FR-MOM-001 三形态 / 空动态禁止 / CFG-36、37 上限 / 缺省全部联系人 FR-MOM-012）：
 *   领域守卫集中在 [MomentService.publish]，HTTP 层只做输入门与视图映射；
 * - 修改受众（FR-MOM-014 / H18）：新版本快照保存后按新快照重新鉴权，audience_version
 *   递增可追溯；与最新快照一致的修改幂等返回不产生空版本；
 * - 逐次鉴权（FR-MOM-013 / AC-06）：详情读取经 [MomentService.canView] 按最新快照实时
 *   判定（D-A-073 无缓存），不通过 OCH-3002 404 同形不暴露存在性；
 * - 动态流 / 个人空间（FR-MOM-004 / 005）：发布时间倒序 keyset 游标分页，无权限条目
 *   不返回不暴露存在性（FR-MOM-015）；
 * - 草稿（FR-MOM-008）：按调用账号单行 upsert / 恢复 / 清除（附录 11 Draft 无独立 ID）。
 *
 * T-P4-02 只登记 App 面（routes.allowlist surface: app）；Agent 面（T-P4-05）：与 App 面
 * 共用本实现（R06 / 手册 2.12「双入口一个字节不允许各写一套」），差异只在认证适配层——
 * Agent 面仅 Agent 凭证（agentOnly 解析器 + agentOnly 管线由装配侧保证，D-A-056 先例），
 * 作者归属始终取凭证绑定账号（AC-09 作者归属明确），source 标注同 CFG-34 门控口径。
 */

/** 路径主版本（手册 2.1；版本门比对头与主版本，路由前缀用完整 apiPath）。 */
private const val MOMENT_API_VERSION = "v1"

/** 路径参数 moment_id / account_id 必须为 UUID v7（契约登记）；非法 OCH-1007。 */
private fun requireMomentId(call: ApplicationCall): String {
    val value = call.parameters["moment_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("moment_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

private fun requireAccountId(call: ApplicationCall): String {
    val value = call.parameters["account_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("account_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

/** App 面入口（设备会话 + Agent 凭证完整解析）。 */
fun Route.momentAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    moments: MomentService,
    media: MediaService,
    cursorCodec: OpaqueCursorCodec,
    feedDefaultLimit: Int,
    maxLimit: Int,
    sourceTagEnabled: Boolean,
) = momentV1(
    ApiVersions.APP_V1, pipeline, rateLimiter, authResolver, moments, media,
    cursorCodec, feedDefaultLimit, maxLimit, sourceTagEnabled,
)

/** Agent 面入口（T-P4-05）：仅 Agent 凭证（agentOnly 解析器 + 管线由装配侧保证）。 */
fun Route.momentAgentV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    moments: MomentService,
    media: MediaService,
    cursorCodec: OpaqueCursorCodec,
    feedDefaultLimit: Int,
    maxLimit: Int,
    sourceTagEnabled: Boolean,
) = momentV1(
    ApiVersions.AGENT_V1, pipeline, rateLimiter, authResolver, moments, media,
    cursorCodec, feedDefaultLimit, maxLimit, sourceTagEnabled,
)

private fun Route.momentV1(
    apiPath: String,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    moments: MomentService,
    media: MediaService,
    cursorCodec: OpaqueCursorCodec,
    feedDefaultLimit: Int,
    maxLimit: Int,
    sourceTagEnabled: Boolean,
) {
    route(apiPath) {

        // ---- POST /moments：发布动态（FR-MOM-001 三形态，标准写管线，缺省全部联系人） ----
        post("/moments") {
            try {
                val body = parseJsonBody(call, MomentPublishRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/moments",
                    paramFields = listOf("content", "media_ids", "audience"),
                    paramsDigestSeed = "content=${body.content ?: "-"}" +
                        "|media_ids=${body.mediaIds.joinToString(",")}" +
                        "|audience_scope=${body.audience?.scope?.name ?: "-"}" +
                        "|audience_targets=${body.audience?.targetAccountIds?.joinToString(",") ?: "-"}",
                    resultSerializer = MomentView.serializer(),
                ) { context ->
                    moments.publish(
                        connection = context.connection,
                        authorAccountId = context.caller.accountId,
                        content = body.content ?: "",
                        mediaIds = body.mediaIds,
                        // 受众缺省全部联系人（FR-MOM-012 默认值由接口装配层落实）
                        audience = body.audience?.toDomain()
                            ?: DomainMomentAudienceSpec(DomainMomentAudienceScope.ALL_CONTACTS),
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    ).toMomentView(moments, media, sourceTagEnabled, context.caller.accountId)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /moments：动态流（FR-MOM-004，发布时间倒序 keyset 分页） ----
        get("/moments") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = setOf("cursor", "limit"),
                limitDefault = feedDefaultLimit,
                limitMax = maxLimit,
                cursorCodec = cursorCodec,
                resultSerializer = MomentListPage.serializer(),
            ) { caller, params ->
                val beforeCreatedAt = params.cursorFields?.get("t")
                val beforeMomentId = params.cursorFields?.get("i")
                if (params.cursorFields != null &&
                    (params.cursorFields["k"] != "momfeed" ||
                        beforeCreatedAt == null || beforeMomentId == null)
                ) {
                    throw OpaqueCursorCodec.CursorInvalidException("游标载荷字段不完整")
                }
                // 多取一条判定 hasMore；可见性逐条实时判定（D-A-073），无权限条目不返回
                val fetched = moments.listFeed(
                    caller.accountId, params.limit + 1, beforeCreatedAt, beforeMomentId)
                val hasMore = fetched.size > params.limit
                val pageItems = fetched.take(params.limit)
                MomentListPage(items = pageItems.map { it.toMomentView(moments, media, sourceTagEnabled, caller.accountId) }) to {
                    copy(
                        cursor = params.rawCursor,
                        hasMore = hasMore,
                        nextCursor = if (hasMore && pageItems.isNotEmpty()) {
                            cursorCodec.encode(
                                mapOf(
                                    "k" to "momfeed",
                                    "t" to pageItems.last().createdAt,
                                    "i" to pageItems.last().momentId,
                                ),
                            )
                        } else {
                            null
                        },
                    )
                }
            }
        }

        // ---- GET /moments/{id}：详情（FR-MOM-013 逐次鉴权 / AC-06 同形 404） ----
        get("/moments/{moment_id}") {
            try {
                val momentId = requireMomentId(call)
                call.executeStandardRead(
                    authResolver = authResolver,
                    allowedQueryParams = emptySet(),
                    limitDefault = feedDefaultLimit,
                    limitMax = maxLimit,
                    cursorCodec = cursorCodec,
                    resultSerializer = MomentView.serializer(),
                ) { caller, _ ->
                    // 详情逐次鉴权（T-P4-03 统一守卫入口）：不可见 / 不存在 / 已删除
                    // 同形 OCH-3002 404，不暴露存在性（FR-MOM-013 / AC-06）
                    moments.requireViewable(caller.accountId, momentId)
                    moments.momentById(momentId)!!
                        .toMomentView(moments, media, sourceTagEnabled, caller.accountId) to { this }
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /accounts/{id}/moments：个人空间（FR-MOM-005，倒序 keyset 分页） ----
        get("/accounts/{account_id}/moments") {
            try {
                val accountId = requireAccountId(call)
                call.executeStandardRead(
                    authResolver = authResolver,
                    allowedQueryParams = setOf("cursor", "limit"),
                    limitDefault = feedDefaultLimit,
                    limitMax = maxLimit,
                    cursorCodec = cursorCodec,
                    resultSerializer = MomentListPage.serializer(),
                ) { caller, params ->
                    val beforeCreatedAt = params.cursorFields?.get("t")
                    val beforeMomentId = params.cursorFields?.get("i")
                    if (params.cursorFields != null &&
                        (params.cursorFields["k"] != "momspace" ||
                            beforeCreatedAt == null || beforeMomentId == null)
                    ) {
                        throw OpaqueCursorCodec.CursorInvalidException("游标载荷字段不完整")
                    }
                    val fetched = moments.listPersonalSpace(
                        accountId, caller.accountId, params.limit + 1, beforeCreatedAt, beforeMomentId)
                    val hasMore = fetched.size > params.limit
                    val pageItems = fetched.take(params.limit)
                    MomentListPage(items = pageItems.map { it.toMomentView(moments, media, sourceTagEnabled, caller.accountId) }) to {
                        copy(
                            cursor = params.rawCursor,
                            hasMore = hasMore,
                            nextCursor = if (hasMore && pageItems.isNotEmpty()) {
                                cursorCodec.encode(
                                    mapOf(
                                        "k" to "momspace",
                                        "t" to pageItems.last().createdAt,
                                        "i" to pageItems.last().momentId,
                                    ),
                                )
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

        // ---- PATCH /moments/{id}/audience：修改受众（FR-MOM-014 / H18 新版本快照重新鉴权） ----
        patch("/moments/{moment_id}/audience") {
            try {
                val momentId = requireMomentId(call)
                val body = parseJsonBody(call, openchat.contracts.model.MomentAudienceSpec.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "PATCH $apiPath/moments/{moment_id}/audience",
                    paramFields = listOf("scope", "target_account_ids"),
                    paramsDigestSeed = "moment_id=$momentId" +
                        "|scope=${body.scope.name}|targets=${body.targetAccountIds.joinToString(",")}",
                    resultSerializer = MomentView.serializer(),
                ) { context ->
                    moments.updateAudience(
                        connection = context.connection,
                        momentId = momentId,
                        byAccountId = context.caller.accountId,
                        audience = body.toDomain(),
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    ).toMomentView(moments, media, sourceTagEnabled, context.caller.accountId)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /moments/{id}：删除动态（FR-MOM-006 仅作者；幂等写路由，事件同事务） ----
        delete("/moments/{moment_id}") {
            try {
                val momentId = requireMomentId(call)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/moments/{moment_id}",
                    paramFields = listOf("moment_id"),
                    paramsDigestSeed = "moment_id=$momentId|scope=moment_delete",
                    resultSerializer = MomentView.serializer(),
                ) { context ->
                    moments.delete(
                        connection = context.connection,
                        momentId = momentId,
                        byAccountId = context.caller.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    ).toMomentView(moments, media, sourceTagEnabled, context.caller.accountId)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /moment_drafts：草稿恢复（FR-MOM-008；无草稿 data 为 JSON null） ----
        get("/moment_drafts") {
            call.executeMomentRead(authResolver) { caller ->
                moments.draftFor(caller.accountId)?.let {
                    MomentDraftView(content = it.content, mediaIds = it.mediaIds, updatedAt = it.updatedAt)
                }
            }
        }

        // ---- POST /moment_drafts：草稿保存（FR-MOM-008 覆盖式 upsert，标准写管线） ----
        post("/moment_drafts") {
            try {
                val body = parseJsonBody(call, openchat.contracts.model.MomentDraftSaveRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/moment_drafts",
                    paramFields = listOf("content", "media_ids"),
                    paramsDigestSeed = "content=${body.content ?: "-"}" +
                        "|media_ids=${body.mediaIds.joinToString(",")}",
                    resultSerializer = MomentDraftView.serializer(),
                ) { context ->
                    moments.saveDraft(
                        connection = context.connection,
                        ownerAccountId = context.caller.accountId,
                        content = body.content ?: "",
                        mediaIds = body.mediaIds,
                        now = context.now,
                    )
                    // saveDraft 校验失败抛领域异常走统一错误映射；成功回读装配视图
                    moments.draftFor(context.caller.accountId)!!.let {
                        MomentDraftView(content = it.content, mediaIds = it.mediaIds, updatedAt = it.updatedAt)
                    }
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /moment_drafts：草稿清除（FR-MOM-008；幂等，data 恒 null） ----
        delete("/moment_drafts") {
            try {
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/moment_drafts",
                    paramFields = emptyList(),
                    paramsDigestSeed = "scope=moment_draft_clear",
                    resultSerializer = Unit.serializer().nullable,
                ) { context ->
                    moments.deleteDraft(context.connection, context.caller.accountId)
                    null
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}

/**
 * 草稿读路由专用胶水（无 limit / 游标参数，data 可空）：版本门 → 查询参数白名单 →
 * 认证 → 领域读 → 统一三段封装；失败映射登记错误码响应。与 executeStandardRead
 * 同口径，仅为 `T : Any` 约束下的可空出参单开（手册 2.4 data 允许 null）。
 */
private suspend fun ApplicationCall.executeMomentRead(
    authResolver: CallerAuthResolver,
    domainCall: suspend (caller: CallerContext) -> MomentDraftView?,
) {
    val headerVersion = request.headers["X-Openchat-Api-Version"]
    if (headerVersion?.trim() != MOMENT_API_VERSION) {
        respondError(OchErrorCode.OCH_4003) {
            "X-Openchat-Api-Version 头缺失或与路径主版本 $MOMENT_API_VERSION 不一致: " +
                (headerVersion?.trim() ?: "<缺失>")
        }
        return
    }
    try {
        val unregistered = request.queryParameters.names()
        if (unregistered.isNotEmpty()) {
            throw RouteInputException(
                "查询参数未登记（OCH-1005）: ${unregistered.sorted().joinToString(", ")}",
                OchErrorCode.OCH_1005,
            )
        }
        val caller = authResolver.resolve(request.headers["Authorization"])
        val data = domainCall(caller)
        val meta = Meta(
            requestId = request.headers["X-Openchat-Request-Id"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: UuidV7.generate(),
            apiVersion = MOMENT_API_VERSION,
        )
        respondNullableEnvelope(HttpStatusCode.OK, meta, data, MomentDraftView.serializer())
    } catch (exc: Throwable) {
        respondMappedError(exc)
    }
}

/** data 段可空的统一封装（草稿无草稿时 data 为 JSON null，契约 anyOf MomentDraftView/null）。 */
private suspend fun <T : Any> ApplicationCall.respondNullableEnvelope(
    status: HttpStatusCode,
    meta: Meta,
    data: T?,
    serializer: KSerializer<T>,
) {
    // 手工组装三段外壳（respondEnvelope 同口径）：data 段可空，其余恒在场
    val body = OpenchatJson.encodeToString(
        kotlinx.serialization.json.JsonObject.serializer(),
        buildJsonObject {
            put("data", OpenchatJson.encodeToJsonElement(serializer.nullable, data))
            put("meta", OpenchatJson.encodeToJsonElement(Meta.serializer(), meta))
            put("error", JsonNull)
        },
    )
    respondText(body, io.ktor.http.ContentType.Application.Json, status)
}

// ---------- 契约枚举 / 出参映射 ----------

private fun openchat.contracts.model.MomentAudienceSpec.toDomain(): DomainMomentAudienceSpec =
    DomainMomentAudienceSpec(
        scope = DomainMomentAudienceScope.valueOf(scope.name),
        targetAccountIds = targetAccountIds,
    )

/** 动态行 → 契约视图：装配媒体、持久化点赞人列表、本人已赞态与活跃评论列表（CHG-032）。 */
private fun Moment.toMomentView(
    moments: MomentService,
    media: MediaService,
    sourceTagEnabled: Boolean,
    viewerAccountId: String,
): MomentView {
    val mediaRefs = moments.mediaIdsFor(momentId).mapIndexed { index, mediaId ->
        val asset = media.byIdOrNull(mediaId)
        if (asset == null) {
            null
        } else {
            MomentMediaRefView(
                mediaId = mediaId,
                mediaType = MediaType.valueOf(asset.mediaType.uppercase()),
                format = MediaFormat.valueOf(asset.format.uppercase()),
                byteSize = asset.sizeBytes,
                position = index.toLong(),
                sha256 = asset.sha256,
                width = asset.width,
                height = asset.height,
            )
        }
    }.filterNotNull()
    val likeRows = moments.likesFor(momentId)
    val commentRows = moments.activeCommentsFor(momentId)
    return MomentView(
        momentId = momentId,
        authorAccountId = authorAccountId,
        content = content,
        audienceScope = MomentAudienceScope.valueOf(audienceScope.uppercase()),
        audienceVersion = audienceVersion,
        media = mediaRefs,
        source = if (sourceTagEnabled) source else null,
        authorDisplayName = moments.displayNameOf(authorAccountId),
        likeCount = likeRows.size.toLong(),
        likedByMe = likeRows.any { it.accountId == viewerAccountId },
        likes = likeRows.map { row ->
            openchat.contracts.model.MomentLikerView(
                accountId = row.accountId,
                displayName = row.displayName,
                createdAt = row.createdAt,
            )
        },
        comments = commentRows.map { row ->
            openchat.contracts.model.MomentCommentView(
                commentId = row.commentId,
                momentId = row.momentId,
                authorAccountId = row.authorAccountId,
                authorDisplayName = row.authorDisplayName,
                content = row.content,
                source = if (sourceTagEnabled) row.source else null,
                createdAt = row.createdAt,
                updatedAt = row.updatedAt,
            )
        },
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
