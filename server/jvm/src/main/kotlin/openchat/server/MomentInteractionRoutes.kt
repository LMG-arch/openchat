package openchat.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.MomentCommentView
import openchat.contracts.model.MomentLikeView
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.core.moment.MomentComment
import openchat.core.moment.MomentInteractionService
import openchat.persistence.UuidV7

/**
 * `/api/app/v1` 动态互动 HTTP 层（FG-14 / CT-14 / FR-MOM-007 / 010 / 011 / 013 / 015 /
 * T-P4-04）。点赞、取消点赞、评论、删除自己评论四条写路由，全部走标准写管线。
 *
 * 判据锚点：
 * - 可见性继承原动态受众（FR-MOM-015 / H18）：所有互动入口在领域层经
 *   [MomentService.requireViewable] 按最新受众快照逐次鉴权（T-P4-03 收敛单点，
 *   D-A-073 实时判定无缓存），不可见 / 不存在 / 已删除同形 OCH-3002 404 不暴露存在性；
 * - 通知与事件不泄漏（FR-MOM-011 / 015）：互动事件接收面 = 事件时点动态可见账号全集
 *   （MomentInteractionService 内经 visibleAccountIds 取当前可见全集），非受众收不到
 *   互动事件——结构上不存在泄漏通道；
 * - 点赞与取消点赞语义两清（FG-14）：分别登记为 POST /interactions/likes 与
 *   DELETE /interactions/likes/{moment_id}，不共用接口不区分语义；重复点赞 / 未点赞
 *   取消 OCH-4001（moment_like PK 唯一约束，附录 11「需唯一约束」）；
 * - 删除评论只限自己评论（FR-MOM-007 / 附录 11「作者权限校验」）：非本人 / 不存在 /
 *   已删除同形 OCH-3001；软删除行保留审计、删除不覆盖原文（M027 口径）。
 *
 * T-P4-04 只登记 App 面（routes.allowlist surface: app）；Agent 面（T-P4-05）：与 App 面
 * 共用本实现（R06 / 手册 2.12），差异只在认证适配层——Agent 面仅 Agent 凭证（agentOnly
 * 解析器 + agentOnly 管线由装配侧保证，D-A-056 先例），接收方无论由真人还是 Agent 驱动
 * 均可点赞 / 评论（FR-MOM-011，能力对等 R06）。
 */

/** 路径主版本（手册 2.1；版本门比对头与主版本，路由前缀用完整 apiPath）。 */
private const val INTERACTION_API_VERSION = "v1"

/** 路径参数 moment_id / comment_id 必须为 UUID v7（契约登记）；非法 OCH-1007。 */
private fun requireInteractionMomentId(call: ApplicationCall): String {
    val value = call.parameters["moment_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("moment_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

private fun requireCommentId(call: ApplicationCall): String {
    val value = call.parameters["comment_id"] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("comment_id 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

/** App 面入口（设备会话 + Agent 凭证完整解析）。 */
fun Route.momentInteractionAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    interactions: MomentInteractionService,
    sourceTagEnabled: Boolean,
) = momentInteractionV1(
    ApiVersions.APP_V1, pipeline, rateLimiter, authResolver, interactions, sourceTagEnabled,
)

/** Agent 面入口（T-P4-05）：仅 Agent 凭证（agentOnly 解析器 + 管线由装配侧保证）。 */
fun Route.momentInteractionAgentV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    interactions: MomentInteractionService,
    sourceTagEnabled: Boolean,
) = momentInteractionV1(
    ApiVersions.AGENT_V1, pipeline, rateLimiter, authResolver, interactions, sourceTagEnabled,
)

private fun Route.momentInteractionV1(
    apiPath: String,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    interactions: MomentInteractionService,
    sourceTagEnabled: Boolean,
) {
    route(apiPath) {

        // ---- POST /interactions/likes：点赞（FR-MOM-010，可见性继承原动态受众） ----
        post("/interactions/likes") {
            try {
                val body = parseJsonBody(call, openchat.contracts.model.MomentLikeRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/interactions/likes",
                    paramFields = listOf("moment_id"),
                    paramsDigestSeed = "moment_id=${body.momentId}|scope=interaction_like",
                    resultSerializer = MomentLikeView.serializer(),
                ) { context ->
                    interactions.like(
                        connection = context.connection,
                        momentId = body.momentId,
                        byAccountId = context.caller.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    )
                    // 点赞回执按调用事实装配（重放由幂等存储返回首次结果，不再重跑领域）
                    MomentLikeView(
                        momentId = body.momentId,
                        accountId = context.caller.accountId,
                        source = if (sourceTagEnabled) context.caller.source else null,
                        createdAt = context.now,
                    )
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /interactions/likes/{moment_id}：取消点赞（FR-MOM-010，语义两清） ----
        delete("/interactions/likes/{moment_id}") {
            try {
                val momentId = requireInteractionMomentId(call)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/interactions/likes/{moment_id}",
                    paramFields = listOf("moment_id"),
                    paramsDigestSeed = "moment_id=$momentId|scope=interaction_unlike",
                    resultSerializer = Unit.serializer().nullable,
                ) { context ->
                    interactions.unlike(
                        connection = context.connection,
                        momentId = momentId,
                        byAccountId = context.caller.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    )
                    null
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /interactions/comments：评论（FR-MOM-010，可见性继承原动态受众） ----
        post("/interactions/comments") {
            try {
                val body = parseJsonBody(call, openchat.contracts.model.MomentCommentRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/interactions/comments",
                    paramFields = listOf("moment_id", "content"),
                    paramsDigestSeed = "moment_id=${body.momentId}|content=${body.content}",
                    resultSerializer = MomentCommentView.serializer(),
                ) { context ->
                    val comment: MomentComment = interactions.comment(
                        connection = context.connection,
                        momentId = body.momentId,
                        byAccountId = context.caller.accountId,
                        content = body.content,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    )
                    MomentCommentView(
                        commentId = comment.commentId,
                        momentId = comment.momentId,
                        authorAccountId = comment.authorAccountId,
                        authorDisplayName = interactions.displayNameOf(comment.authorAccountId),
                        content = comment.content,
                        source = if (sourceTagEnabled) comment.source else null,
                        createdAt = comment.createdAt,
                        updatedAt = comment.updatedAt,
                    )
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /interactions/comments/{comment_id}：删除自己评论（FR-MOM-007 仅本人） ----
        delete("/interactions/comments/{comment_id}") {
            try {
                val commentId = requireCommentId(call)
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/interactions/comments/{comment_id}",
                    paramFields = listOf("comment_id"),
                    paramsDigestSeed = "comment_id=$commentId|scope=comment_delete",
                    resultSerializer = Unit.serializer().nullable,
                ) { context ->
                    interactions.deleteOwnComment(
                        connection = context.connection,
                        commentId = commentId,
                        byAccountId = context.caller.accountId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                        traceId = context.requestId,
                    )
                    null
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}
