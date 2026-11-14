package openchat.core.auth

import openchat.contracts.error.OchErrorCode
import openchat.contracts.event.EventType

/**
 * Agent 凭证领域模型（规格 11 / FR-ACC-012 / FR-ACC-014 / H05—H07 / T-P1-03）。
 *
 * - 一份凭证显式绑定唯一账号（H05）；一个账号可有多份凭证；凭证 ID 与账号 ID 独立；
 * - 服务端只存凭证哈希（附录 F / H23），明文令牌只在签发 / 轮换响应中出现一次；
 * - 凭证携带账号 ID、权限集合、来源标注、过期与吊销 / 停用状态（规格 11）；
 * - 管理员能力对任何账号凭证一律不可达（H08 / OCH-3005）。
 */

/** agent_credential 行的可查询视图：不含令牌哈希本体，也不含轮换前值哈希。 */
data class AgentCredential(
    val credentialId: String,
    val accountId: String,
    val permissionSet: List<String>,
    val source: String,
    val expiresAt: String?,
    val revokedAt: String?,
    val disabledAt: String?,
    val lastUsedAt: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
) {
    /** 是否已被吊销（OCH-2003）。 */
    val isRevoked: Boolean get() = revokedAt != null

    /** 是否已被停用（OCH-2004；含一键停用与轮换后旧值失效）。 */
    val isDisabled: Boolean get() = disabledAt != null

    /** 可继续用于写操作：未吊销、未停用（过期由服务按服务端时钟另行判定）。 */
    val isActive: Boolean get() = !isRevoked && !isDisabled
}

/** 签发 / 轮换结果：明文令牌只在本次响应出现一次，服务端只保留 SHA-256 哈希。 */
data class IssuedAgentCredential(
    val credential: AgentCredential,
    val token: String,
)

/**
 * 凭证失效传播事件：吊销 / 停用 / 轮换发生后，WebSocket 断连与 Webhook 停止投递
 * 由连接层按本事件执行（H07）。事件类型取自契约登记的事件字典，避免各层各写一套。
 */
data class CredentialInvalidation(
    val accountId: String,
    val credentialId: String,
    val reason: CredentialInvalidationReason,
    val occurredAt: String,
)

/** 失效原因与契约事件类型的一一映射（accounts 组，contracts/events.yaml）。 */
enum class CredentialInvalidationReason(val eventType: EventType) {
    ROTATED(EventType.ACCOUNT_CREDENTIAL_ROTATED),
    DEACTIVATED(EventType.ACCOUNT_CREDENTIAL_DEACTIVATED),
    REVOKED(EventType.ACCOUNT_CREDENTIAL_REVOKED),
}

/** 凭证失效监听器：WebSocket 连接层与 Webhook 投递层各自实现，领域层不依赖它们。 */
fun interface CredentialInvalidationListener {
    fun onCredentialInvalidated(invalidation: CredentialInvalidation)
}

/**
 * 凭证不存在（含「不属于本账号」的领域侧表述）：API 层按 OCH-3001 不暴露存在性。
 */
class CredentialNotFoundException(credentialId: String) :
    RuntimeException("凭证不存在: $credentialId") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/** 凭证已超过过期时间（OCH-2002）：须重新签发。 */
class CredentialExpiredException(credentialId: String) :
    RuntimeException("凭证已过期，须重新签发: $credentialId") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_2002
}

/** 凭证已被吊销（OCH-2003；H07 吊销即断 WebSocket、停 Webhook、拒绝新写）。 */
class CredentialRevokedException(credentialId: String) :
    RuntimeException("凭证已吊销: $credentialId") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_2003
}

/** 凭证不属于目标账号 / 权限集合不足 / 请求了管理员能力（OCH-3005 凭证越权）。 */
class CredentialScopeException(message: String) :
    RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3005
}

/**
 * 每账号凭证数量达到 CFG-30 上限。
 *
 * 错误码取已登记的 OCH-1007（字段值超限）：31 个已登记错误码中没有「凭证数量超限」
 * 专项码，按工程规则禁止就地发明新码；message 点名 CFG-30 与上限值，便于运维定位。
 */
class CredentialLimitExceededException(accountId: String, maxPerAccount: Int) :
    RuntimeException(
        "账号 $accountId 的 Agent 凭证数量已达上限 $maxPerAccount 份（CFG-30 OCH_CREDENTIAL_MAX_PER_ACCOUNT）。" +
            "请先吊销不再使用的凭证，禁止静默复用旧凭证。",
    ) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1007
}

/**
 * 失效传播失败：凭据状态已经在库中提交（已完成结果不回滚），但部分监听器未能收到通知。
 * 连接层仍会在下一次校验时拒绝该凭证，此处显式暴露以免静默吞掉传播故障（R13）。
 */
class CredentialInvalidationPropagationException(
    val invalidation: CredentialInvalidation,
    failures: List<Throwable>,
) : RuntimeException(
    "凭证失效已提交，但 ${failures.size} 个监听器未能收到通知" +
        "（凭证 ${invalidation.credentialId} / ${invalidation.reason}）",
    failures.firstOrNull(),
)
