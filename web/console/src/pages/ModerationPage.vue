<script setup>
// 内容审核与举报页（T-P6-09 / H17 / FG-17 / AC-37 / AC-13 / 规格 1499 行最小导航集合第 8 项）。
//
// 数据来源仅为本任务已登记的管理面接口（契约先行，白名单硬门禁）：
//   POST /api/admin/v1/sessions               管理员登录（CFG-05 账号名 + 口令 → 无状态 HMAC 令牌）
//   GET  /api/admin/v1/moderation/reports     举报队列（按状态过滤 + keyset 游标）
//   POST /api/admin/v1/moderation/reports/{id}/resolution   处置（resolved / dismissed）
//   POST /api/admin/v1/moderation/accounts/{id}/ban         封禁（同事务吊销凭证与会话，即时生效）
//   DELETE /api/admin/v1/moderation/accounts/{id}/ban       解封（封禁行置 lifted_at）
// 未登记接口一律不调用；页面不自造字段、不伪造数据（R75 禁止空接口）。
// 管理员令牌只存本页内存 + sessionStorage（页面关闭即失效；令牌不落服务端、不进备份）。
import { computed, onMounted, ref } from 'vue'
import { request } from '../api/client.js'
import { newRequestId } from '../api/ids.js'
import {
  banWithResolution,
  classifyMutationFailure,
  liftBanOrAlreadyLifted,
  resolveReportOrAlreadyHandled,
} from '../api/moderation.js'

const TOKEN_KEY = 'openchat.admin.token'
const token = ref(sessionStorage.getItem(TOKEN_KEY) || '')
const username = ref('')
const password = ref('')
const loginError = ref(null)
// 写操作发现管理员令牌过期后退回登录态时展示的一次性提示（D-A-399）。
const loginNotice = ref(null)
const busy = ref(false)

const statusFilter = ref('open')
const reports = ref([])
const listError = ref(null)
const nextCursor = ref(null)
const listLoading = ref(false)

const reason = ref('')
const actionKind = ref('warn')
const resolveError = ref(null)
const lastResult = ref(null)

const isLoggedIn = computed(() => token.value.length > 0)

// 两级代次（D-A-385）：会话代次在每次令牌变化（登录 / 登出 / 401）时递增，
// 使上一会话在途的响应整体失效；请求代次让同一会话内的新加载取代旧加载。
let sessionEpoch = 0
let reportRequestSeq = 0

function resetSessionState() {
  loginError.value = null
  loginNotice.value = null
  reports.value = []
  nextCursor.value = null
  lastResult.value = null
  listError.value = null
  resolveError.value = null
  listLoading.value = false
  busy.value = false
}

function setToken(value) {
  sessionEpoch += 1
  reportRequestSeq += 1
  token.value = value
  if (value) sessionStorage.setItem(TOKEN_KEY, value)
  else sessionStorage.removeItem(TOKEN_KEY)
  resetSessionState()
}

/**
 * 写操作失败的统一落点（D-A-399）：管理员令牌过期（OCH-2001）时与 loadReports 一致
 * 退回登录态，并用一次性提示说明原因；普通失败仍写进处置错误区。分类逻辑在
 * `classifyMutationFailure()` 纯函数中，由 node 判据真实执行。
 */
function applyMutationFailure(exc, epoch) {
  if (epoch !== sessionEpoch) return
  const outcome = classifyMutationFailure(exc)
  if (outcome.logout) {
    setToken('')
    // setToken 会清空瞬时状态，提示必须在退回登录态之后写入。
    loginNotice.value = outcome.message
    return
  }
  resolveError.value = outcome.error
}

/** 举报队列响应只有「请求代次最新 + 会话代次未变 + 过滤条件未变」时才允许写入。 */
function ownsReportResponse(requestId, epoch, requestedFilter) {
  return requestId === reportRequestSeq
    && epoch === sessionEpoch
    && requestedFilter === statusFilter.value
}

/**
 * 管理面统一调用：管理员令牌走 Authorization: Bearer（H08 分离），统一三段封装解包。
 * 传输层（超时 / 断网 / 非 JSON / 非 2xx 无 error）一律走 `api/client.js` 的加固
 * `request()`，与总览 / 注册 / 设置三页同一套判据（D-A-392 / D-A-394）：
 * 超时不再永久挂起，传输失败标 `CLIENT-*`，不误用 `OCH-7002`（迁移失败码）。
 */
async function adminRequest(
  path,
  { method = 'GET', body = null, idempotent = false, idempotentKey = null } = {},
) {
  // 幂等键走 `ids.js`（D-A-396）：普通 HTTP 局域网访问时 `Crypto.randomUUID` 不存在，
  // 直接调用会让审核页在发请求前崩溃；该模块在非安全上下文用 getRandomValues 生成。
  const key = idempotentKey || (idempotent ? newRequestId('console-') : null)
  return request(`/api/admin/v1${path}`, {
    method,
    authToken: token.value,
    idempotentKey: key,
    body: body === null ? undefined : body,
  })
}

async function login() {
  if (busy.value) return
  // 登录响应同样受会话代次约束（D-A-386）：请求在途时若已有 setToken()
  // （登出 / 401 / 另一登录）改变了会话，晚到的成功响应不得复活旧会话，
  // 迟到错误也不得写进新会话的界面上。
  const epoch = sessionEpoch
  busy.value = true
  loginError.value = null
  try {
    // 登录路由不接受旧令牌，单独一次不带 Authorization 的调用（同上走加固传输层）
    const payload = await request('/api/admin/v1/sessions', {
      method: 'POST',
      idempotentKey: newRequestId('console-login-'),
      body: { username: username.value.trim(), password: password.value },
    })
    if (epoch !== sessionEpoch) return
    setToken(payload.data.admin_token)
    password.value = ''
    await loadReports()
  } catch (exc) {
    if (epoch === sessionEpoch) loginError.value = exc
  } finally {
    if (epoch === sessionEpoch) busy.value = false
  }
}

function logout() {
  // setToken('') 递增会话代次、作废在途响应并清空全部瞬时状态。
  setToken('')
}

async function loadReports(cursor = null) {
  const requestId = ++reportRequestSeq
  const epoch = sessionEpoch
  const requestedFilter = statusFilter.value
  listLoading.value = true
  listError.value = null
  try {
    const query = new URLSearchParams()
    if (requestedFilter) query.set('status', requestedFilter)
    if (cursor) query.set('cursor', cursor)
    const suffix = query.toString() ? `?${query.toString()}` : ''
    const payload = await adminRequest(`/moderation/reports${suffix}`)
    if (!ownsReportResponse(requestId, epoch, requestedFilter)) return
    reports.value = payload.data.items || []
    nextCursor.value = payload.data.next_cursor || null
  } catch (exc) {
    if (!ownsReportResponse(requestId, epoch, requestedFilter)) return
    if (exc.code === 'OCH-2001') {
      const outcome = classifyMutationFailure(exc)
      setToken('')
      loginNotice.value = outcome.message
      return
    }
    listError.value = exc
  } finally {
    if (requestId === reportRequestSeq) listLoading.value = false
  }
}

async function resolveReport(report) {
  if (busy.value) return
  const trimmedReason = reason.value.trim()
  if (!trimmedReason) {
    resolveError.value = { code: 'CLIENT-INPUT', message: '请先填写处置理由' }
    lastResult.value = null
    return
  }
  const epoch = sessionEpoch
  busy.value = true
  resolveError.value = null
  lastResult.value = null
  try {
    const decision = actionKind.value === 'dismiss' ? 'dismissed' : 'resolved'
    const action = decision === 'resolved' ? actionKind.value : null
    // D-A-397：单步处置同样可重入——上次响应丢失但服务端已处置时，重试会收到
    // OCH-4002；编排层把它识别为「该举报已被处置」，本页刷新队列并给中性提示，
    // 不再把陈旧行上的重复点击显示成永远失败的硬错误。
    const outcome = await resolveReportOrAlreadyHandled({
      request,
      authToken: token.value,
      reportId: report.report_id,
      decision,
      action,
      reason: trimmedReason,
    })
    if (epoch !== sessionEpoch) return
    lastResult.value = {
      kind: 'resolve',
      reportId: report.report_id,
      decision,
      action: outcome.alreadyHandled || decision !== 'resolved' ? null : (outcome.payload?.data?.action || null),
      alreadyHandled: outcome.alreadyHandled,
    }
    await loadReports()
  } catch (exc) {
    applyMutationFailure(exc, epoch)
  } finally {
    if (epoch === sessionEpoch) busy.value = false
  }
}

async function banTarget(report) {
  if (busy.value) return
  const epoch = sessionEpoch
  busy.value = true
  resolveError.value = null
  lastResult.value = null
  try {
    // 封禁必须有已 resolved + action=ban 的举报依据（D-A-395 编排为可重入两步）：
    // 第一步若返回 OCH-4002（上次已处置成功、本次是重试），视为前置已达成继续封禁；
    // 服务端 banAccount 会校验举报状态与 ban 流水，不满足时拒绝，不会误封。
    const outcome = await banWithResolution({
      request,
      authToken: token.value,
      reportId: report.report_id,
      accountId: report.target_account_id,
      reason: reason.value.trim() || '严重违规',
      note: reason.value.trim() || '封禁处置',
    })
    if (epoch !== sessionEpoch) return
    lastResult.value = {
      kind: 'ban',
      accountId: outcome.payload.data.account_id,
      bannedAt: outcome.payload.data.banned_at,
      preconditionSatisfied: outcome.preconditionSatisfied,
    }
    await loadReports()
  } catch (exc) {
    // D-A-399：令牌过期（含第二步遇 2001）由统一分类处理，保留「处置已记录」信息。
    applyMutationFailure(exc, epoch)
  } finally {
    if (epoch === sessionEpoch) busy.value = false
  }
}

async function unbanTarget(accountId) {
  if (busy.value) return
  const epoch = sessionEpoch
  busy.value = true
  resolveError.value = null
  lastResult.value = null
  try {
    // D-A-398：解封与 ban / resolve 同族可重入——响应丢失后重试、或对已解封账号再次
    // 点击时，服务端返回 OCH-4002；编排层识别为「账号当前不在封禁中」，中性提示并刷新。
    const outcome = await liftBanOrAlreadyLifted({
      request,
      authToken: token.value,
      accountId,
      reason: reason.value.trim() || '申诉通过',
    })
    if (epoch !== sessionEpoch) return
    lastResult.value = {
      kind: 'unban',
      accountId: outcome.alreadyLifted ? accountId : outcome.payload.data.account_id,
      liftedAt: outcome.alreadyLifted ? null : outcome.payload.data.lifted_at,
      alreadyLifted: outcome.alreadyLifted,
    }
    // 与其他处置动作一致：成功后刷新队列，避免界面继续展示陈旧快照。
    await loadReports()
  } catch (exc) {
    applyMutationFailure(exc, epoch)
  } finally {
    if (epoch === sessionEpoch) busy.value = false
  }
}

onMounted(() => {
  if (isLoggedIn.value) loadReports()
})
</script>

<template>
  <h2>内容审核与举报</h2>

  <div v-if="!isLoggedIn" class="card">
    <h3>管理员登录</h3>
    <p class="hint">
      管理员身份与任何账号凭证完全分离（H08）：唯一入口是 CFG-05
      <code>OCH_ADMIN_INITIAL_ACCOUNT</code> 登记的账号名 + 该账号口令；
      令牌为无状态 HMAC、900 秒有效，不落库、不进备份。
    </p>
    <form class="login-form" @submit.prevent="login">
      <label>账号名<input v-model="username" autocomplete="username" required /></label>
      <label>口令<input v-model="password" type="password" autocomplete="current-password" required /></label>
      <button type="submit" :disabled="busy">登录</button>
    </form>
    <div v-if="loginNotice" class="state-error">{{ loginNotice }}</div>
    <div v-if="loginError" class="state-error">
      登录失败 <code>{{ loginError.code }}</code>：{{ loginError.message }}
      <template v-if="loginError.code === 'OCH-2001'">
        （账号名或口令无效——服务端同形拒绝，不区分哪一项错）
      </template>
      <template v-if="loginError.code === 'OCH-7002' && /未配置/.test(loginError.message || '')">
        （服务端未配置 CFG-05，管理面整体不可用）
      </template>
    </div>
  </div>

  <template v-else>
    <div class="card toolbar">
      <span>已登录（管理员令牌有效期 900 秒，过期需重新登录）</span>
      <span class="grow"></span>
      <label class="inline">状态
        <select v-model="statusFilter" @change="loadReports()">
          <option value="open">待处理 open</option>
          <option value="resolved">已处置 resolved</option>
          <option value="dismissed">判不违规 dismissed</option>
          <option value="withdrawn">已撤回 withdrawn</option>
          <option value="">全部</option>
        </select>
      </label>
      <button :disabled="listLoading" @click="loadReports()">刷新</button>
      <button class="ghost" @click="logout">退出</button>
    </div>

    <div v-if="listError" class="state-error">
      队列获取失败 <code>{{ listError.code }}</code>：{{ listError.message }}
    </div>

    <div class="card">
      <h3>处置输入</h3>
      <p class="hint">
        处置不冒充账号（SEC-021）：只追加处置流水并更新举报状态，不产生任何消息 / 动态业务行，
        不改变被处置账号的作者归属与内容。
      </p>
      <div class="kv">
        <span class="k">理由（必填）</span>
        <span class="v"><input v-model="reason" placeholder="处置理由，≤1000 字" /></span>
        <span class="k">处置动作</span>
        <span class="v">
          <select v-model="actionKind">
            <option value="warn">警告 warn</option>
            <option value="remove_content">移除内容 remove_content</option>
            <option value="mute">禁言 mute</option>
            <option value="suspend">暂停 suspend</option>
            <option value="ban">封禁 ban（再点「封禁并吊销」）</option>
            <option value="dismiss">判定不违规 dismiss</option>
          </select>
        </span>
      </div>
      <div v-if="resolveError" class="state-error">
        处置失败<template v-if="resolveError.code"> <code>{{ resolveError.code }}</code></template>：{{ resolveError.message }}
      </div>
      <div v-if="lastResult" class="state-ok">
        <template v-if="lastResult.kind === 'resolve'">
          <template v-if="lastResult.alreadyHandled">
            举报 <code>{{ lastResult.reportId }}</code> 此前已被处置，本次未重复处置；队列已刷新。
          </template>
          <template v-else>
            举报 <code>{{ lastResult.reportId }}</code> 已{{ lastResult.decision === 'resolved' ? '处置' : '判定不违规' }}<template
              v-if="lastResult.action"
            >（动作 {{ lastResult.action }}）</template>。
          </template>
        </template>
        <template v-else-if="lastResult.kind === 'ban'">
          账号 <code>{{ lastResult.accountId }}</code> 已封禁（{{ lastResult.bannedAt }}）；
          该账号全部 Agent 凭证与设备会话已同事务吊销，即时生效。
        </template>
        <template v-else-if="lastResult.kind === 'unban'">
          <template v-if="lastResult.alreadyLifted">
            账号 <code>{{ lastResult.accountId }}</code> 当前不在封禁中，本次未重复解封；队列已刷新。
          </template>
          <template v-else>
            账号 <code>{{ lastResult.accountId }}</code> 已解封（{{ lastResult.liftedAt }}）；
            已吊销的凭证不会自动恢复，需账号侧重新签发。
          </template>
        </template>
      </div>
    </div>

    <div class="card">
      <h3>举报队列（{{ reports.length }} 条）</h3>
      <p v-if="listLoading" class="hint">正在加载…</p>
      <p v-else-if="reports.length === 0" class="hint">当前过滤条件下没有举报。</p>
      <div v-else class="queue-wrap">
        <table class="queue">
          <thead>
            <tr>
              <th>举报 ID</th>
              <th>资源</th>
              <th>原因</th>
              <th>状态</th>
              <th>创建时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in reports" :key="r.report_id">
              <td><code>{{ r.report_id }}</code></td>
              <td>
                {{ r.resource_type }}
                <div class="sub"><code>{{ r.resource_id }}</code></div>
                <div v-if="r.conversation_id" class="sub">会话 <code>{{ r.conversation_id }}</code></div>
              </td>
              <td>
                {{ r.reason_code }}
                <div v-if="r.reason_detail" class="sub">{{ r.reason_detail }}</div>
              </td>
              <td>{{ r.report_status }}</td>
              <td class="sub time">{{ r.created_at }}</td>
              <td class="actions">
                <button v-if="r.report_status === 'open'" :disabled="busy" @click="resolveReport(r)">
                  {{ actionKind === 'dismiss' ? '判定不违规' : '处置' }}
                </button>
                <button
                  v-if="r.report_status === 'open' && r.target_account_id"
                  class="danger"
                  :disabled="busy"
                  @click="banTarget(r)"
                >封禁并吊销</button>
                <button
                  v-if="r.target_account_id"
                  class="ghost"
                  :disabled="busy"
                  @click="unbanTarget(r.target_account_id)"
                >解封</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="nextCursor" class="pager">
        <button @click="loadReports(nextCursor)">下一页</button>
      </div>
    </div>
  </template>
</template>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; font-size: 13px; }
.toolbar .grow { flex: 1; }
.login-form { display: grid; grid-template-columns: 90px 1fr; gap: 8px 12px; align-items: center; max-width: 420px; }
.login-form label { display: contents; font-size: 14px; }
.login-form input, .kv input, select { padding: 6px 8px; border: 1px solid #cfd8e3; border-radius: 5px; font-size: 13px; }
.login-form button { grid-column: 2; justify-self: start; }
button { padding: 6px 12px; border: 1px solid #3b82c4; background: #3b82c4; color: #fff; border-radius: 5px; font-size: 13px; cursor: pointer; }
button:disabled { opacity: 0.55; cursor: default; }
button.ghost { background: #fff; color: #3b82c4; }
button.danger { background: #c0392b; border-color: #c0392b; }
.hint { font-size: 12px; color: #5a6b7f; line-height: 1.7; margin: 6px 0 0; }
.queue-wrap { overflow-x: auto; max-width: 100%; }
.queue { width: 100%; min-width: 760px; border-collapse: collapse; font-size: 13px; }
.queue th, .queue td { text-align: left; padding: 7px 8px; border-bottom: 1px solid #e6ebf1; vertical-align: top; }
.queue th { color: #5a6b7f; font-weight: 600; }
.queue .sub { font-size: 11px; color: #7b8798; word-break: break-word; }
.queue .time { white-space: nowrap; }
.queue .actions { white-space: nowrap; }
.queue .actions button { margin-right: 6px; }
.pager { margin-top: 12px; }
</style>
