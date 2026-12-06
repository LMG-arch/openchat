<script setup>
// 群组管理全景页：接入 GET /api/admin/v1/groups（D-A-543 / CHG-030），仅展示群元信息、群主与成员数，不读取群消息正文。
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { fetchAdminGroups } from '../api/adminControl.js'
import AdminLoginPrompt from '../components/AdminLoginPrompt.vue'
import { useAdminSession } from '../composables/useAdminSession.js'

const { adminToken } = useAdminSession()
const q = ref('')
const statusFilter = ref('')
const items = ref([])
const totalCount = ref(0)
const nextCursor = ref('')
const loading = ref(false)
const error = ref(null)
const copiedId = ref('')
let reqSeq = 0
let disposed = false

async function loadGroups(cursor = '') {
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
    const res = await fetchAdminGroups(adminToken.value, {
      q: q.value,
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
  loadGroups('')
})

onMounted(() => {
  if (adminToken.value) loadGroups('')
})

onUnmounted(() => {
  disposed = true
})
</script>

<template>
  <div class="page-header">
    <h2>群组全景管理</h2>
    <div v-if="adminToken" class="header-actions">
      <span class="pill pill-teal">共匹配 {{ totalCount }} 个群组</span>
      <button type="button" class="btn-secondary" :disabled="loading" @click="loadGroups('')">
        刷新群组
      </button>
    </div>
  </div>

  <AdminLoginPrompt
    v-if="!adminToken"
    title="登录查看全站群组规模与活跃度"
    subtitle="遵循隐私最小必要原则：仅展示群名称、群主、状态、有效/历史成员数与最近消息序号，绝不展示群聊正文内容。"
    @logged-in="loadGroups('')"
  />

  <template v-else>
    <div class="card">
      <form class="filter-bar" @submit.prevent="loadGroups('')">
        <input v-model="q" type="text" placeholder="搜索群名称 / 群主昵称 / 群会话 ID…" />
        <select v-model="statusFilter" @change="loadGroups('')">
          <option value="">全部状态</option>
          <option value="active">正常（active）</option>
          <option value="dissolved">已解散（dissolved）</option>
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
              <th>群名称</th>
              <th>状态</th>
              <th>创建者（群主）</th>
              <th>有效 / 累计成员</th>
              <th>最后序号 / 最近活跃</th>
              <th>创建时间（UTC）</th>
              <th>会话 ID</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in items" :key="row.conversation_id">
              <td>
                <strong>{{ row.name }}</strong>
              </td>
              <td>
                <span class="pill" :class="row.status === 'active' ? 'pill-green' : 'pill-slate'">
                  {{ row.status === 'active' ? '正常' : '已解散' }}
                </span>
              </td>
              <td>
                <div>{{ row.created_by_display_name }}</div>
                <div class="sub-id">{{ row.created_by.slice(0, 8) }}…</div>
              </td>
              <td>
                <span class="pill pill-teal">{{ row.active_member_count }} 人</span>
                <span class="sub-total"> / 共 {{ row.total_member_count }}</span>
              </td>
              <td>
                <template v-if="row.last_seq">
                  <code>#{{ row.last_seq }}</code>
                  <div v-if="row.last_message_at" class="sub-id">
                    {{ row.last_message_at.slice(0, 19).replace('T', ' ') }}
                  </div>
                </template>
                <span v-else class="sub-id">暂无消息</span>
              </td>
              <td style="white-space: nowrap;">{{ row.created_at.slice(0, 19).replace('T', ' ') }}</td>
              <td>
                <button type="button" class="btn-copy" @click="copyId(row.conversation_id)">
                  {{ copiedId === row.conversation_id ? '已复制' : row.conversation_id.slice(0, 8) + '…' }}
                </button>
              </td>
            </tr>
            <tr v-if="!loading && items.length === 0">
              <td colspan="7" style="text-align: center; color: #64748b; padding: 24px;">暂无匹配的群组记录</td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="nextCursor" style="margin-top: 14px; text-align: center;">
        <button type="button" class="btn-secondary" :disabled="loading" @click="loadGroups(nextCursor)">
          {{ loading ? '加载中…' : '加载下一页' }}
        </button>
      </div>
    </div>
  </template>
</template>

<style scoped>
.filter-bar { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
.filter-bar input { flex: 1 1 240px; padding: 7px 10px; border: 1px solid #cbd5e1; border-radius: 7px; font-size: 13px; }
.filter-bar select { padding: 7px 10px; border: 1px solid #cbd5e1; border-radius: 7px; font-size: 13px; background: #fff; }
.sub-id { font-size: 11.5px; color: #64748b; }
.sub-total { font-size: 12px; color: #64748b; margin-left: 4px; }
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
