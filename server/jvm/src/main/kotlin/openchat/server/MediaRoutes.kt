package openchat.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.KSerializer
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.MediaAssetView
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.MediaStatus
import openchat.contracts.model.MediaType
import openchat.contracts.model.MediaUploadRequest
import openchat.contracts.model.Meta
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.core.media.MediaAsset
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.media.MediaTooLargeException
import openchat.core.media.TranscriptionService
import openchat.core.media.toView
import openchat.persistence.UuidV7
import java.io.ByteArrayOutputStream

/**
 * `/api/app/v1` 与 `/api/agent/v1` 媒体 HTTP 层（FG-11 / CT-11 / FR-MED-001 / 004 / 005 /
 * T-P3-01）。双入口共用本实现（手册 2.12 / R06：复用同一领域服务 [MediaService]，差异
 * 只允许在认证适配层——App 面设备会话 + Agent 凭证完整解析，Agent 面仅 Agent 凭证）。
 *
 * 判据锚点：
 * - 两步上传（FR-MED-004）：POST /media/uploads 申请（JSON 声明）→ POST /media/uploads/
 *   {media_id}/content 受理（octet-stream 实测字节）；写路由一律走 [WritePipeline] 八步
 *   标准序列（幂等键必填，参数指纹含 media_id 与实测字节数）；
 * - 受控读取（FR-MED-005）：GET /media/{media_id} 元数据与 GET /media/{media_id}/content
 *   内容均每次请求实时鉴权所有者（无独立授权表，D-A-061）；内容响应附
 *   X-Openchat-Media-Sha256 校验值头（接收方逐字节完整性核对）；
 * - 访问授权撤销：DELETE /media/{media_id}（幂等写路由，media.access_revoked 事件由
 *   领域层同事务发射）；
 * - 大小上限（CFG-11）：受理前先查 Content-Length 头预检（超限 OCH-5002 不读入体内存），
 *   流式读取全程以 maxFileBytes 封顶（无 Content-Length 的分块请求同样拒绝）；
 * - 输入门（版本门 / 路径参数 / 请求体读取）发生在管线认证之前（D-A-037 同口径），
 *   失败不产生审计行。
 */

/** 路径参数 media_id 必须为 UUID v7（契约登记）；非法 OCH-1007。 */
private fun requireMediaId(call: ApplicationCall): String {
    val value = call.parameters["media_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("media_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

/**
 * 读取 octet-stream 请求体（受理路由输入门）：Content-Length 超限预检（OCH-5002），
 * 流式读取全程封顶（缺长度头的分块请求同样拒绝，规格 I.5 不产生脏残留）。
 */
private suspend fun receiveMediaContent(call: ApplicationCall, maxBytes: Long): ByteArray {
    val declaredLength = call.request.header("Content-Length")?.toLongOrNull()
    if (declaredLength != null && declaredLength > maxBytes) {
        throw MediaTooLargeException("请求体字节数 $declaredLength 超过单文件上限 $maxBytes（CFG-11）")
    }
    val channel = call.request.receiveChannel()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read == -1) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) {
            throw MediaTooLargeException("请求体超过单文件上限 $maxBytes（CFG-11）")
        }
        output.write(buffer, 0, read)
    }
    if (total == 0L) {
        throw RouteInputException("请求体缺失（octet-stream 媒体内容必填）", OchErrorCode.OCH_1001)
    }
    return output.toByteArray()
}

/**
 * 媒体读路由统一胶水：版本门 → 查询参数白名单（媒体面未登记任何过滤参数）→ 认证 →
 * 领域读 → 统一三段封装；失败映射登记错误码响应。
 */
private suspend fun <T : Any> ApplicationCall.executeMediaRead(
    authResolver: CallerAuthResolver,
    resultSerializer: KSerializer<T>,
    domainCall: suspend (caller: openchat.core.infra.CallerContext) -> T,
) {
    val headerVersion = request.headers["X-Openchat-Api-Version"]
    if (headerVersion?.trim() != MEDIA_API_VERSION) {
        respondError(OchErrorCode.OCH_4003) {
            "X-Openchat-Api-Version 头缺失或与路径主版本 $MEDIA_API_VERSION 不一致: " +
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
            apiVersion = MEDIA_API_VERSION,
        )
        respondEnvelope(HttpStatusCode.OK, meta, data, resultSerializer)
    } catch (exc: Throwable) {
        respondMappedError(exc)
    }
}

/** App 面入口（设备会话 + Agent 凭证完整解析）。 */
fun Route.mediaAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    media: MediaService,
    limits: MediaServiceLimits,
    sourceTagEnabled: Boolean,
    transcription: TranscriptionService? = null,
) = mediaV1(ApiVersions.APP_V1, pipeline, rateLimiter, authResolver, media, limits, sourceTagEnabled, transcription)

/** Agent 面入口：仅 Agent 凭证（agentOnly 解析器 + 管线由装配侧保证）。 */
fun Route.mediaAgentV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    media: MediaService,
    limits: MediaServiceLimits,
    sourceTagEnabled: Boolean,
    transcription: TranscriptionService? = null,
) = mediaV1(ApiVersions.AGENT_V1, pipeline, rateLimiter, authResolver, media, limits, sourceTagEnabled, transcription)

/** 路径主版本（手册 2.1；版本门比对头与主版本，路由前缀用完整 apiPath）。 */
private const val MEDIA_API_VERSION = "v1"

private fun Route.mediaV1(
    apiPath: String,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    media: MediaService,
    limits: MediaServiceLimits,
    sourceTagEnabled: Boolean,
    transcription: TranscriptionService?,
) {
    route(apiPath) {

        // ---- POST /media/uploads：上传申请（FR-MED-004 第一步，标准写管线） ----
        post("/media/uploads") {
            try {
                val body = parseJsonBody(call, MediaUploadRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/media/uploads",
                    paramFields = listOf("media_type", "format", "byte_size", "width", "height", "duration_ms"),
                    paramsDigestSeed = "media_type=${body.mediaType}|format=${body.format}" +
                        "|byte_size=${body.byteSize}|width=${body.width ?: "-"}" +
                        "|height=${body.height ?: "-"}|duration_ms=${body.durationMs ?: "-"}",
                    resultSerializer = MediaAssetView.serializer(),
                ) { context ->
                    media.requestUpload(
                        connection = context.connection,
                        ownerAccountId = context.caller.accountId,
                        mediaType = body.mediaType.name.lowercase(),
                        format = body.format.name.lowercase(),
                        byteSize = body.byteSize,
                        width = body.width,
                        height = body.height,
                        durationMs = body.durationMs,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                    ).toView(sourceTagEnabled)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /media/uploads/{id}/content：内容受理（FR-MED-004 第二步 / FR-MED-001 实测校验） ----
        post("/media/uploads/{media_id}/content") {
            try {
                val mediaId = requireMediaId(call)
                val content = receiveMediaContent(call, limits.maxFileBytes)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/media/uploads/{media_id}/content",
                    paramFields = listOf("media_id", "byte_size"),
                    paramsDigestSeed = "media_id=$mediaId|byte_size=${content.size}",
                    resultSerializer = MediaAssetView.serializer(),
                ) { context ->
                    media.completeUpload(
                        connection = context.connection,
                        mediaId = mediaId,
                        requesterAccountId = context.caller.accountId,
                        content = content,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        traceId = context.requestId,
                        now = context.now,
                    ).toView(
                        sourceTagEnabled,
                        // voice 完成受理即入队（T-P3-04），受理响应带 pending 转写段；
                        // 非 voice / CFG-13 未配置时不出现在响应中
                        transcription?.forMedia(mediaId, context.caller.accountId)?.toView(),
                    )
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /media/{id}：元数据（受控读取，所有者实时鉴权） ----
        get("/media/{media_id}") {
            try {
                val mediaId = requireMediaId(call)
                call.executeMediaRead(authResolver, MediaAssetView.serializer()) { caller ->
                    // 语音转写状态段（T-P3-04 / FR-AUD-004）：与元数据同口径所有者实时鉴权；
                    // 无任务行（image / CFG-13 未配置）不出现在响应中
                    media.metadataFor(mediaId, caller.accountId).toView(
                        sourceTagEnabled,
                        transcription?.forMedia(mediaId, caller.accountId)?.toView(),
                    )
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /media/{id}/content：内容（受控读取 + 校验值响应头，octet-stream 直出） ----
        get("/media/{media_id}/content") {
            try {
                val mediaId = requireMediaId(call)
                // 版本门与认证与元数据读取同口径；响应体为原始字节不走 JSON 封装
                val headerVersion = call.request.headers["X-Openchat-Api-Version"]
                if (headerVersion?.trim() != MEDIA_API_VERSION) {
                    call.respondError(OchErrorCode.OCH_4003) {
                        "X-Openchat-Api-Version 头缺失或与路径主版本 $MEDIA_API_VERSION 不一致: " +
                            (headerVersion?.trim() ?: "<缺失>")
                    }
                    return@get
                }
                val caller = authResolver.resolve(call.request.headers["Authorization"])
                val content = media.readContent(mediaId, caller.accountId)
                call.response.header("X-Openchat-Media-Sha256", content.asset.sha256 ?: "")
                call.respondBytes(content.bytes, ContentType.Application.OctetStream, HttpStatusCode.OK)
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /media/{id}：访问授权撤销（幂等写路由，事件同事务） ----
        delete("/media/{media_id}") {
            try {
                val mediaId = requireMediaId(call)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/media/{media_id}",
                    paramFields = listOf("media_id"),
                    paramsDigestSeed = "media_id=$mediaId|scope=revoke",
                    resultSerializer = MediaAssetView.serializer(),
                ) { context ->
                    media.delete(
                        connection = context.connection,
                        mediaId = mediaId,
                        requesterAccountId = context.caller.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        traceId = context.requestId,
                        now = context.now,
                    ).toView(sourceTagEnabled)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}

// ---------- 领域行 → 契约出参映射（source / credential_id 统一受 CFG-34 门控） ----------

private fun MediaAsset.toView(
    sourceTagEnabled: Boolean,
    transcription: openchat.contracts.model.MediaTranscriptionView? = null,
): MediaAssetView = MediaAssetView(
    mediaId = mediaId,
    mediaType = MediaType.valueOf(mediaType.uppercase()),
    format = MediaFormat.valueOf(format.uppercase()),
    byteSize = sizeBytes,
    status = MediaStatus.valueOf(status.uppercase()),
    sha256 = sha256,
    width = width,
    height = height,
    durationMs = durationMs,
    source = if (sourceTagEnabled) source else null,
    credentialId = if (sourceTagEnabled) credentialId else null,
    createdAt = createdAt,
    updatedAt = updatedAt,
    transcription = transcription,
)
