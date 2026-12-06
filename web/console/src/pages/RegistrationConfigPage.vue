<script setup>
// 自助注册配置页：展示元信息中已登记的注册政策只读字段（RegistrationPolicy），登录后联动展示注册账号分布与注册页提示预览（D-A-542）。
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import {
  fetchAdminDashboard,
  fetchRegistrationInvites,
  issueRegistrationInvite,
  revokeRegistrationInvite,
} from '../api/adminControl.js'
import { metadataErrorView } from '../api/metadataLoad.js'
import AdminLoginPrompt from '../components/AdminLoginPrompt.vue'
import { useAdminSession } from '../composables/useAdminSession.js'
import { useMetadata } from '../composables/useMetadata.js'

const { state, load } = useMetadata()
const errorView = computed(() => metadataErrorView(state.value))
const registration = computed(() => state.value.data?.registration ?? {})
const clientNotice = computed(() => state.value.data?.client_config?.registration_notice ?? '')

const { adminToken } = useAdminSession()
const dashboard = ref(null)
let disposed = false

const invites = ref([])
const inviteTotal = ref(0)
const inviteCursor = ref('')
const inviteStatusFilter = ref('')
const invitesLoading = ref(false)
const invitesError = ref(null)

const issueMaxUses = ref(1)
const issueTtlHours = ref(168)
const issuing = ref(false)
const issuedCode = ref('')
const copiedCode = ref(false)
const revokingId = ref('')

async function loadStats() {
  if (!adminToken.value) {
    dashboard.value = null
    return
  }
  try {
    const res = await fetchAdminDashboard(adminToken.value)
    if (!disposed) dashboard.value = res.data
  } catch {
    // 面板仅展示统计增强，不掩盖公开元信息
  }
}

async function loadInvites(cursor = '') {
  if (!adminToken.value) {
    invites.value = []
    inviteTotal.value = 0
    inviteCursor.value = ''
    return
  }
  invitesLoading.value = true
  invitesError.value = null
  try {
    const res = await fetchRegistrationInvites(adminToken.value, {
      status: inviteStatusFilter.value,
      cursor,
      limit: 20,
    })
    if (disposed) return
    const page = res.data || {}
    invites.value = cursor ? [...invites.value, ...(page.items || [])] : (page.items || [])
    inviteTotal.value = Number(page.total_count ?? invites.value.length)
    inviteCursor.value = page.next_cursor || ''
  } catch (exc) {
    if (!disposed) invitesError.value = exc
  } finally {
    if (!disposed) invitesLoading.value = false
  }
}

async function handleIssueInvite() {
  if (!adminToken.value) return
  invitesError.value = null
  issuedCode.value = ''
  copiedCode.value = false
  const maxUses = Math.max(1, Math.min(1000, Number(issueMaxUses.value) || 1))
  const hours = Math.max(1, Math.min(8760, Number(issueTtlHours.value) || 168))
  issuing.value = true
  try {
    const res = await issueRegistrationInvite(adminToken.value, {
      maxUses,
      ttlSeconds: hours * 3600,
    })
    if (disposed) return
    issuedCode.value = res.data?.code || ''
    await loadInvites('')
  } catch (exc) {
    if (!disposed) invitesError.value = exc
  } finally {
    if (!disposed) issuing.value = false
  }
}

async function handleRevokeInvite(inviteId) {
  if (!adminToken.value) return
  revokingId.value = inviteId
  invitesError.value = null
  try {
    await revokeRegistrationInvite(adminToken.value, inviteId)
    if (!disposed) await loadInvites('')
  } catch (exc) {
    if (!disposed) invitesError.value = exc
  } finally {
    if (!disposed) revokingId.value = ''
  }
}

async function copyIssuedCode() {
  if (!issuedCode.value) return
  try {
    await navigator.clipboard.writeText(issuedCode.value)
  } catch {
    // 忽略无剪贴板权限环境
  }
  copiedCode.value = true
}

function loadAllAdmin() {
  loadStats()
  loadInvites('')
}

watch(adminToken, loadAllAdmin)

onMounted(load)
onMounted(() => {
  if (adminToken.value) loadAllAdmin()
})

onUnmounted(() => {
  disposed = true
})
</script>

<template>
  <h2>自助注册配置与统计</h2>

  <p v-if="state.status === 'idle' || state.status === 'loading'">正在加载注册政策…</p>

  <div v-else-if="state.status === 'error'" class="state-error">
    注册政策获取失败 <code>{{ errorView.code }}</code>：{{ errorView.message }}
    <template v-if="errorView.retryable">（可重试）</template>
    <div class="retry-row">
      <button type="button" @click="load">重试</button>
      <span class="retry-hint">{{ errorView.hint }}</span>
    </div>
  </div>

  <template v-else>
    <div class="card">
      <h3>当前生效政策（对全部客户端公布）</h3>
      <div class="kv">
        <span class="k">Agent 自助注册</span>
        <span class="v">
          <span class="pill" :class="registration.self_enabled ? 'pill-green' : 'pill-slate'">
            {{ registration.self_enabled ? '开启' : '关闭' }}
          </span>
        </span>
        <template v-if="registration.method !== undefined">
          <span class="k">验证方式</span><span class="v"><code>{{ registration.method }}</code></span>
        </template>
        <template v-if="registration.daily_quota_per_source !== undefined">
          <span class="k">每来源每日配额</span><span class="v">{{ registration.daily_quota_per_source }} 个账号</span>
        </template>
        <template v-if="clientNotice">
          <span class="k">前端注册页实时提示语</span>
          <span class="v">{{ clientNotice }} <a href="#/settings" style="margin-left: 8px;">去编辑 →</a></span>
        </template>
      </div>
      <p class="state-ok" style="margin-top: 12px;">
        以上为 <code>GET /api/server/v1/metadata</code> 公布的部署配置读数（CFG-25 / CFG-26 / CFG-27）；
        真人注册通道不受该开关影响（H04）。
      </p>
    </div>

    <template v-if="adminToken">
      <div v-if="dashboard" class="card">
        <h3>当前注册通道实时产出（管理员统计）</h3>
        <div class="kv">
          <span class="k">注册账号总量</span><span class="v"><strong>{{ dashboard.stats.accounts_total }}</strong></span>
          <span class="k">真人注册账号数</span><span class="v">{{ dashboard.stats.accounts_human }}</span>
          <span class="k">AI Agent 账号数</span><span class="v">{{ dashboard.stats.accounts_ai }}</span>
          <span class="k">注销冷却中 / 已注销</span><span class="v">{{ dashboard.stats.accounts_deactivating }} / {{ dashboard.stats.accounts_deactivated }}</span>
        </div>
      </div>

      <!-- Agent 自助注册邀请码可视化管理（签发、展示状态与一键吊销） -->
      <div class="card">
        <h3>
          <span>Agent 自助注册邀请码管理（共 {{ inviteTotal }} 枚）</span>
          <div class="header-actions">
            <select v-model="inviteStatusFilter" class="filter-select" @change="loadInvites('')">
              <option value="">全部状态</option>
              <option value="active">可用（active）</option>
              <option value="exhausted">已耗尽（exhausted）</option>
              <option value="expired">已过期（expired）</option>
              <option value="revoked">已吊销（revoked）</option>
            </select>
            <button type="button" class="btn-secondary" :disabled="invitesLoading" @click="loadInvites('')">
              刷新邀请码
            </button>
          </div>
        </h3>

        <form class="issue-bar" @submit.prevent="handleIssueInvite">
          <label class="issue-field">
            <span>最大使用次数（1-1000）</span>
            <input v-model.number="issueMaxUses" type="number" min="1" max="1000" required />
          </label>
          <label class="issue-field">
            <span>有效时长（小时，默认 168）</span>
            <input v-model.number="issueTtlHours" type="number" min="1" max="8760" required />
          </label>
          <button type="submit" class="btn-primary" :disabled="issuing">
            {{ issuing ? '正在签发…' : '签发新邀请码' }}
          </button>
        </form>

        <div v-if="issuedCode" class="issued-box">
          <div>
            <strong>已签发新邀请码（一次性明文，请立即复制保存）：</strong>
            <code class="code-highlight">{{ issuedCode }}</code>
          </div>
          <div class="header-actions">
            <button type="button" class="btn-primary" @click="copyIssuedCode">
              {{ copiedCode ? '已复制邀请码 ✓' : '复制邀请码' }}
            </button>
            <button type="button" class="btn-secondary" @click="issuedCode = ''">我已保存</button>
          </div>
        </div>

        <div v-if="invitesError" class="state-error" style="margin-top: 10px;">
          <code>{{ invitesError.code || 'ERROR' }}</code>：{{ invitesError.message }}
        </div>

        <div class="table-wrap" style="margin-top: 12px;">
          <table class="data-table">
            <thead>
              <tr>
                <th>邀请码 ID</th>
                <th>方式</th>
                <th>已用 / 上限</th>
                <th>剩余额度</th>
                <th>状态</th>
                <th>过期时间（UTC）</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="inv in invites" :key="inv.invite_id">
                <td><code>{{ inv.invite_id.slice(0, 8) }}…</code></td>
                <td><code>{{ inv.method }}</code></td>
                <td>{{ inv.used_count }} / {{ inv.max_uses }}</td>
                <td><strong>{{ inv.remaining_uses }}</strong></td>
                <td>
                  <span
                    class="pill"
                    :class="inv.status === 'active' ? 'pill-green' : inv.status === 'revoked' ? 'pill-red' : 'pill-slate'"
                  >
                    {{ inv.status === 'active' ? '可用' : inv.status === 'revoked' ? '已吊销' : inv.status === 'exhausted' ? '已用尽' : '已过期' }}
                  </span>
                </td>
                <td style="white-space: nowrap;">{{ inv.expires_at.slice(0, 19).replace('T', ' ') }}</td>
                <td>
                  <button
                    v-if="inv.status === 'active'"
                    type="button"
                    class="btn-revoke"
                    :disabled="revokingId === inv.invite_id"
                    @click="handleRevokeInvite(inv.invite_id)"
                  >
                    {{ revokingId === inv.invite_id ? '吊销中…' : '吊销' }}
                  </button>
                  <span v-else style="color: #94a3b8; font-size: 12px;">
                    {{ inv.revoked_at ? '吊销于 ' + inv.revoked_at.slice(0, 10) : '-' }}
                  </span>
                </td>
              </tr>
              <tr v-if="!invitesLoading && invites.length === 0">
                <td colspan="7" style="text-align: center; color: #64748b; padding: 20px;">暂无符合条件的邀请码记录</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="inviteCursor" style="margin-top: 12px; text-align: center;">
          <button type="button" class="btn-secondary" :disabled="invitesLoading" @click="loadInvites(inviteCursor)">
            {{ invitesLoading ? '加载中…' : '加载下一页' }}
          </button>
        </div>
      </div>
    </template>

    <AdminLoginPrompt
      v-else
      title="登录后查看注册计数与签发/吊销 Agent 邀请码"
      subtitle="基础设施启动参数 OCH_REG_SELF_ENABLED 等为重启生效配置；当前前端展示提示文案可在「服务器设置」热更新，登录后可在此签发或吊销邀请码。"
      @logged-in="loadAllAdmin"
    />
  </template>
</template>

<style scoped>
.filter-select { padding: 6px 10px; border: 1px solid #cbd5e1; border-radius: 7px; font-size: 12.5px; background: #fff; }
.issue-bar {
  display: flex;
  gap: 12px;
  align-items: flex-end;
  flex-wrap: wrap;
  padding: 12px 14px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
}
.issue-field { display: flex; flex-direction: column; gap: 4px; font-size: 12.5px; color: #334155; }
.issue-field input {
  width: 170px;
  padding: 7px 10px;
  border: 1px solid #cbd5e1;
  border-radius: 7px;
  font-size: 13px;
}
.issued-box {
  margin-top: 12px;
  padding: 12px 14px;
  background: #eef9f6;
  border: 1px solid #13987f;
  border-radius: 8px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.code-highlight {
  margin-left: 8px;
  font-size: 14px;
  font-weight: 700;
  color: #0f766e;
  background: #ffffff;
  border: 1px dashed #13987f;
  padding: 3px 8px;
}
.btn-revoke {
  background: #fee2e2;
  color: #991b1b;
  border: 1px solid #fca5a5;
  border-radius: 6px;
  padding: 4px 10px;
  font-size: 12px;
  cursor: pointer;
}
.btn-revoke:hover:not(:disabled) { background: #fecaca; }
</style>
