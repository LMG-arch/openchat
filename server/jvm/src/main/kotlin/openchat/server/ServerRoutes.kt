package openchat.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import openchat.contracts.ApiVersions
import openchat.contracts.OpenchatJson
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.ErrorBody
import openchat.contracts.model.Meta
import openchat.contracts.model.RateLimitInfo
import openchat.contracts.model.ResponseEnvelope
import openchat.contracts.model.ServerMetadata
import openchat.core.servermeta.ServerIdentityUnavailableException
import openchat.core.servermeta.ServerMetadataService
import openchat.persistence.UuidV7

/**
 * `/api/server/v1` HTTP 层（FG-01 / CT-01 / 手册 2.3、2.4 / T-P1-07）。
 *
 * 统一封装：成功与失败同一三段结构 data / meta / error；失败时 data 恒为 null。
 * 版本门：`X-Openchat-Api-Version` 与路径主版本不一致（含缺失）返回 OCH-4003（409），
 * 拒绝服务不静默降级（手册 2.3）。
 * 匿名可读（auth: none），不适用幂等键；限流骨架随 T-P1-08 接入。
 */

/** 路径主版本（手册 2.1：主版本写在路径中，头携带同值）。 */
const val SERVER_API_VERSION = "v1"

fun Route.serverV1(metadataService: ServerMetadataService) {
    route(ApiVersions.SERVER_V1) {
        get("/metadata") {
            val headerVersion = call.request.headers["X-Openchat-Api-Version"]
            if (headerVersion != SERVER_API_VERSION) {
                call.respondError(OchErrorCode.OCH_4003) {
                    "X-Openchat-Api-Version 头缺失或与路径主版本 $SERVER_API_VERSION 不一致: " +
                        (headerVersion ?: "<缺失>")
                }
                return@get
            }
            try {
                val metadata = metadataService.metadata()
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    metadataEnvelopeMeta(call, metadata),
                    metadata,
                    ServerMetadata.serializer(),
                )
            } catch (exc: ServerIdentityUnavailableException) {
                call.respondError(exc.errorCode) { exc.message ?: "服务器身份不可用" }
            }
        }
    }
}

/** meta 段：request_id 调用方传入缺失时服务端生成回填；api_version 固定 v1；server_id 便于多服切换。 */
private fun metadataEnvelopeMeta(call: ApplicationCall, metadata: ServerMetadata): Meta = Meta(
    requestId = call.request.headers["X-Openchat-Request-Id"]?.trim()?.takeIf { it.isNotEmpty() }
        ?: UuidV7.generate(),
    apiVersion = SERVER_API_VERSION,
    serverId = metadata.serverId,
)

/** 统一成功封装（手册 2.4）：data 承载资源对象，error 恒为 JSON null（三段结构字段恒在场）。 */
suspend fun <T> ApplicationCall.respondEnvelope(
    status: HttpStatusCode,
    meta: Meta,
    data: T,
    serializer: KSerializer<T>,
) {
    // 手工组装三段外壳：顶层 data/error 用 JsonNull 显式在场（schema required），
    // 内层 DTO 用 OpenchatJson 编码（可空字段省略而不是填假值，手册 2.4）
    val body = OpenchatJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("data", OpenchatJson.encodeToJsonElement(serializer, data))
            put("meta", OpenchatJson.encodeToJsonElement(Meta.serializer(), meta))
            put("error", JsonNull)
        },
    )
    respondText(body, ContentType.Application.Json, status)
}

/** 统一失败封装：data 恒 null，error 承载 OCH- 错误体（手册 2.4 / 2.5）。 */
suspend fun ApplicationCall.respondError(
    code: OchErrorCode,
    details: JsonElement? = null,
    retryAfterSeconds: Long? = null,
    requestIdOverride: String? = null,
    /** 资源保护触发（OCH-5xxx）时回填登记限额（手册 2.10 meta.rate_limit，T-P5-03）。 */
    rateLimit: RateLimitInfo? = null,
    message: () -> String,
) {
    val errorBody = ErrorBody(
        code = code.code,
        message = message(),
        details = details,
        retryable = code.retryable,
        retryAfterSeconds = retryAfterSeconds,
        // 指向仓库里真实存在的生成物（`docs/api/` 只有 index 与 routes/，无 errors.md），
        // 且每个登记码在生成物中都有稳定锚点 `<a id="och-xxxx">`（D-A-248 / CK-02 复现）。
        docUrl = "contracts/generated/docs/api/errors.md#${code.code.lowercase()}",
    )
    val body = OpenchatJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("data", JsonNull)
            put(
                "meta",
                OpenchatJson.encodeToJsonElement(
                    Meta.serializer(),
                    Meta(
                        requestId = requestIdOverride
                            ?: request.headers["X-Openchat-Request-Id"]?.trim()?.takeIf { it.isNotEmpty() }
                            ?: UuidV7.generate(),
                        apiVersion = SERVER_API_VERSION,
                        rateLimit = rateLimit,
                    ),
                ),
            )
            put("error", OpenchatJson.encodeToJsonElement(ErrorBody.serializer(), errorBody))
        },
    )
    respondText(body, ContentType.Application.Json, HttpStatusCode.fromValue(code.httpStatus))
}
