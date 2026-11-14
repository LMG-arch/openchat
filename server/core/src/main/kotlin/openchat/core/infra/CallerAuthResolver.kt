package openchat.core.infra

import openchat.contracts.model.Source
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialRevokedException
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.InvalidCredentialsException

/**
 * 已认证调用方上下文（计划书 4.2 第 2 步 / 手册 2.8：认证解析在一个中间件完成）。
 *
 * [credentialRef] 是幂等与审计的「凭证 ID」口径（手册 2.7 / 2.13）：
 * 设备会话取 session_id，Agent 凭证取 credential_id。
 */
data class CallerContext(
    val accountId: String,
    val source: Source,
    val credentialRef: String,
    val kind: CallerKind,
)

enum class CallerKind { DEVICE_SESSION, AGENT_CREDENTIAL }

/**
 * 统一认证解析入口（T-P1-08）：同一中间件内解析设备会话与 Agent 凭证两类 bearer 凭证。
 *
 * - 先按 Agent 凭证校验；仅当「凭证不存在」（OCH-2001）时回退设备会话库再验一次；
 *   吊销 / 停用 / 过期等明确判定直接抛出，不回退（避免吊销判定被第二次查找稀释）。
 * - [agentOnly]（T-P2-09）：Agent 专用入口（/api/agent/v1，routes.allowlist auth:
 *   agent_credential）不回退设备会话库——设备会话与入口类别不匹配返回 OCH-2001
 *   （OCH-2001 rule：凭证类别与入口不匹配同样返回本码），杜绝设备会话越面使用。
 * - source 由服务端依据凭证类型推导（手册 2.3：不信任客户端自报，客户端传来的
 *   source 字段一律忽略）：Agent 凭证 → agent，设备会话 → app；web 随 T-P1-10 Web
 *   入口落地时区分，admin 凭证体系随管理员任务接入（当前任何账号凭证不得触碰管理员能力）。
 */
class CallerAuthResolver(
    private val agentCredentials: AgentCredentialService,
    private val deviceSessions: DeviceSessionService,
    private val agentOnly: Boolean = false,
) {
    fun resolve(bearerToken: String?): CallerContext {
        val token = normalizeBearer(bearerToken)
        if (token.isEmpty()) throw InvalidCredentialsException("缺少 Authorization bearer 凭证")
        try {
            val credential = agentCredentials.verify(token)
            return CallerContext(
                accountId = credential.accountId,
                source = Source.AGENT,
                credentialRef = credential.credentialId,
                kind = CallerKind.AGENT_CREDENTIAL,
            )
        } catch (exc: InvalidCredentialsException) {
            // Agent 专用入口：该令牌不是任何 Agent 凭证即拒绝，不回退设备会话库（OCH-2001）
            if (agentOnly) throw exc
            // 该令牌不是任何 Agent 凭证：回退设备会话库（同一中间件内完成两类凭证解析）
            val session = deviceSessions.verifyAccessToken(token)
            return CallerContext(
                accountId = session.accountId,
                source = Source.APP,
                credentialRef = session.sessionId,
                kind = CallerKind.DEVICE_SESSION,
            )
        }
        // CredentialRevokedException / CredentialExpiredException / CredentialDeactivatedException
        // 直接向上抛（带各自 OCH-2003 / 2002 / 2004 码），不在会话库二次查找。
    }

    /**
     * Authorization 头归一化（T-P2-10）：契约 securitySchemes 登记 `scheme: bearer`
     * （RFC 6750 标准形态 `Bearer <token>`），头值带该前缀时剥离——mock-agent 等按契约
     * 工作的外部客户端以标准形态调用；scheme 名按 RFC 7235 大小写不敏感匹配。裸令牌
     * （无前缀）保持原样接受：T-P1-08 起既有调用面（测试 / openchatctl）以裸值传递，
     * 凭证本体是不含空白的 base64url，两种形态无歧义。剥离只影响解析，认证判定不变。
     */
    internal fun normalizeBearer(headerValue: String?): String {
        val value = headerValue?.trim() ?: return ""
        val space = value.indexOf(' ')
        if (space <= 0) return value
        val scheme = value.substring(0, space)
        if (!scheme.equals("Bearer", ignoreCase = true)) return value
        return value.substring(space + 1).trim()
    }
}
