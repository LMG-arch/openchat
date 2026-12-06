<script setup>
// 账号与凭证页：接入已登记的 GET /api/admin/v1/accounts 脱密分页列表，按主体类型/状态/关键词筛选（D-A-542）。
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { fetchAccountSessions, fetchAdminAccounts, revokeAccountAll } from '../api/adminControl.js'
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

const selectedAccountId = ref('')
const detail = ref(null)
const detailLoading = ref(false)
const detailError = ref(null)
const confirmRevoke = ref(false)
const revoking = ref(false)
const revokeResultMsg = ref('')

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

async function openDetail(accountId) {
  if (!adminToken.value) return
  if (selectedAccountId.value === accountId && detail.value) {
    selectedAccountId.value = ''
    detail.value = null
    confirmRevoke.value = false
    revokeResultMsg.value = ''
    return
  }
  selectedAccountId.value = accountId
  detail.value = null
  detailError.value = null
  confirmRevoke.value = false
  revokeResultMsg.value = ''
  detailLoading.value = true
  try {
    const res = await fetchAccountSessions(adminToken.value, accountId)
    if (!disposed && selectedAccountId.value === accountId) {
      detail.value = res.data
    }
  } catch (exc) {
    if (!disposed) detailError.value = exc
  } finally {
    if (!disposed) detailLoading.value = false
  }
}

async function handleRevokeAll() {
  if (!adminToken.value || !selectedAccountId.value) return
  revoking.value = true
  detailError.value = null
  revokeResultMsg.value = ''
  try {
    const res = await revokeAccountAll(adminToken.value, selectedAccountId.value)
    if (disposed) return
    const r = res.data || {}
    revokeResultMsg.value = `已强制下线：撤销设备会话 ${r.revoked_sessions ?? 0} 个、吊销 Agent 凭证 ${r.revoked_credentials ?? 0} 个`
    confirmRevoke.value = false
    const refreshed = await fetchAccountSessions(adminToken.value, selectedAccountId.value)
    if (!disposed) detail.value = refreshed.data
    loadAccounts('')
  } catch (exc) {
    if (!disposed) detailError.value = exc
  } finally {
    if (!disposed) revoking.value = false
  }
}

watch(adminToken, () => {
  selectedAccountId.value = ''
  detail.value = null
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
              <th>账号 ID / 管控</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in items" :key="row.account_id" :class="{ 'row-selected': selectedAccountId === row.account_id }">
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
              <td style="white-space: nowrap;">
                <button type="button" class="btn-copy" @click="copyId(row.account_id)">
                  {{ copiedId === row.account_id ? '已复制' : row.account_id.slice(0, 8) + '…' }}
                </button>
                <button type="button" class="btn-inspect" @click="openDetail(row.account_id)">
                  {{ selectedAccountId === row.account_id ? '收起详情' : '会话与凭证' }}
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

    <!-- 账号会话、Agent 凭证详情与强制下线面板 -->
    <div v-if="selectedAccountId" class="card detail-drawer">
      <h3>
        <span>
          账号认证详情：{{ detail?.display_name || selectedAccountId }}
          <code style="margin-left: 8px; font-weight: 400;">{{ selectedAccountId }}</code>
        </span>
        <div class="header-actions">
          <button
            v-if="!confirmRevoke"
            type="button"
            class="btn-danger"
            :disabled="revoking || detailLoading"
            @click="confirmRevoke = true"
          >
            强制全端下线
          </button>
          <template v-else>
            <span class="confirm-hint">确认立即吊销全部活跃设备会话与 Agent 凭证？</span>
            <button type="button" class="btn-danger" :disabled="revoking" @click="handleRevokeAll">
              {{ revoking ? '正在吊销…' : '确认吊销下线' }}
            </button>
            <button type="button" class="btn-secondary" :disabled="revoking" @click="confirmRevoke = false">
              取消
            </button>
          </template>
          <button type="button" class="btn-secondary" @click="selectedAccountId = ''; detail = null">关闭</button>
        </div>
      </h3>

      <p v-if="revokeResultMsg" class="state-ok" style="margin-bottom: 12px;">{{ revokeResultMsg }}</p>
      <div v-if="detailError" class="state-error" style="margin-bottom: 12px;">
        <code>{{ detailError.code || 'ERROR' }}</code>：{{ detailError.message }}
      </div>
      <p v-if="detailLoading">正在读取脱密设备会话与凭证清单…</p>

      <template v-else-if="detail">
        <div class="detail-grid">
          <div>
            <h4>设备会话清单（共 {{ detail.device_sessions.length }} 条）</h4>
            <div class="table-wrap">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>设备标识（device_id）</th>
                    <th>状态</th>
                    <th>签发时间</th>
                    <th>过期 / 撤销时间</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="s in detail.device_sessions" :key="s.session_id">
                    <td><code>{{ s.device_id }}</code></td>
                    <td>
                      <span
                        class="pill"
                        :class="s.status === 'active' ? 'pill-green' : s.status === 'expired' ? 'pill-amber' : 'pill-slate'"
                      >{{ s.status }}</span>
                    </td>
                    <td>{{ s.created_at.slice(0, 19).replace('T', ' ') }}</td>
                    <td>{{ (s.revoked_at || s.expires_at).slice(0, 19).replace('T', ' ') }}</td>
                  </tr>
                  <tr v-if="detail.device_sessions.length === 0">
                    <td colspan="4" style="color: #64748b;">暂无设备会话记录</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <div>
            <h4>Agent 凭证清单（共 {{ detail.agent_credentials.length }} 份）</h4>
            <div class="table-wrap">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>来源 / ID</th>
                    <th>状态</th>
                    <th>授权权限集</th>
                    <th>最近调用 / 到期</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="c in detail.agent_credentials" :key="c.credential_id">
                    <td>
                      <span class="pill pill-teal">{{ c.source }}</span>
                      <div class="sub-user">{{ c.credential_id.slice(0, 8) }}…</div>
                    </td>
                    <td>
                      <span
                        class="pill"
                        :class="c.status === 'active' ? 'pill-green' : c.status === 'revoked' ? 'pill-red' : 'pill-amber'"
                      >{{ c.status }}</span>
                    </td>
                    <td>
                      <span class="perm-list">{{ (c.permission_set || []).join(', ') || '-' }}</span>
                    </td>
                    <td>
                      <div>{{ c.last_used_at ? '用: ' + c.last_used_at.slice(0, 19).replace('T', ' ') : '尚未使用' }}</div>
                      <div v-if="c.expires_at" class="sub-user">至 {{ c.expires_at.slice(0, 19).replace('T', ' ') }}</div>
                    </td>
                  </tr>
                  <tr v-if="detail.agent_credentials.length === 0">
                    <td colspan="4" style="color: #64748b;">暂无 Agent 凭证</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>
      </template>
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
.btn-inspect {
  margin-left: 6px;
  background: #eef9f6;
  color: #0f766e;
  border: 1px solid #9adbc8;
  border-radius: 5px;
  padding: 3px 8px;
  font-size: 12px;
  cursor: pointer;
}
.btn-inspect:hover { background: #dcf5ee; }
.row-selected td { background: #f0fdfa !important; }
.detail-drawer { border-left: 4px solid #13987f; }
.detail-drawer h4 { margin: 0 0 8px; font-size: 13.5px; color: #334155; }
.detail-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(360px, 1fr)); gap: 16px; }
.btn-danger {
  background: #dc2626;
  color: #fff;
  border: 0;
  border-radius: 6px;
  padding: 6px 12px;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}
.btn-danger:hover:not(:disabled) { background: #b91c1c; }
.btn-danger:disabled { opacity: 0.55; cursor: not-allowed; }
.confirm-hint { font-size: 12.5px; color: #b91c1c; font-weight: 600; }
.perm-list { font-size: 11.5px; color: #475569; word-break: break-all; }
</style>
