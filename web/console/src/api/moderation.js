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

/**
 * OCH-4002：服务端状态不允许该动作。resolve / ban 的语义是「举报已非 open」（重复处置），
 * 解封（D-A-398）的语义是「账号当前不在封禁中」——同一错误码，按调用点解释。
 */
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
 *        成功返回时 `preconditionSatisfied=true` 表示第一步因「已处置」被跳过；
 *        第二步失败时抛出的错误**始终**携带 `preconditionSatisfied=true`（执行到第二步
 *        即说明前置处置已达成），调用方据此提示「处置已记录，请重试封禁执行」。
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

  const encodedReportId = encodeURIComponent(String(reportId))
  const encodedAccountId = encodeURIComponent(String(accountId))

  let preconditionSatisfied = false
  try {
    await request(`/api/admin/v1/moderation/reports/${encodedReportId}/resolution`, {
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
    const payload = await request(`/api/admin/v1/moderation/accounts/${encodedAccountId}/ban`, {
      method: 'POST',
      authToken,
      idempotentKey: `${key}-ban`,
      body: { report_id: reportId, reason },
    })
    return { preconditionSatisfied, payload }
  } catch (exc) {
    // 执行到第二步即说明前置处置已达成：第一步成功落库，或第一步返回 OCH-4002
    // 被判为「已处置」（置于上方 preconditionSatisfied=true）。两种情况都必须给
    // 错误打标，页面才能提示「处置已记录，请重试封禁执行」；否则用户看到裸超时 /
    // 令牌过期提示，误以为什么都没发生，而举报已 resolved、封禁入口也随之消失。
    if (exc && typeof exc === 'object') {
      exc.preconditionSatisfied = true
    }
    throw exc
  }
}

/**
 * 处置单条举报（resolved / dismissed），并把「上次其实已成功、本次是重试」识别为幂等成功。
 *
 * 背景（D-A-397，与 banWithResolution 同族）：单步处置在响应丢失（超时 / 断网）后重试时，
 * 服务端对非 open 举报返回 OCH-4002「不可重复处置」。旧实现把它当硬失败：既不刷新列表，
 * 也不告诉用户举报其实已处置，用户看着仍为 open 的陈旧行反复点击、永远失败。
 *
 * 语义边界：OCH-4002 只能说明「举报当前不是 open」，不能证明是本次请求达成的处置。
 * 因此本函数只返回 `alreadyHandled=true` 让调用方给出中性提示并刷新队列，
 * **不**宣称本次 decision / action 已生效（可能是他人先行的不同处置）。
 * 其他错误（传输层、参数、权限、不存在）照常抛出，绝不误判为已处置。
 *
 * @param {object} options
 * @param {(path: string, options?: object) => Promise<object>} options.request
 * @param {string} [options.authToken]
 * @param {string} options.reportId
 * @param {'resolved'|'dismissed'} options.decision
 * @param {string|null} [options.action] decision=resolved 时必填，dismissed 时必须缺省
 * @param {string} options.reason 处置理由（服务端必填，≤1000 字）
 * @param {string} [options.idempotentKey] 业务稳定幂等键；缺省按举报 + 决策派生
 * @returns {Promise<{alreadyHandled: boolean, payload: object|null}>}
 */
export async function resolveReportOrAlreadyHandled({
  request,
  authToken = null,
  reportId,
  decision,
  action = null,
  reason,
  idempotentKey = null,
} = {}) {
  if (typeof request !== 'function') throw new TypeError('resolveReportOrAlreadyHandled 需要 request 传输函数')
  if (!reportId) throw new TypeError('resolveReportOrAlreadyHandled 缺少 reportId')
  if (decision !== 'resolved' && decision !== 'dismissed') {
    throw new TypeError(`resolveReportOrAlreadyHandled decision 非法: ${decision}`)
  }
  if (typeof reason !== 'string' || reason.trim() === '') {
    throw new TypeError('resolveReportOrAlreadyHandled 缺少 reason')
  }
  if (decision === 'resolved' && !action) {
    throw new TypeError('resolveReportOrAlreadyHandled decision=resolved 必须给出 action')
  }
  if (decision === 'dismissed' && action) {
    throw new TypeError('resolveReportOrAlreadyHandled decision=dismissed 不得携带 action')
  }

  const body = { decision, reason }
  if (decision === 'resolved') body.action = action
  // dismissed 不得携带 action（契约面封闭），上面已拒绝显式 action，这里构造也不写入。
  const key = idempotentKey || `console-resolve-${reportId}-${decision}${action ? `-${action}` : ''}`

  try {
    const payload = await request(`/api/admin/v1/moderation/reports/${encodeURIComponent(String(reportId))}/resolution`, {
      method: 'POST',
      authToken,
      idempotentKey: key,
      body,
    })
    return { alreadyHandled: false, payload }
  } catch (exc) {
    if (isAlreadyResolvedError(exc)) return { alreadyHandled: true, payload: null }
    throw exc
  }
}

/**
 * 管理面写操作失败分类（D-A-399）。
 *
 * 管理员令牌 900 秒过期后，服务端 `AdminAuthService.verifyToken` 对任何写操作都返回
 * OCH-2001；队列加载 `loadReports()` 已按该码退回登录，但三个写操作此前只把错误写进
 * `resolveError`，页面保持「已登录」，用户只能手动退出。这里把判定收敛为纯函数，
 * 供页面统一执行「退回登录态」或「展示处置错误」。
 *
 * 边界：OCH-2001 优先于 `preconditionSatisfied`——令牌已失效就不能继续操作；但封禁
 * 编排第一步已落库时必须保留「处置已记录」的信息，避免重新登录后误以为什么都没发生。
 *
 * @param {Error & {code?: string, preconditionSatisfied?: boolean, retryable?: boolean}} exc
 * @returns {{logout: true, message: string} | {logout: false, error: object}}
 */
export function classifyMutationFailure(exc) {
  if (exc && exc.code === 'OCH-2001') {
    const message = exc.preconditionSatisfied
      ? `${exc.message}（处置已记录；管理员登录已过期，请重新登录后重试封禁执行）`
      : '管理员登录已过期，请重新登录'
    return { logout: true, message }
  }
  if (exc && exc.preconditionSatisfied) {
    // 处置已落库：可重试的传输失败提示重试封禁；服务端明确拒绝（如处置动作不是
    // ban / 举报状态不符）则如实说明，不用「请重试」掩盖不可重试的拒绝。
    const suffix = exc.retryable
      ? '（处置已记录，请重试封禁执行）'
      : '（处置已记录；封禁执行未完成）'
    return { logout: false, error: Object.assign(exc, { message: `${exc.message}${suffix}` }) }
  }
  return { logout: false, error: exc }
}

/**
 * 解封账号，并把「账号当前不在封禁中」识别为中性成功（D-A-398，与 D-A-395 / D-A-397 同族）。
 *
 * 背景：`unbanTarget()` 成功后不刷新队列，且「解封」按钮对任意目标账号常显；服务端
 * `ModerationService.liftBan` 对已解封账号返回 OCH-4002。响应丢失后重试、或对已解封 /
 * 从未封禁的账号再次点击，旧实现显示成硬失败，与 ban / resolve 两条路径的可重入语义不一致。
 *
 * 语义边界：OCH-4002 只说明「账号当前不在封禁中」，不能证明是本次请求达成的解封，
 * 因此返回 `alreadyLifted=true` 供调用方给中性提示并刷新队列，**不**宣称本次操作生效。
 * 其余错误照常抛出：从未封禁（OCH-3001）与传输层失败都不是「已处于目标状态」的证明，
 * 也不能互相掩盖。
 *
 * @param {object} options
 * @param {(path: string, options?: object) => Promise<object>} options.request
 * @param {string} [options.authToken]
 * @param {string} options.accountId
 * @param {string} options.reason 解封理由（服务端必填）
 * @param {string} [options.idempotentKey] 业务稳定幂等键；缺省按账号派生
 * @returns {Promise<{alreadyLifted: boolean, payload: object|null}>}
 */
export async function liftBanOrAlreadyLifted({
  request,
  authToken = null,
  accountId,
  reason,
  idempotentKey = null,
} = {}) {
  if (typeof request !== 'function') throw new TypeError('liftBanOrAlreadyLifted 需要 request 传输函数')
  if (!accountId) throw new TypeError('liftBanOrAlreadyLifted 缺少 accountId')
  if (typeof reason !== 'string' || reason.trim() === '') {
    throw new TypeError('liftBanOrAlreadyLifted 缺少 reason')
  }

  // 幂等键按业务稳定（同一账号的重复重试同键），管理面当前只用幂等键写审计。
  const key = idempotentKey || `console-unban-${accountId}`

  try {
    const payload = await request(`/api/admin/v1/moderation/accounts/${encodeURIComponent(String(accountId))}/ban`, {
      method: 'DELETE',
      authToken,
      idempotentKey: key,
      body: { reason },
    })
    return { alreadyLifted: false, payload }
  } catch (exc) {
    if (isAlreadyResolvedError(exc)) return { alreadyLifted: true, payload: null }
    throw exc
  }
}
