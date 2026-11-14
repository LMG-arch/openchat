package openchat.registration

import openchat.contracts.error.OchErrorCode

/**
 * 注册双通道领域模型（规格 10.12 / FR-ACC-005 / FR-ACC-011 / H04 / H08 / SEC-016 / T-P1-04）。
 *
 * - 真人注册与 Agent 自助注册共用同一账号创建领域路径（FR-ACC-005：生成的账号在接口、
 *   数据与权限上完全等价；差异只在认证方式与风控策略，规格 10.12）；
 * - 自助注册风控：邀请或验证、每来源配额（CFG-27）、速率限制（CFG-28）、来源封禁、
 *   审计留痕（self_registration 表）、可整体关闭（CFG-25，关闭后已有账号不受影响）；
 * - 自助注册不得获得管理员权限，也不得签发其他账号的凭证（H08，结构性保证：账号凭证
 *   权限集合由 server/core 的 AgentCredentialService 守卫，管理员能力永远不可达）。
 */

/** 验证方式标识（CFG-26「已登记的验证方式标识」；填未登记方式时报错并列出可用值）。 */
enum class VerificationMethod(val wire: String) {
    /** 邀请码：规格 10.12 / 19.2 命名的具体机制；等价验证方式登记后按本枚举扩展。 */
    INVITE_CODE("invite_code"),
    ;

    companion object {
        fun fromWire(value: String): VerificationMethod? = entries.firstOrNull { it.wire == value }

        /** 可用值清单（CFG-26：填未登记方式时报错并列出可用值）。 */
        fun registeredValues(): List<String> = entries.map { it.wire }
    }
}

/**
 * 注册风控策略（部署配置注入，运行期可换）。
 *
 * 全部数值由部署者显式提供，代码不设兜底值（规格 I.3 / I.7：缺失或非正整数时启动失败）：
 * - [selfRegistrationEnabled]：CFG-25 `OCH_REG_SELF_ENABLED`；
 * - [verificationMethod]：CFG-26 `OCH_REG_SELF_METHOD`，仅在开关开启时必填；
 * - [dailyQuotaPerSource]：CFG-27 `OCH_REG_DAILY_QUOTA_PER_SOURCE`（19.2 冻结默认 5）；
 * - [rateLimitRequests] / [rateLimitWindowSeconds]：CFG-28 `OCH_REG_RATE_LIMIT_PER_SOURCE`
 *   （时间窗必须与次数一并写明，避免只有数字没有单位）；
 * - [retryAfterSeconds]：CFG-35 `OCH_LIMIT_RETRY_AFTER_SECONDS`（超限时返回的建议退避）。
 */
data class RegistrationPolicy(
    val selfRegistrationEnabled: Boolean,
    val verificationMethod: VerificationMethod?,
    val dailyQuotaPerSource: Int,
    val rateLimitRequests: Int,
    val rateLimitWindowSeconds: Long,
    val retryAfterSeconds: Long,
) {
    fun requireValid() {
        // CFG-26：CFG-25 开启时验证方式缺失即启动失败，禁止降级为「无需验证」
        if (selfRegistrationEnabled && verificationMethod == null) {
            throw RegistrationPolicyException(
                "CFG-26 OCH_REG_SELF_METHOD 缺失：自助注册开启时必须登记验证方式" +
                    "（可用值: ${VerificationMethod.registeredValues()}）")
        }
        if (dailyQuotaPerSource <= 0) {
            throw RegistrationPolicyException(
                "CFG-27 OCH_REG_DAILY_QUOTA_PER_SOURCE 必须为正整数: $dailyQuotaPerSource")
        }
        if (rateLimitRequests <= 0) {
            throw RegistrationPolicyException(
                "CFG-28 OCH_REG_RATE_LIMIT_PER_SOURCE 次数必须为正整数: $rateLimitRequests")
        }
        if (rateLimitWindowSeconds <= 0) {
            throw RegistrationPolicyException(
                "CFG-28 速率时间窗必须与次数一并写明且为正整数（秒）: $rateLimitWindowSeconds")
        }
        if (retryAfterSeconds <= 0) {
            throw RegistrationPolicyException(
                "CFG-35 OCH_LIMIT_RETRY_AFTER_SECONDS 必须为正整数: $retryAfterSeconds")
        }
    }
}

/** 策略非法（部署配置缺失或非正整数）：启动期即失败，不静默降级。 */
class RegistrationPolicyException(message: String) : RuntimeException(message)

/** 自助注册整体关闭（CFG-25）：仅拒绝新自助注册，已有账号与凭证完全不受影响。 */
class SelfRegistrationDisabledException :
    RuntimeException("自助注册已整体关闭（CFG-25 OCH_REG_SELF_ENABLED=false），仅保留真人注册通道")

/** 来源被封禁（FR-ACC-011 异常封禁 / SEC-016）：该来源不得再发起新自助注册。 */
class RegistrationSourceBannedException(sourceIdentifier: String, reason: String) :
    RuntimeException("注册来源已被封禁: $sourceIdentifier（处置原因: $reason）")
// 已登记错误码中无「注册来源封禁」专项码（OCH-2005 的判据是邀请 / 验证信息本身无效，
// 封禁拒绝的是来源而非邀请材料），按 T-P1-02 UsernameTaken 的同口径：域层只抛冲突语义，
// API 层错误码映射待契约登记自助注册路由（T-P2-09）时随接口一并确定，不就地发明新码。

/** 邀请或验证信息无效（OCH-2005：不存在、过期或已用尽）。 */
class InviteInvalidException :
    RuntimeException("邀请或验证信息无效（OCH-2005：不存在、已过期或已用尽）") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_2005
}

/**
 * 请求速率过高（OCH-5001 / CFG-28）：同一来源时间窗内的注册请求次数超限。
 * 返回建议退避（CFG-35）；计数含被拒绝的尝试（挡脚本连点，CFG-28 用途）。
 */
class RegistrationRateLimitedException(
    sourceIdentifier: String,
    val limit: Int,
    val windowSeconds: Long,
    val retryAfterSeconds: Long,
) : RuntimeException(
    "注册请求速率过高（CFG-28 OCH_REG_RATE_LIMIT_PER_SOURCE）：来源 $sourceIdentifier " +
        "在 ${windowSeconds} 秒窗口内已发起 $limit 次请求，建议退避 ${retryAfterSeconds} 秒",
) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_5001
}

/**
 * 每来源每天注册配额用尽（CFG-27）：同一来源当天（UTC 日）已成功注册的账号数达到上限。
 * 31 个登记错误码中无「注册配额超限」专项码，按已登记的 OCH-5001（容量 / 资源保护）映射，
 * message 点名 CFG-27 与剩余时间，不发明新码；次日自动恢复（配额按 UTC 日滚动）。
 */
class RegistrationQuotaExceededException(
    sourceIdentifier: String,
    val dailyQuota: Int,
) : RuntimeException(
    "注册来源 $sourceIdentifier 已达每日配额 $dailyQuota 个账号" +
        "（CFG-27 OCH_REG_DAILY_QUOTA_PER_SOURCE，按 UTC 日计，次日自动恢复）",
) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_5001
}

/** 单次自助注册结果：新账号与立即可用的首份 Agent 凭证（规格 10.12：创建账号→立即获得凭证）。 */
data class RegistrationOutcome(
    val accountId: String,
    val actorTypeWire: String,
    val registerChannelWire: String,
    val credentialId: String,
    val credentialToken: String,
)
