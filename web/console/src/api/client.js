// openchat 统一三段封装客户端（手册 2.4：data / meta / error）。
// 白名单硬门禁：本文件只允许调用 contracts/routes.allowlist.yaml 已登记的接口；
// 骨架阶段（T-P1-10）已登记且前端可用的仅 GET /api/server/v1/metadata（T-P1-07 登记）。
// 其余管理能力随 /api/admin/v1 契约登记后在此扩展，禁止调用未登记路径。

const API_VERSION = 'v1'

async function request(path) {
  const response = await fetch(path, {
    headers: { 'X-Openchat-Api-Version': API_VERSION },
  })
  let body
  try {
    body = await response.json()
  } catch {
    const err = new Error(`响应不是 JSON（HTTP ${response.status}）`)
    err.code = 'OCH-7002'
    throw err
  }
  if (body.error) {
    const err = new Error(body.error.message || `请求失败（${body.error.code}）`)
    err.code = body.error.code
    err.retryable = body.error.retryable === true
    err.retryAfterSeconds = body.error.retryAfterSeconds ?? null
    throw err
  }
  return body
}

/** GET /api/server/v1/metadata（T-P1-07 登记，auth: none）：总览 / 注册配置 / 服务器设置页共用。 */
export function fetchServerMetadata() {
  return request('/api/server/v1/metadata')
}
