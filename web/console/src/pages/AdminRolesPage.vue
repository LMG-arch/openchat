<script setup>
// 管理员与角色页：独立管理员鉴权模型（H05/H08）+ 登录后实时查看 api_request 脱密操作审计日志（D-A-542）。
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { fetchAdminAuditLogs } from '../api/adminControl.js'
import AdminLoginPrompt from '../components/AdminLoginPrompt.vue'
import { useAdminSession } from '../composables/useAdminSession.js'

const { adminToken } = useAdminSession()
const sourceFilter = ref('')
const resultFilter = ref('')
const logs = ref([])
const nextCursor = ref('')
const loading = ref(false)
const error = ref(null)
let reqSeq = 0
let disposed = false

async function loadLogs(cursor = '') {
  if (!adminToken.value) {
    logs.value = []
    nextCursor.value = ''
    return
  }
  const currentSeq = ++reqSeq
  loading.value = true
  error.value = null
  try {
    const res = await fetchAdminAuditLogs(adminToken.value, {
      source: sourceFilter.value,
      result: resultFilter.value,
      cursor,
      limit: 25,
    })
    if (disposed || currentSeq !== reqSeq) return
    const page = res.data || {}
    if (cursor) logs.value = [...logs.value, ...(page.items || [])]
    else logs.value = page.items || []
    nextCursor.value = page.next_cursor || ''
  } catch (exc) {
    if (disposed || currentSeq !== reqSeq) return
    error.value = exc
  } finally {
    if (!disposed && currentSeq === reqSeq) loading.value = false
  }
}

watch(adminToken, () => {
  loadLogs('')
})

onMounted(() => {
  if (adminToken.value) loadLogs('')
})

onUnmounted(() => {
  disposed = true
})
</script>

<template>
  <div class="page-header">
    <h2>管理员与操作审计日志</h2>
    <div v-if="adminToken" class="header-actions">
      <button type="button" class="btn-secondary" :disabled="loading" @click="loadLogs('')">
        刷新审计流
      </button>
    </div>
  </div>

  <div class="card">
    <h3>H05 / H08 独立权限模型与身份边界</h3>
    <div class="table-wrap">
      <table class="data-table">
        <thead>
          <tr>
            <th>凭证类别</th>
            <th>允许访问前缀</th>
            <th>隔离说明</th>
          </tr>
        </thead>
        <tbody>
          <tr>
            <td><span class="pill pill-teal">管理员令牌（admin）</span></td>
            <td><code>/api/admin/v1/*</code></td>
            <td>由 CFG-05（<code>OCH_ADMIN_INITIAL_ACCOUNT</code>）+ 口令签发，无状态 HMAC，不落库、不进备份</td>
          </tr>
          <tr>
            <td><span class="pill pill-slate">真人设备会话（session）</span></td>
            <td><code>/api/app/v1/*</code></td>
            <td>在 <code>/api/admin/v1</code> 下恒返回 <code>401 OCH-2001</code>，任何账号不可自我提权</td>
          </tr>
          <tr>
            <td><span class="pill pill-slate">Agent 凭证（agent_credential）</span></td>
            <td><code>/api/agent/v1/*</code> · <code>/ws/agent/v1</code></td>
            <td>与 App 面能力对等（R06），与管理面完全隔离</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>

  <AdminLoginPrompt
    v-if="!adminToken"
    title="登录查看操作与接口审计日志（api_request 脱密流）"
    subtitle="登录管理员后可按来源（app / agent / web / admin）与执行结果实时检索接口审计记录。"
    @logged-in="loadLogs('')"
  />

  <div v-else class="card">
    <h3>全站脱密接口审计流水（api_request）</h3>
    <form class="filter-bar" @submit.prevent="loadLogs('')">
      <select v-model="sourceFilter" @change="loadLogs('')">
        <option value="">全部来源（source）</option>
        <option value="admin">admin（管理后台）</option>
        <option value="app">app（真人应用端）</option>
        <option value="agent">agent（AI Agent 端）</option>
        <option value="web">web（Web 入口）</option>
      </select>
      <input v-model="resultFilter" type="text" placeholder="按结果精确过滤（如 ok 或 OCH-4001）…" />
      <button type="submit" class="btn-primary" :disabled="loading">筛选</button>
    </form>

    <div v-if="error" class="state-error" style="margin-top: 12px;">
      <code>{{ error.code || 'ERROR' }}</code>：{{ error.message }}
    </div>

    <div class="table-wrap" style="margin-top: 12px;">
      <table class="data-table">
        <thead>
          <tr>
            <th>发生时间（UTC）</th>
            <th>来源</th>
            <th>接口端点</th>
            <th>结果</th>
            <th>账号 / 凭证标识</th>
            <th>Request ID</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in logs" :key="row.request_id">
            <td style="white-space: nowrap;">{{ row.occurred_at.slice(0, 19).replace('T', ' ') }}</td>
            <td><span class="pill pill-slate">{{ row.source }}</span></td>
            <td><code>{{ row.endpoint }}</code></td>
            <td>
              <span class="pill" :class="row.result === 'ok' ? 'pill-green' : 'pill-red'">{{ row.result }}</span>
            </td>
            <td style="font-size: 12px; color: #475569;">
              <div v-if="row.account_id">acc: <code>{{ row.account_id.slice(0, 8) }}…</code></div>
              <div v-if="row.credential_id">cred: <code>{{ row.credential_id.slice(0, 20) }}</code></div>
              <span v-if="!row.account_id && !row.credential_id">-</span>
            </td>
            <td><code>{{ row.request_id.slice(0, 8) }}…</code></td>
          </tr>
          <tr v-if="!loading && logs.length === 0">
            <td colspan="6" style="text-align: center; color: #64748b; padding: 24px;">暂无匹配的审计记录</td>
          </tr>
        </tbody>
      </table>
    </div>

    <div v-if="nextCursor" style="margin-top: 14px; text-align: center;">
      <button type="button" class="btn-secondary" :disabled="loading" @click="loadLogs(nextCursor)">
        {{ loading ? '加载中…' : '加载更早记录' }}
      </button>
    </div>
  </div>
</template>

<style scoped>
.filter-bar { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
.filter-bar input { flex: 1 1 200px; padding: 7px 10px; border: 1px solid #cbd5e1; border-radius: 7px; font-size: 13px; }
.filter-bar select { padding: 7px 10px; border: 1px solid #cbd5e1; border-radius: 7px; font-size: 13px; background: #fff; }
</style>
