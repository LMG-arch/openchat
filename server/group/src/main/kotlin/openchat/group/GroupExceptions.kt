package openchat.group

import openchat.contracts.error.OchErrorCode

/**
 * 群领域异常（T-P6-01）。错误码全部取自既有登记字典（contracts/errors.yaml 41 码），
 * 不发明新码——白名单硬门禁。
 */

/**
 * 群成员上限 / 每账号群数上限超出（FR-GRP-002「超限必须返回明确错误，不得静默截断」）。
 * 映射 OCH-1007（字段值超限）：上限由构造参数注入（19.2 基线 100 人 / 50 群，
 * 不写死在代码里），异常消息点名变量语义与两个实际数值，便于调用方与原值对账。
 */
class GroupLimitExceededException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1007
}

/** 群字段不合法（名称为空 / 超长 / 角色或状态越界）：OCH-1007。 */
class GroupFieldException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1007
}

/**
 * 越权执行群管理动作（非 owner 解散 / 非 owner·admin 移除 / 改角色，或对自己执行移除）：
 * OCH-3001（非本账号资源 / 无该资源能力），不暴露群成员构成。
 */
class GroupAccessDeniedException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/**
 * 群状态不允许该动作（已解散后再建成员 / 改名 / 发消息；或群行缺失 fail closed）：
 * OCH-3004（不满足当前状态前提的交互拒绝）。
 */
class GroupUnavailableException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3004
}

/**
 * 群会话 / 成员行不存在。OCH-3001：与「非成员」同形，不泄露群与会话的存在性
 * （D-A-061 / D-A-075 同形先例）。
 */
class GroupNotFoundException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/** 账号不在可交互状态（注销中 / 已注销 / 不存在）：OCH-3004（同 ConversationAccountUnavailableException 口径）。 */
class GroupAccountUnavailableException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3004
}

/** 跨服务器成员邀请（FR-GRP-008）：OCH-1003（引用目标不在本实例，注册拒绝语义）。 */
class GroupCrossServerException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1003
}
