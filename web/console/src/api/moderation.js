// 审核处置编排（D-A-395）：把「处置举报为 ban → 封禁账号」两步做成可重入操作。
//
// 背景（审查 SUGGESTION-1）：两步是独立请求。第一步成功后若第二步因超时 / 断网失败，
// 用户按传输层提示重试时，举报已是 resolved，服务端对重复处置返回 OCH-4002；
// 旧实现把它当终态，永远到不了封禁，账号的 Agent 凭证 / 设备会话 / 推送令牌都不被吊销
// （AC-13「封禁即时生效」被架空）。
//
// 重入语义：第一步返回 OCH-4002 视为「前置处置已达成」，继续第二步。安全性由服务端保证：
// `ModerationService.banAccount` 要求举报 status=resolved 且存在 action=ban 的处置流水，
// 不满足则拒绝（不会误封）；已封禁账号幂等返回现状。
//
// 本模块不依赖 Vue，路径一律写完整的管理面前缀（路由白名单为唯一真相源），
// 传输层由调用方注入，便于 node 判据真实执行。

/** 重复处置：服务端对非 open 举报再次 resolve 时返回的错误码。 */
export function isAlreadyResolvedError(exc) {
  return Boolean(exc && exc.code === 'OCH-4002')
}

/**
 * 先处置举报为 ban，再封禁账号。
 *
 * @param {object} options
 * @param {(path: string, options?: object) => Promise<object>} options.request
 *        传输函数（与被测页面共用 `api/client.js` 的加固 `request`）。
 * @param {string} options.authToken 管理员令牌；随每次请求显式传给传输层。
 * @param {string} options.reportId
 * @param {string} options.accountId
 * @param {string} options.reason 封禁理由（服务端必填，≤1000 字）
 * @param {string} [options.note] 处置理由（第一步）
 * @param {string} [options.idempotentKey] 业务稳定幂等键前缀；缺省按举报派生
 * @returns {Promise<{preconditionSatisfied: boolean, payload: object}>}
 *        `preconditionSatisfied` 为 true 表示第一步因「已处置」被跳过，
 *        调用方应把第二步失败提示为「处置已记录，请重试封禁执行」。
 */
export async function banWithResolution({
  request,
  authToken = null,
  reportId,
  accountId,
  reason,
  note = '封禁处置',
  idempotentKey = null,
} = {}) {
  if (typeof request !== 'function') throw new TypeError('banWithResolution 需要 request 传输函数')
  if (!reportId) throw new TypeError('banWithResolution 缺少 reportId')
  if (!accountId) throw new TypeError('banWithResolution 缺少 accountId')
  if (typeof reason !== 'string' || reason.trim() === '') {
    throw new TypeError('banWithResolution 缺少 reason')
  }

  // 幂等键按业务稳定（同一举报的两次重试同键），便于审计关联；
  // 管理面当前只用幂等键写审计、不做去重，因此不改变服务端语义。
  const key = idempotentKey || `console-ban-${reportId}`

  let preconditionSatisfied = false
  try {
    await request(`/api/admin/v1/moderation/reports/${reportId}/resolution`, {
      method: 'POST',
      authToken,
      idempotentKey: `${key}-resolution`,
      body: { decision: 'resolved', action: 'ban', reason: note },
    })
  } catch (exc) {
    if (!isAlreadyResolvedError(exc)) throw exc
    preconditionSatisfied = true
  }

  try {
    const payload = await request(`/api/admin/v1/moderation/accounts/${accountId}/ban`, {
      method: 'POST',
      authToken,
      idempotentKey: `${key}-ban`,
      body: { report_id: reportId, reason },
    })
    return { preconditionSatisfied, payload }
  } catch (exc) {
    if (preconditionSatisfied && exc && typeof exc === 'object') {
      exc.preconditionSatisfied = true
    }
    throw exc
  }
}
