package openchat.governance

import openchat.contracts.error.OchErrorCode

/**
 * 治理领域异常（T-P6-09）。错误码全部取自既有登记字典（contracts/errors.yaml 41 码），
 * 不发明新码——白名单硬门禁。
 */

/** 举报 / 屏蔽 / 处置字段不合法（原因码越界、举报自己、reason 为空）：OCH-1007。 */
class GovernanceFieldException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1007
}

/**
 * 目标资源不存在或调用方无权访问。**一律同形**：不存在的资源、不可访问的资源、
 * 他人的举报、未屏蔽的账号全部返回本异常——不暴露存在性与关系状态
 * （D-A-061 / D-A-075 同形先例，SEC-009）。
 */
class GovernanceNotFoundException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/** 举报 / 处置状态不允许该动作（已处置举报再撤回、重复处置、解封未封禁账号）：OCH-4002。 */
class GovernanceStateException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4002
}

/** 管理员认证失败（账号名不等于 CFG-05 登记值 / 口令错误）：OCH-2001 同形，不区分哪一种。 */
class GovernanceAdminAuthException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_2001
}
