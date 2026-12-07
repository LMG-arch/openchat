package openchat.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.AgentCredentialList
import openchat.contracts.model.AgentCredentialStatus
import openchat.contracts.model.AgentCredentialView
import openchat.contracts.model.IssueAgentCredentialRequest
import openchat.contracts.model.IssuedAgentCredentialView
import openchat.contracts.model.Source as ContractSource
import openchat.core.auth.AgentCredential
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialNotFoundException
import openchat.core.auth.InvalidCredentialsException
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.CallerKind
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7

/**
 * `/api/app/v1/accounts/me/agent_credentials` 自助管理路由（CHG-031 / FG-04 / CT-04 / D-A-552）。
 *
 * 安全红线：
 * - 严格限定仅设备会话（[CallerKind.DEVICE_SESSION]）可达，Agent 凭证直调返回 `401 OCH-2001`；
 * - 路径不带 account_id，天然杜绝水平越权；吊销他人凭证与不存在同形 `403 OCH-3001`；
 * - 明文令牌仅在签发响应返回一次，列表接口只返回脱密元数据（H23 / SEC-019）。
 */
private const val AGENT_CRED_API_VERSION = "v1"
private const val MIN_TTL_SECONDS = 60L
private const val MAX_TTL_SECONDS = 31_536_000L

fun Route.agentCredentialAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    credentials: AgentCredentialService,
    maxPerAccount: Int,
) {
    route(ApiVersions.APP_V1) {

        // ---- GET /accounts/me/agent_credentials：列出自身 Agent 凭证脱密清单 ----
        get("/accounts/me/agent_credentials") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = emptySet(),
                limitDefault = 1,
                limitMax = 1,
                cursorCodec = OpaqueCursorCodec("agent-credentials".toByteArray()),
                resultSerializer = AgentCredentialList.serializer(),
            ) { caller, _ ->
                requireDeviceSessionOnly(caller.kind)
                val now = UtcClock.now()
                val items = credentials.listForAccount(caller.accountId).map { it.toView(now) }
                AgentCredentialList(items = items) to { this }
            }
        }

        // ---- POST /accounts/me/agent_credentials：签发新 Agent 凭证（仅本次返回明文令牌） ----
        post("/accounts/me/agent_credentials") {
            try {
                val body = parseJsonBody(call, IssueAgentCredentialRequest.serializer())
                if (body.ttlSeconds < MIN_TTL_SECONDS || body.ttlSeconds > MAX_TTL_SECONDS) {
                    throw RouteInputException(
                        "ttl_seconds 必须位于 $MIN_TTL_SECONDS..$MAX_TTL_SECONDS 之间: ${body.ttlSeconds}",
                        OchErrorCode.OCH_1007,
                    )
                }
                val effectivePerms = body.permissionSet.ifEmpty { AgentCredentialService.DEFAULT_PERMISSION_SET }
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "POST ${ApiVersions.APP_V1}/accounts/me/agent_credentials",
                    pathVersion = AGENT_CRED_API_VERSION,
                    paramFields = listOf("ttl_seconds", "permission_set"),
                    paramsDigestSeed = "agent-cred-issue:" + body.ttlSeconds + "|" +
                        effectivePerms.sorted().joinToString(","),
                    resultSerializer = IssuedAgentCredentialView.serializer(),
                ) { context ->
                    requireDeviceSessionOnly(context.caller.kind)
                    val issued = credentials.issue(
                        accountId = context.caller.accountId,
                        permissionSet = effectivePerms,
                        source = "app",
                        maxPerAccount = maxPerAccount,
                        ttlSeconds = body.ttlSeconds,
                        now = context.now,
                    )
                    IssuedAgentCredentialView(
                        credential = issued.credential.toView(context.now),
                        credentialToken = issued.token,
                    )
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /accounts/me/agent_credentials/{credential_id}：一键吊销本人 Agent 凭证 ----
        delete("/accounts/me/agent_credentials/{credential_id}") {
            try {
                val credentialId = requireCredentialUuid(call, "credential_id")
                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "DELETE ${ApiVersions.APP_V1}/accounts/me/agent_credentials/{credential_id}",
                    pathVersion = AGENT_CRED_API_VERSION,
                    paramFields = listOf("credential_id"),
                    paramsDigestSeed = "agent-cred-revoke:$credentialId",
                    resultSerializer = AgentCredentialView.serializer(),
                ) { context ->
                    requireDeviceSessionOnly(context.caller.kind)
                    val current = credentials.byId(credentialId)
                    if (current.accountId != context.caller.accountId) {
                        // 他人凭证与不存在同形 OCH-3001，绝不暴露资源存在性
                        throw CredentialNotFoundException(credentialId)
                    }
                    credentials.revoke(credentialId, context.now).toView(context.now)
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}

private fun requireDeviceSessionOnly(kind: CallerKind) {
    if (kind != CallerKind.DEVICE_SESSION) {
        throw InvalidCredentialsException("Agent 凭证管理接口仅限设备会话调用（SEC-019）")
    }
}

private fun requireCredentialUuid(call: ApplicationCall, name: String): String {
    val value = call.parameters[name] ?: ""
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("$name 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

private fun AgentCredential.toView(now: String): AgentCredentialView {
    val exp = expiresAt
    val status = when {
        revokedAt != null -> AgentCredentialStatus.REVOKED
        disabledAt != null -> AgentCredentialStatus.DISABLED
        exp != null && now > exp -> AgentCredentialStatus.EXPIRED
        else -> AgentCredentialStatus.ACTIVE
    }
    return AgentCredentialView(
        credentialId = credentialId,
        accountId = accountId,
        status = status,
        permissionSet = permissionSet,
        source = ContractSource.entries.firstOrNull { it.name.lowercase() == source }
            ?: throw RouteInputException("source 取值非法（契约登记枚举）: $source", OchErrorCode.OCH_1007),
        expiresAt = exp ?: createdAt,
        lastUsedAt = lastUsedAt,
        disabledAt = disabledAt,
        revokedAt = revokedAt,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
