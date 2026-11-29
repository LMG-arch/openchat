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

// ---------------------------------------------------------------------------
// 元信息形态校验（D-A-405）
//
// 契约 `contracts/schemas/server.schema.json` 把 `server_id` / `display_name` /
// `base_url` / `cert_fingerprint` / `server_version` / `contract_version` /
// `federation` / `registration` / `media` 及其内部字段列为 required。页面对这些
// 字段直接解引用（如 `metadata.federation.enabled`、`formatBytes(metadata.media.*)`、
// `registration.self_enabled ? '开启' : '关闭'`）：缺字段会让模板在渲染期对
// `undefined` 解引用而报错，或把「未知」静默显示成「关闭」/「undefined B」。
//
// 因此把 required 校验放在加载边界：形态违例按不可重试的 CLIENT-INVALID-RESPONSE
// 处理，页面落到既有错误态，绝不用假值或空值冒充成功。只校验 required 的存在与
// 基础类型，不因未知附加字段失败（向后兼容更新版服务端），也不校验可选字段
// （`transcription` / `push` / `relay` / `registration.method` /
// `registration.daily_quota_per_source`，模板均有 `v-if` 守卫）。
// ---------------------------------------------------------------------------

const REQUIRED_STRING_FIELDS = [
  'server_id',
  'display_name',
  'base_url',
  'cert_fingerprint',
  'server_version',
  'contract_version',
]

const REQUIRED_MEDIA_INTEGER_FIELDS = [
  'max_file_bytes',
  'max_voice_seconds',
  'storage_bytes_per_account',
]

function isRecord(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

/**
 * 按 `ServerMetadata.required` 校验元信息形态，返回问题路径列表。
 * 空列表表示通过；路径用点号表达嵌套位置（如 `federation.enabled`）。
 */
export function validateMetadata(data) {
  if (!isRecord(data)) return ['<root>']
  const problems = []

  for (const key of REQUIRED_STRING_FIELDS) {
    const value = data[key]
    if (typeof value !== 'string' || value.length === 0) problems.push(key)
  }

  if (!isRecord(data.federation)) {
    problems.push('federation')
  } else {
    if (typeof data.federation.enabled !== 'boolean') problems.push('federation.enabled')
    if (typeof data.federation.disabled_notice_enabled !== 'boolean') {
      problems.push('federation.disabled_notice_enabled')
    }
  }

  if (!isRecord(data.registration)) {
    problems.push('registration')
  } else if (typeof data.registration.self_enabled !== 'boolean') {
    problems.push('registration.self_enabled')
  }

  if (!isRecord(data.media)) {
    problems.push('media')
  } else {
    for (const key of REQUIRED_MEDIA_INTEGER_FIELDS) {
      const value = data.media[key]
      if (!Number.isInteger(value) || value < 1) problems.push(`media.${key}`)
    }
  }

  return problems
}

/** 把问题路径列表渲染成人类可读的错误消息（最多点名 3 条）。 */
export function formatMetadataProblems(problems) {
  const shown = problems.slice(0, 3).join('、')
  const suffix = problems.length > 3 ? `（共 ${problems.length} 项）` : ''
  return `元信息缺少必填字段或类型不符：${shown}${suffix}`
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
        const problems = validateMetadata(data)
        if (problems.length > 0) {
          next = failed(this._state, {
            code: 'CLIENT-INVALID-RESPONSE',
            message: formatMetadataProblems(problems),
            retryable: false,
          })
        } else {
          next = succeeded(this._state, data)
        }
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
