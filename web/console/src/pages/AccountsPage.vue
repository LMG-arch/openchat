<script setup>
// 账号与凭证页：接入已登记的 GET /api/admin/v1/accounts 脱密分页列表，按主体类型/状态/关键词筛选（D-A-542）。
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { fetchAdminAccounts } from '../api/adminControl.js'
import AdminLoginPrompt from '../components/AdminLoginPrompt.vue'
import { useAdminSession } from '../composables/useAdminSession.js'

const { adminToken } = useAdminSession()
const q = ref('')
const actorType = ref('')
const statusFilter = ref('')
const items = ref([])
const totalCount = ref(0)
const nextCursor = ref('')
const loading = ref(false)
const error = ref(null)
const copiedId = ref('')
let reqSeq = 0
let disposed = false

async function loadAccounts(cursor = '') {
  if (!adminToken.value) {
    items.value = []
    totalCount.value = 0
    nextCursor.value = ''
    return
  }
  const currentSeq = ++reqSeq
  loading.value = true
  error.value = null
  try {
    const res = await fetchAdminAccounts(adminToken.value, {
      q: q.value,
      actorType: actorType.value,
      status: statusFilter.value,
      cursor,
      limit: 20,
    })
    if (disposed || currentSeq !== reqSeq) return
    const page = res.data || {}
    if (cursor) {
      items.value = [...items.value, ...(page.items || [])]
    } else {
      items.value = page.items || []
    }
    totalCount.value = Number(page.total_count ?? items.value.length)
    nextCursor.value = page.next_cursor || ''
  } catch (exc) {
    if (disposed || currentSeq !== reqSeq) return
    error.value = exc
  } finally {
    if (!disposed && currentSeq === reqSeq) loading.value = false
  }
}

async function copyId(id) {
  try {
    await navigator.clipboard.writeText(id)
    copiedId.value = id
    setTimeout(() => {
      if (copiedId.value === id) copiedId.value = ''
    }, 1500)
  } catch {
    copiedId.value = id
  }
}

watch(adminToken, () => {
  loadAccounts('')
})

onMounted(() => {
  if (adminToken.value) loadAccounts('')
})

onUnmounted(() => {
  disposed = true
})
</script>

<template>
  <div class="page-header">
    <h2>账号与凭证总览</h2>
    <div v-if="adminToken" class="header-actions">
      <span class="pill pill-teal">共匹配 {{ totalCount }} 个账号</span>
      <button type="button" class="btn-secondary" :disabled="loading" @click="loadAccounts('')">
        刷新列表
      </button>
    </div>
  </div>

  <AdminLoginPrompt
    v-if="!adminToken"
    title="登录查看全站账号与活跃凭证分布"
    subtitle="遵循 H08 与最小必要脱密原则：列表仅展示账号标识、在线状态、活跃会话与 Agent 凭证数，绝不暴露口令或令牌明文。"
    @logged-in="loadAccounts('')"
  />

  <template v-else>
    <div class="card">
      <form class="filter-bar" @submit.prevent="loadAccounts('')">
        <input v-model="q" type="text" placeholder="搜索显示名 / @用户名 / account_id…" />
        <select v-model="actorType" @change="loadAccounts('')">
          <option value="">全部主体类型</option>
          <option value="human">真人账号（human）</option>
          <option value="ai">AI Agent（ai）</option>
        </select>
        <select v-model="statusFilter" @change="loadAccounts('')">
          <option value="">全部状态</option>
          <option value="active">正常（active）</option>
          <option value="deactivating">注销冷却中（deactivating）</option>
          <option value="deactivated">已注销（deactivated）</option>
        </select>
        <button type="submit" class="btn-primary" :disabled="loading">筛选</button>
      </form>

      <div v-if="error" class="state-error" style="margin-top: 12px;">
        <code>{{ error.code || 'ERROR' }}</code>：{{ error.message }}
      </div>

      <div class="table-wrap" style="margin-top: 12px;">
        <table class="data-table">
          <thead>
            <tr>
              <th>显示名 / 用户名</th>
              <th>类型</th>
              <th>生命周期</th>
              <th>在线状态</th>
              <th>封禁状态</th>
              <th>活跃会话 / Agent 凭证</th>
              <th>创建时间（UTC）</th>
              <th>账号 ID</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in items" :key="row.account_id">
              <td>
                <strong>{{ row.display_name }}</strong>
                <div v-if="row.username" class="sub-user">@{{ row.username }}</div>
              </td>
              <td>
                <span class="pill" :class="row.actor_type === 'ai' ? 'pill-teal' : 'pill-slate'">
                  {{ row.actor_type === 'ai' ? 'AI' : '真人' }}
                </span>
              </td>
              <td>
                <span
                  class="pill"
                  :class="row.status === 'active' ? 'pill-green' : row.status === 'deactivating' ? 'pill-amber' : 'pill-slate'"
                >
                  {{ row.status }}
                </span>
              </td>
              <td>
                <span class="presence-tag">
                  <i class="p-dot" :class="row.presence_state"></i>{{ row.presence_state }}
                </span>
              </td>
              <td>
                <span v-if="row.banned" class="pill pill-red">已封禁</span>
                <span v-else class="pill pill-green">正常</span>
              </td>
              <td>会话 {{ row.active_session_count }} · 凭证 {{ row.active_credential_count }}</td>
              <td style="white-space: nowrap;">{{ row.created_at.slice(0, 19).replace('T', ' ') }}</td>
              <td>
                <button type="button" class="btn-copy" @click="copyId(row.account_id)">
                  {{ copiedId === row.account_id ? '已复制' : row.account_id.slice(0, 8) + '…' }}
                </button>
              </td>
            </tr>
            <tr v-if="!loading && items.length === 0">
              <td colspan="8" style="text-align: center; color: #64748b; padding: 24px;">暂无匹配的账号记录</td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="nextCursor" style="margin-top: 14px; text-align: center;">
        <button type="button" class="btn-secondary" :disabled="loading" @click="loadAccounts(nextCursor)">
          {{ loading ? '加载中…' : '加载下一页' }}
        </button>
      </div>
    </div>
  </template>
</template>

<style scoped>
.filter-bar { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
.filter-bar input { flex: 1 1 220px; padding: 7px 10px; border: 1px solid #cbd5e1; border-radius: 7px; font-size: 13px; }
.filter-bar select { padding: 7px 10px; border: 1px solid #cbd5e1; border-radius: 7px; font-size: 13px; background: #fff; }
.sub-user { font-size: 12px; color: #64748b; }
.presence-tag { display: inline-flex; align-items: center; gap: 5px; }
.p-dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; background: #94a3b8; }
.p-dot.online { background: #22c55e; }
.p-dot.invisible { background: #f59e0b; }
.btn-copy {
  background: #f1f5f9;
  border: 1px solid #cbd5e1;
  border-radius: 5px;
  padding: 3px 8px;
  font-size: 12px;
  font-family: monospace;
  cursor: pointer;
}
.btn-copy:hover { background: #e2e8f0; }
</style>
