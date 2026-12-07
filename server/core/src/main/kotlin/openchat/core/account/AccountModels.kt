package openchat.core.account

import openchat.contracts.error.OchErrorCode

/**
 * 账号领域模型（规格 11 / T-P1-01）。
 *
 * H02：`actorType` 是纯展示与风控字段——领域服务层不存在任何以它为条件的权限分支，
 * 类型可改且只影响展示。统一身份实体：真人与 Agent 生成能力等价的账号（FR-ACC-005）。
 */

enum class ActorType(val wire: String) {
    HUMAN("human"),
    AI("ai"),
    ;

    companion object {
        fun fromWire(value: String): ActorType? = entries.firstOrNull { it.wire == value }
    }
}

enum class AccountStatus(val wire: String) {
    ACTIVE("active"),
    DEACTIVATING("deactivating"),
    DEACTIVATED("deactivated"),
    ;

    companion object {
        fun fromWire(value: String): AccountStatus? = entries.firstOrNull { it.wire == value }
    }
}

enum class RegisterChannel(val wire: String) {
    HUMAN("human"),
    AGENT("agent"),
    ;

    companion object {
        fun fromWire(value: String): RegisterChannel? = entries.firstOrNull { it.wire == value }
    }
}

enum class PresenceState(val wire: String) {
    ONLINE("online"),
    OFFLINE("offline"),
    INVISIBLE("invisible"),
    DEACTIVATING("deactivating"),
    ;

    companion object {
        fun fromWire(value: String): PresenceState? = entries.firstOrNull { it.wire == value }
    }
}

data class Account(
    val accountId: String,
    val actorType: ActorType,
    val status: AccountStatus,
    val registerChannel: RegisterChannel,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

data class AccountProfile(
    val accountId: String,
    val displayName: String,
    val avatarMediaId: String?,
    val signature: String?,
    val bio: String?,
    val profileVersion: Long,
    val source: String,
    val credentialId: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
    val coverMediaId: String? = null,
    val gender: String? = null,
    val birthday: String? = null,
    val region: String? = null,
    val occupation: String? = null,
    val website: String? = null,
    val tags: List<String>? = null,
)

/** 资料字段增量补丁：区分「未传（保持原值）」与「显式设为某值 / null 清空」。 */
sealed class ProfileFieldPatch<out T> {
    data object Unchanged : ProfileFieldPatch<Nothing>()
    data class Set<T>(val value: T?) : ProfileFieldPatch<T>()
}

data class AccountPresence(
    val accountId: String,
    val presenceState: PresenceState,
    val source: String,
    val credentialId: String?,
    val updatedAt: String,
    val rowVersion: Long,
)

/** 账号不存在：HTTP 层负责不暴露存在性的响应形态（OCH-3001 rule），领域层只报缺失。 */
class AccountNotFoundException(accountId: String) :
    RuntimeException("账号不存在: $accountId")

/** 字段值非法（枚举 / 取值范围），对应契约登记的 OCH-1007。 */
class AccountFieldException(message: String, val errorCode: OchErrorCode = OchErrorCode.OCH_1007) :
    RuntimeException(message)

/** 状态转换与当前账号状态冲突（如已注销账号再设在线），对应 OCH-1007 取值约束。 */
class AccountStateException(message: String, val errorCode: OchErrorCode = OchErrorCode.OCH_1007) :
    RuntimeException(message)

/** 资料并发版本冲突：请求基于过期 row_version。 */
class ProfileVersionConflictException(message: String) :
    RuntimeException(message) {
    /** 并发状态冲突对应既有登记码 OCH-4001（不新增错误码，D-A-200）。 */
    val errorCode: OchErrorCode = OchErrorCode.OCH_4001
}
