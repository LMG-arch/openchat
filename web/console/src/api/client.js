// openchat 统一三段封装客户端（手册 2.4：data / meta / error）。
// 白名单硬门禁：本文件只允许调用 contracts/routes.allowlist.yaml 已登记的接口；
// 骨架阶段（T-P1-10）已登记且前端可用的仅 GET /api/server/v1/metadata（T-P1-07 登记）。
// 其余管理能力随 /api/admin/v1 契约登记后在此扩展，禁止调用未登记路径。
//
// 传输层失败（超时 / 断网 / 响应不是 JSON / 非 2xx 且无结构化 error）不是契约错误码：
// `contracts/errors.yaml` 里没有对应的 `OCH-` 码（平台段 7002 的语义是「迁移失败」），
// 因此统一以 `CLIENT-*` 本地标记标注，不冒充任何服务端错误码（D-A-392）。
// 服务端返回的结构化 `error` 仍原样保留 `code` / `retryable` / `retryAfterSeconds`。

const API_VERSION = 'v1'

/** 单次请求的缺省超时；服务端无响应时页面不能永久停在「正在加载」。 */
export const REQUEST_TIMEOUT_MS = 30000

function clientError(code, message, extra = {}) {
  const err = new Error(message)
  err.code = code
  Object.assign(err, extra)
  return err
}

/**
 * 发送已登记接口请求并按三段封装返回响应体。
 *
 * @param {string} path 已登记接口路径
 * @param {{
 *   timeoutMs?: number,
 *   fetchImpl?: typeof fetch,
 *   method?: string,
 *   headers?: Record<string, string>,
 *   body?: unknown,
 *   authToken?: string | null,
 *   idempotentKey?: string | null,
 * }} [options]
 *   `timeoutMs` / `fetchImpl` 仅用于测试注入；业务页面一律使用缺省值。
 *   超时覆盖「连接 + 响应体读取」全程，GET 与写请求同一套判据。
 */
export async function request(path, options = {}) {
  const timeoutMs = options.timeoutMs ?? REQUEST_TIMEOUT_MS
  const fetchImpl = options.fetchImpl ?? globalThis.fetch
  const headers = { 'X-Openchat-Api-Version': API_VERSION, ...(options.headers ?? {}) }
  const init = { method: options.method ?? 'GET', headers, signal: null }
  if (options.authToken) headers.Authorization = `Bearer ${options.authToken}`
  if (options.idempotentKey) headers['X-Openchat-Idempotency-Key'] = options.idempotentKey
  if (options.body !== undefined) {
    headers['Content-Type'] ??= 'application/json'
    init.body = typeof options.body === 'string' ? options.body : JSON.stringify(options.body)
  }
  const controller = new AbortController()
  init.signal = controller.signal
  const timer = setTimeout(() => controller.abort(), timeoutMs)
  let response
  try {
    try {
      response = await fetchImpl(path, init)
    } catch (exc) {
      if (controller.signal.aborted || exc?.name === 'AbortError') {
        throw clientError(
          'CLIENT-TIMEOUT',
          `请求超时（${timeoutMs} ms）：${path}`,
          { retryable: true },
        )
      }
      throw clientError(
        'CLIENT-NETWORK',
        `无法连接服务器：${exc?.message ?? exc}`,
        { retryable: true },
      )
    }

    let body
    try {
      body = await response.json()
    } catch (exc) {
      if (controller.signal.aborted || exc?.name === 'AbortError') {
        throw clientError(
          'CLIENT-TIMEOUT',
          `请求超时（${timeoutMs} ms）：${path}`,
          { retryable: true },
        )
      }
      throw clientError(
        'CLIENT-INVALID-RESPONSE',
        `响应不是 JSON（HTTP ${response.status}）`,
        { status: response.status, retryable: response.status >= 500 },
      )
    }

    if (body === null || typeof body !== 'object' || Array.isArray(body)) {
      throw clientError(
        'CLIENT-INVALID-RESPONSE',
        `响应不是三段封装对象（HTTP ${response.status}）`,
        { status: response.status, retryable: response.status >= 500 },
      )
    }
    if (body.error && typeof body.error === 'object' && !Array.isArray(body.error)) {
      const code = String(body.error.code ?? 'CLIENT-INVALID-RESPONSE')
      const err = clientError(
        code,
        body.error.message || `请求失败（${code}）`,
        {
          retryable: body.error.retryable === true,
          retryAfterSeconds: body.error.retry_after_seconds ?? body.error.retryAfterSeconds ?? null,
          status: response.status,
        },
      )
      throw err
    }
    if (!response.ok) {
      // 非 2xx 且没有结构化 error：不能当成功返回（否则页面读到空对象白屏）。
      throw clientError(
        'CLIENT-HTTP-ERROR',
        `服务器返回 HTTP ${response.status}`,
        { status: response.status, retryable: response.status >= 500 },
      )
    }
    return body
  } finally {
    clearTimeout(timer)
  }
}

/** GET /api/server/v1/metadata（T-P1-07 登记，auth: none）：总览 / 注册配置 / 服务器设置页共用。 */
export function fetchServerMetadata(options = {}) {
  return request('/api/server/v1/metadata', options)
}
