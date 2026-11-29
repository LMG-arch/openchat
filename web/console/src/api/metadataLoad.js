// 只读元信息页的加载状态机（D-A-402）。
//
// 背景：总览 / 注册配置 / 服务器设置三页原先只在 onMounted 里请求一次
// `GET /api/server/v1/metadata`，失败后页面永久停在错误态——服务器重启、升级或
// 网络瞬断之后，运维往往只能靠切换路由或整页刷新才能恢复，而故障现场打开的可能
// 正是这几页。本模块把「加载 / 成功 / 失败 / 重试」收敛成可 node 真执行的状态机，
// 并用单调 attempt 序号丢弃晚到的旧响应，避免重试时旧结果覆盖新结果。
//
// 纯 ESM、无 Vue 依赖：判据在 node 里直接 import 执行，不依赖浏览器环境。

/** 初始状态：尚未发起任何加载。 */
export function createLoadState() {
  return { status: 'idle', error: null, data: null, attempt: 0 }
}

/**
 * 开始一次新的加载尝试。重试期间保留上一次的数据，便于界面区分
 * 「首次加载」与「刷新失败」；错误在成功或失败时才会被覆盖。
 */
export function beginAttempt(state) {
  const attempt = (state?.attempt ?? 0) + 1
  return {
    status: 'loading',
    error: null,
    data: state?.data ?? null,
    attempt,
  }
}

/** 本次尝试成功。 */
export function succeeded(state, data) {
  return {
    status: 'ready',
    error: null,
    data: data ?? null,
    attempt: state?.attempt ?? 0,
  }
}

/**
 * 本次尝试失败。error 归一化为 `{code, message, retryable}`，
 * 缺失字段用保守缺省值，绝不臆造「可重试」。
 */
export function failed(state, error) {
  return {
    status: 'error',
    error: normalizeError(error),
    data: null,
    attempt: state?.attempt ?? 0,
  }
}

/** 把任意抛出物归一化为稳定的错误视图输入。 */
export function normalizeError(error) {
  if (error && typeof error === 'object') {
    const code = typeof error.code === 'string' && error.code ? error.code : 'CLIENT-UNKNOWN'
    const message = typeof error.message === 'string' && error.message
      ? error.message
      : '请求失败'
    return { code, message, retryable: error.retryable === true }
  }
  return { code: 'CLIENT-UNKNOWN', message: String(error), retryable: false }
}

/**
 * 错误态的渲染视图：码 / 消息 / 是否可重试 / 提示语。
 * 非错误态返回 null，模板据此决定是否渲染错误块。
 */
export function metadataErrorView(state) {
  const error = state?.error
  if (!error) return null
  return {
    code: error.code,
    message: error.message,
    retryable: error.retryable,
    hint: error.retryable
      ? '该错误可重试：请点击「重试」，或稍后重新打开本页。'
      : '请检查服务端部署配置或稍后再试。',
  }
}

/**
 * 元信息加载控制器。
 *
 * - 每次 [load] 递增单调序号；只有**序号最新**的那次尝试允许写回状态，
 *   保证晚到的旧响应不会覆盖新响应（重试 / 并发刷新都安全）。
 * - [load] 永不抛出：失败被收敛为 `status: 'error'` 的快照，页面不会白屏。
 * - 响应缺少对象形态的 `data` 段（三段封装契约违例）按不可重试错误处理，
 *   不把 `null` 交给模板去解引用。
 */
export class MetadataLoadController {
  constructor(fetchMetadata) {
    if (typeof fetchMetadata !== 'function') {
      throw new TypeError('fetchMetadata 必须是函数')
    }
    this._fetchMetadata = fetchMetadata
    this._state = createLoadState()
    this._seq = 0
  }

  get snapshot() {
    return this._state
  }

  async load() {
    const attempt = ++this._seq
    this._state = beginAttempt(this._state)

    let next
    try {
      const body = await this._fetchMetadata()
      const data = body && typeof body === 'object' ? body.data : undefined
      if (data === null || typeof data !== 'object' || Array.isArray(data)) {
        next = failed(this._state, {
          code: 'CLIENT-INVALID-RESPONSE',
          message: '元信息响应缺少对象形态的 data 段',
          retryable: false,
        })
      } else {
        next = succeeded(this._state, data)
      }
    } catch (exc) {
      next = failed(this._state, exc)
    }

    // 晚到的旧尝试：丢弃结果，返回当前（更新尝试的）快照。
    if (attempt !== this._seq) return this._state
    this._state = next
    return this._state
  }
}
