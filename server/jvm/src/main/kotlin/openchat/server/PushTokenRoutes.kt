package openchat.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.PushTokenList
import openchat.contracts.model.PushTokenPlatform
import openchat.contracts.model.PushTokenProvider
import openchat.contracts.model.PushTokenView
import openchat.contracts.model.RegisterPushTokenRequest
import openchat.core.account.PushTokenService
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.persistence.UuidV7

/**
 * `/api/app/v1` + `/api/agent/v1` 设备推送令牌登记面
 * （KI-011 / FG-04 / CT-04 / CT-21 / 规格 C26、637、1117、1937 行 / CFG-45、CFG-46）。
 *
 * 判据锚点：
 * - **只能操作调用者自身的令牌**：路径是 `accounts/me/push_tokens`，不带 account_id——账号恒取自
 *   认证后的 `caller.accountId`，不存在任何操作他人令牌的入口，水平越权从形状上不可能
 *   （SEC-012 / SEC-015）；
 * - **能力对等**（R06 / 手册 2.12 / CT-21）：App 面与 Agent 面同一实现 [pushTokenV1]，
 *   差异只在认证适配层；账号类型不改变任何字段约束（SEC-023）；
 * - **令牌只写不读**（SEC-010 / SEC-018）：响应一律用 [PushTokenView]（不含 `token` 本体）；
 * - **零新增事件**：令牌是通知渠道的目标，不是业务事实（规格 637 行）——登记 / 撤销不发射事件；
 * - **零新增错误码**：platform / provider 未登记取值与令牌形状 OCH-1007（契约枚举 + 领域守卫），
 *   跨账号抢用 OCH-4001（[openchat.core.account.PushTokenConflictException]），
 *   他人令牌与不存在同形 OCH-3001（[openchat.core.account.PushTokenNotFoundException]）。
 */
private const val PUSH_TOKEN_API_VERSION = "v1"

/** App 面入口（设备会话 + Agent 凭证完整解析）。 */
fun Route.pushTokenAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    tokens: PushTokenService,
) = pushTokenV1(ApiVersions.APP_V1, pipeline, rateLimiter, authResolver, tokens)

/** Agent 面入口：与 App 面同一实现（R06 / 手册 2.12），仅 Agent 凭证。 */
fun Route.pushTokenAgentV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    tokens: PushTokenService,
) = pushTokenV1(ApiVersions.AGENT_V1, pipeline, rateLimiter, authResolver, tokens)

private fun Route.pushTokenV1(
    apiPath: String,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    tokens: PushTokenService,
) {
    route(apiPath) {

        // ---- POST /accounts/me/push_tokens：登记令牌（幂等 upsert） ----
        post("/accounts/me/push_tokens") {
            try {
                val body = parseJsonBody(call, RegisterPushTokenRequest.serializer())
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST $apiPath/accounts/me/push_tokens",
                    pathVersion = PUSH_TOKEN_API_VERSION,
                    paramFields = listOf("token", "platform", "provider", "device_id"),
                    paramsDigestSeed = "push-token:" + listOf(
                        body.token,
                        body.platform.name,
                        body.provider.name,
                        body.deviceId ?: "\u0000",
                    ).joinToString("|"),
                    resultSerializer = PushTokenView.serializer(),
                ) { context ->
                    tokens.registerInWrite(
                        connection = context.connection,
                        accountId = context.caller.accountId,
                        token = body.token,
                        platform = body.platform.name.lowercase(),
                        provider = body.provider.name.lowercase(),
                        deviceId = body.deviceId,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        now = context.now,
                    ).toView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /accounts/me/push_tokens：列出自身令牌 ----
        get("/accounts/me/push_tokens") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = emptySet(),
                limitDefault = 1,
                limitMax = 1,
                cursorCodec = OpaqueCursorCodec("push-tokens".toByteArray()),
                resultSerializer = PushTokenList.serializer(),
            ) { caller, _ ->
                PushTokenList(items = tokens.listForAccount(caller.accountId).map { it.toView() }) to { this }
            }
        }

        // ---- DELETE /accounts/me/push_tokens/{token_id}：撤销令牌（幂等） ----
        delete("/accounts/me/push_tokens/{token_id}") {
            try {
                val tokenId = requirePushTokenUuid(call, "token_id")
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE $apiPath/accounts/me/push_tokens/{token_id}",
                    pathVersion = PUSH_TOKEN_API_VERSION,
                    paramFields = listOf("token_id"),
                    paramsDigestSeed = "push-token-revoke:$tokenId",
                    resultSerializer = PushTokenView.serializer(),
                ) { context ->
                    tokens.revokeInWrite(
                        connection = context.connection,
                        accountId = context.caller.accountId,
                        tokenId = tokenId,
                        now = context.now,
                    ).toView()
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}

/** 路径参数 token_id 必须为 UUID v7（契约登记）；非法 OCH-1007（同 GovernanceRoutes 先例）。 */
private fun requirePushTokenUuid(call: ApplicationCall, name: String): String {
    val value = call.parameters[name] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("$name 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

/** 领域令牌行 → 契约视图（**不含令牌本体**，SEC-010 / SEC-018）。 */
private fun PushTokenService.PushToken.toView(): PushTokenView = PushTokenView(
    tokenId = tokenId,
    accountId = accountId,
    platform = PushTokenPlatform.entries.firstOrNull { it.name.lowercase() == platform }
        ?: throw RouteInputException("platform 取值非法（契约登记枚举）: $platform", OchErrorCode.OCH_1007),
    provider = PushTokenProvider.entries.firstOrNull { it.name.lowercase() == provider }
        ?: throw RouteInputException("provider 取值非法（契约登记枚举）: $provider", OchErrorCode.OCH_1007),
    deviceId = deviceId,
    registeredAt = registeredAt,
    revokedAt = revokedAt,
    rowVersion = rowVersion,
)
