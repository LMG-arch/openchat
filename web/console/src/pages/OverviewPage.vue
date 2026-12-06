<script setup>
// 总览页：公开元信息 + 管理员登录后的详尽服务器运行态势、磁盘占用、全站业务 KPI 与前端下发状态总览（D-A-542）。
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { fetchAdminDashboard } from '../api/adminControl.js'
import { metadataErrorView } from '../api/metadataLoad.js'
import AdminLoginPrompt from '../components/AdminLoginPrompt.vue'
import { useAdminSession } from '../composables/useAdminSession.js'
import { useMetadata } from '../composables/useMetadata.js'

const { state, load } = useMetadata()
const errorView = computed(() => metadataErrorView(state.value))
const metadata = computed(() => state.value.data)

const { adminToken } = useAdminSession()
const dashboard = ref(null)
const dashLoading = ref(false)
const dashError = ref(null)
const autoRefresh = ref(false)
let refreshTimer = null
let disposed = false
let dashReqSeq = 0

async function loadDashboard() {
  if (!adminToken.value) {
    dashboard.value = null
    dashError.value = null
    return
  }
  const reqId = ++dashReqSeq
  dashLoading.value = true
  dashError.value = null
  try {
    const res = await fetchAdminDashboard(adminToken.value)
    if (disposed || reqId !== dashReqSeq) return
    dashboard.value = res.data
  } catch (exc) {
    if (disposed || reqId !== dashReqSeq) return
    dashError.value = exc
  } finally {
    if (!disposed && reqId === dashReqSeq) dashLoading.value = false
  }
}

watch(adminToken, () => {
  loadDashboard()
})

watch(autoRefresh, (enabled) => {
  if (refreshTimer) {
    clearInterval(refreshTimer)
    refreshTimer = null
  }
  if (enabled) {
    refreshTimer = setInterval(() => {
      load()
      if (adminToken.value) loadDashboard()
    }, 30000)
  }
})

onMounted(load)
onMounted(() => {
  if (adminToken.value) loadDashboard()
})

onUnmounted(() => {
  disposed = true
  if (refreshTimer) {
    clearInterval(refreshTimer)
    refreshTimer = null
  }
})

function formatBytes(bytes) {
  const num = Number(bytes || 0)
  const units = [['GB', 1073741824], ['MB', 1048576], ['KB', 1024]]
  for (const [unit, size] of units) {
    if (num >= size) return `${(num / size).toFixed(1)} ${unit}`
  }
  return `${num} B`
}

function formatUptime(sec) {
  const total = Math.max(0, Number(sec || 0))
  const d = Math.floor(total / 86400)
  const h = Math.floor((total % 86400) / 3600)
  const m = Math.floor((total % 3600) / 60)
  const s = total % 60
  const parts = []
  if (d > 0) parts.push(`${d}天`)
  if (h > 0 || d > 0) parts.push(`${h}时`)
  if (m > 0 || h > 0 || d > 0) parts.push(`${m}分`)
  parts.push(`${s}秒`)
  return parts.join(' ')
}

const heapPercent = computed(() => {
  const rt = dashboard.value?.runtime
  if (!rt || !rt.jvm_heap_max_bytes) return 0
  return Math.min(100, Math.round((rt.jvm_heap_used_bytes / rt.jvm_heap_max_bytes) * 100))
})

const heapBarColor = computed(() => {
  if (heapPercent.value >= 90) return '#dc2626'
  if (heapPercent.value >= 70) return '#d97706'
  return '#13987f'
})

const trendMode = ref('activity') // activity | accounts | api
const TREND_MODES = [
  { id: 'activity', label: '消息与动态' },
  { id: 'accounts', label: '新增账号' },
  { id: 'api', label: 'API 请求与异常' },
]

const dailyTrends = computed(() => {
  const raw = dashboard.value?.daily_trends
  return Array.isArray(raw) ? raw : []
})

const chartGeometry = computed(() => {
  const pts = dailyTrends.value
  const w = 680
  const h = 190
  const padL = 38
  const padR = 18
  const padT = 18
  const padB = 28
  const plotW = w - padL - padR
  const plotH = h - padT - padB

  const mode = trendMode.value
  const primaryKey = mode === 'accounts' ? 'new_accounts' : mode === 'api' ? 'api_requests' : 'new_messages'
  const secondaryKey = mode === 'api' ? 'api_errors' : mode === 'activity' ? 'new_moments' : null

  const primaryLabel = mode === 'accounts' ? '新增账号' : mode === 'api' ? 'API 请求总量' : '新增消息'
  const secondaryLabel = mode === 'api' ? '失败请求（非 ok）' : mode === 'activity' ? '新增朋友圈动态' : ''
  const primaryColor = '#13987f'
  const secondaryColor = mode === 'api' ? '#dc2626' : '#f59e0b'

  let maxVal = 1
  for (const p of pts) {
    maxVal = Math.max(maxVal, Number(p[primaryKey] || 0))
    if (secondaryKey) maxVal = Math.max(maxVal, Number(p[secondaryKey] || 0))
  }
  const niceMax = maxVal <= 4 ? 4 : Math.ceil(maxVal * 1.15)
  const stepX = pts.length > 1 ? plotW / (pts.length - 1) : plotW / 2

  const mapY = (val) => padT + plotH - (Number(val || 0) / niceMax) * plotH
  const coords = pts.map((p, idx) => {
    const x = pts.length === 1 ? padL + plotW / 2 : padL + idx * stepX
    const v1 = Number(p[primaryKey] || 0)
    const v2 = secondaryKey ? Number(p[secondaryKey] || 0) : null
    return {
      date: p.date,
      shortDate: String(p.date || '').slice(5),
      x: Math.round(x * 10) / 10,
      v1,
      v2,
      y1: Math.round(mapY(v1) * 10) / 10,
      y2: v2 !== null ? Math.round(mapY(v2) * 10) / 10 : null,
    }
  })

  const poly1 = coords.map((c) => `${c.x},${c.y1}`).join(' ')
  const area1 = coords.length
    ? `${coords[0].x},${padT + plotH} ${poly1} ${coords[coords.length - 1].x},${padT + plotH}`
    : ''
  const poly2 = secondaryKey ? coords.map((c) => `${c.x},${c.y2}`).join(' ') : ''
  const ticks = [0, 0.5, 1].map((r) => ({
    label: Math.round(niceMax * r),
    y: Math.round((padT + plotH - r * plotH) * 10) / 10,
  }))

  return {
    w, h, padL, padR, padT, padB, plotH,
    coords, poly1, area1, poly2, ticks,
    primaryLabel, secondaryLabel, primaryColor, secondaryColor,
  }
})
</script>

<template>
  <div class="page-header">
    <h2>服务器全景总览</h2>
    <div class="header-actions">
      <label class="toggle-inline">
        <input v-model="autoRefresh" type="checkbox" />
        <span>30 秒自动刷新</span>
      </label>
      <button type="button" class="btn-secondary" @click="() => { load(); loadDashboard(); }">
        刷新态势
      </button>
    </div>
  </div>

  <p v-if="state.status === 'idle' || state.status === 'loading'">正在加载服务器元信息…</p>

  <div v-else-if="state.status === 'error'" class="state-error">
    元信息获取失败 <code>{{ errorView.code }}</code>：{{ errorView.message }}
    <template v-if="errorView.retryable">（可重试）</template>
    <div class="retry-row">
      <button type="button" @click="load">重试</button>
      <span class="retry-hint">{{ errorView.hint }}</span>
    </div>
  </div>

  <template v-else>
    <AdminLoginPrompt
      v-if="!adminToken"
      title="登录查看服务器硬件监控与全站实时统计"
      subtitle="下方已展示公开服务器身份与能力声明；登录后可实时查看 JVM 内存、磁盘占用、在线人数、全站数据统计及前端下发状态。"
      @logged-in="loadDashboard"
    />

    <div v-else-if="dashLoading && !dashboard" class="card">
      正在采集服务端运行态与全站数据统计…
    </div>

    <div v-else-if="dashError" class="state-error" style="margin-bottom: 16px;">
      仪表盘采集失败 <code>{{ dashError.code || 'ERROR' }}</code>：{{ dashError.message }}
      <button type="button" class="btn-secondary" style="margin-left: 10px;" @click="loadDashboard">重新采集</button>
    </div>

    <template v-if="dashboard">
      <!-- 全站核心业务 KPI 格点 -->
      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-label">注册账号总数</div>
          <div class="kpi-value">{{ dashboard.stats.accounts_total }}</div>
          <div class="kpi-sub">真人 {{ dashboard.stats.accounts_human }} · AI {{ dashboard.stats.accounts_ai }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">实时在线与封禁</div>
          <div class="kpi-value" style="color: #13987f;">{{ dashboard.stats.accounts_online }}</div>
          <div class="kpi-sub">活跃封禁 {{ dashboard.stats.accounts_banned_active }} · 正常 {{ dashboard.stats.accounts_active }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">活跃认证会话</div>
          <div class="kpi-value">{{ dashboard.stats.device_sessions_active }}</div>
          <div class="kpi-sub">Agent 有效凭证 {{ dashboard.stats.agent_credentials_active }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">会话与群组</div>
          <div class="kpi-value">{{ dashboard.stats.conversations_total }}</div>
          <div class="kpi-sub">活跃群 {{ dashboard.stats.groups_active }} · 已解散 {{ dashboard.stats.groups_dissolved }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">累计消息 / 动态</div>
          <div class="kpi-value">{{ dashboard.stats.messages_total }}</div>
          <div class="kpi-sub">有效朋友圈动态 {{ dashboard.stats.moments_active }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">媒体存储与资产</div>
          <div class="kpi-value">{{ formatBytes(dashboard.stats.media_available_bytes) }}</div>
          <div class="kpi-sub">可用 {{ dashboard.stats.media_available_count }} 个 · 物理 {{ dashboard.runtime.media_file_count }} 文件</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">举报审核队列</div>
          <div class="kpi-value" :style="{ color: dashboard.stats.reports_open > 0 ? '#d97706' : '#0f172a' }">
            {{ dashboard.stats.reports_open }}
          </div>
          <div class="kpi-sub">
            累计 {{ dashboard.stats.reports_total }} · <a href="#/moderation">前往处置 ↗</a>
          </div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">推送令牌与审计</div>
          <div class="kpi-value">{{ dashboard.stats.audit_requests_total }}</div>
          <div class="kpi-sub">活跃推送令牌 {{ dashboard.stats.push_tokens_active }}</div>
        </div>
      </div>

      <!-- 近 7 天多维趋势折线图（纯 SVG 零外链） -->
      <div v-if="dailyTrends.length" class="card">
        <h3>
          <span>近 7 天活跃与请求趋势（UTC 按日聚合）</span>
          <div class="trend-tabs">
            <button
              v-for="m in TREND_MODES"
              :key="m.id"
              type="button"
              class="trend-tab"
              :class="{ active: trendMode === m.id }"
              @click="trendMode = m.id"
            >
              {{ m.label }}
            </button>
          </div>
        </h3>

        <div class="trend-legend">
          <span class="legend-item">
            <i class="legend-dot" :style="{ background: chartGeometry.primaryColor }"></i>
            {{ chartGeometry.primaryLabel }}
          </span>
          <span v-if="chartGeometry.secondaryLabel" class="legend-item">
            <i class="legend-dot" :style="{ background: chartGeometry.secondaryColor }"></i>
            {{ chartGeometry.secondaryLabel }}
          </span>
        </div>

        <svg class="trend-svg" :viewBox="`0 0 ${chartGeometry.w} ${chartGeometry.h}`" preserveAspectRatio="none">
          <g v-for="(t, i) in chartGeometry.ticks" :key="i">
            <line
              :x1="chartGeometry.padL"
              :x2="chartGeometry.w - chartGeometry.padR"
              :y1="t.y"
              :y2="t.y"
              stroke="#e2e8f0"
              stroke-dasharray="3 3"
            />
            <text :x="chartGeometry.padL - 6" :y="t.y + 4" text-anchor="end" font-size="10.5" fill="#64748b">
              {{ t.label }}
            </text>
          </g>
          <polygon v-if="chartGeometry.area1" :points="chartGeometry.area1" fill="rgba(19, 152, 127, 0.12)" />
          <polyline
            v-if="chartGeometry.poly1"
            :points="chartGeometry.poly1"
            fill="none"
            :stroke="chartGeometry.primaryColor"
            stroke-width="2.5"
            stroke-linejoin="round"
            stroke-linecap="round"
          />
          <polyline
            v-if="chartGeometry.poly2"
            :points="chartGeometry.poly2"
            fill="none"
            :stroke="chartGeometry.secondaryColor"
            stroke-width="2.2"
            stroke-dasharray="5 3"
            stroke-linejoin="round"
            stroke-linecap="round"
          />
          <g v-for="pt in chartGeometry.coords" :key="pt.date">
            <circle :cx="pt.x" :cy="pt.y1" r="4" :fill="chartGeometry.primaryColor" stroke="#fff" stroke-width="1.5">
              <title>{{ pt.date }} · {{ chartGeometry.primaryLabel }}: {{ pt.v1 }}</title>
            </circle>
            <circle
              v-if="pt.y2 !== null"
              :cx="pt.x"
              :cy="pt.y2"
              r="3.6"
              :fill="chartGeometry.secondaryColor"
              stroke="#fff"
              stroke-width="1.4"
            >
              <title>{{ pt.date }} · {{ chartGeometry.secondaryLabel }}: {{ pt.v2 }}</title>
            </circle>
            <text
              :x="pt.x"
              :y="chartGeometry.h - 8"
              text-anchor="middle"
              font-size="10.5"
              fill="#64748b"
            >
              {{ pt.shortDate }}
            </text>
          </g>
        </svg>

        <div class="table-wrap" style="margin-top: 10px;">
          <table class="data-table">
            <thead>
              <tr>
                <th>UTC 日期</th>
                <th>新增账号</th>
                <th>新增消息</th>
                <th>新增动态</th>
                <th>API 请求总量</th>
                <th>异常请求</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="d in dailyTrends" :key="d.date">
                <td><code>{{ d.date }}</code></td>
                <td>{{ d.new_accounts }}</td>
                <td>{{ d.new_messages }}</td>
                <td>{{ d.new_moments }}</td>
                <td>{{ d.api_requests }}</td>
                <td :style="{ color: d.api_errors > 0 ? '#dc2626' : '#64748b' }">{{ d.api_errors }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <!-- 宿主机与 JVM 实时运行态势 -->
      <div class="card">
        <h3>
          <span>宿主机、JVM 与存储运行态势</span>
          <span class="pill pill-teal">已运行 {{ formatUptime(dashboard.runtime.uptime_seconds) }}</span>
        </h3>
        <div class="heap-box">
          <div class="heap-meta">
            <span>JVM 堆内存占用：<strong>{{ formatBytes(dashboard.runtime.jvm_heap_used_bytes) }}</strong> / {{ formatBytes(dashboard.runtime.jvm_heap_max_bytes) }}</span>
            <span>{{ heapPercent }}%（已分配 {{ formatBytes(dashboard.runtime.jvm_total_memory_bytes) }}）</span>
          </div>
          <div class="progress-track">
            <div class="progress-fill" :style="{ width: heapPercent + '%', background: heapBarColor }"></div>
          </div>
        </div>
        <div class="kv">
          <span class="k">操作系统与架构</span><span class="v">{{ dashboard.runtime.os_name }} ({{ dashboard.runtime.os_arch }})</span>
          <span class="k">Java 运行时</span><span class="v">JDK {{ dashboard.runtime.java_version }} · {{ dashboard.runtime.cpu_cores }} 逻辑核</span>
          <span class="k">实例启动时间（UTC）</span><span class="v"><code>{{ dashboard.runtime.started_at }}</code></span>
          <span class="k">数据根目录（OCH_DATA_DIR）</span><span class="v"><code>{{ dashboard.runtime.data_dir }}</code></span>
          <span class="k">SQLite 数据库占盘</span><span class="v">{{ formatBytes(dashboard.runtime.database_bytes) }}（含 WAL / SHM）</span>
          <span class="k">媒体目录实际占盘</span><span class="v">{{ formatBytes(dashboard.runtime.media_disk_bytes) }}（共 {{ dashboard.runtime.media_file_count }} 个文件）</span>
          <span class="k">运行日志级别（CFG-56）</span><span class="v"><code>{{ dashboard.runtime.log_level }}</code></span>
        </div>
      </div>

      <!-- 当前前端内容与展示控制摘要 -->
      <div class="card">
        <h3>
          <span>前端内容与展示下发状态（实时生效）</span>
          <a href="#/settings" class="btn-secondary">前往调整前端控制 →</a>
        </h3>
        <div class="kv">
          <span class="k">客户端站点标题</span><span class="v"><strong>{{ dashboard.client_config.site_title }}</strong></span>
          <span class="k">登录副标题</span><span class="v">{{ dashboard.client_config.login_subtitle }}</span>
          <span class="k">全站公告横幅</span>
          <span class="v">
            <span class="pill" :class="dashboard.client_config.announcement_enabled ? 'pill-amber' : 'pill-slate'">
              {{ dashboard.client_config.announcement_enabled ? '已开启 (' + dashboard.client_config.announcement_level + ')' : '未开启' }}
            </span>
            <span v-if="dashboard.client_config.announcement_text" style="margin-left: 8px;">
              {{ dashboard.client_config.announcement_text }}
            </span>
          </span>
          <span class="k">默认外观 / 字号</span>
          <span class="v">
            <code>{{ dashboard.client_config.default_skin }}</code> /
            <code>{{ dashboard.client_config.default_theme }}</code> /
            <code>{{ dashboard.client_config.default_font_size || 'normal' }}</code>
          </span>
          <span class="k">维护与开放状态</span>
          <span class="v" style="display: flex; gap: 6px; flex-wrap: wrap;">
            <span class="pill" :class="dashboard.client_config.maintenance_mode ? 'pill-red' : 'pill-green'">
              维护模式: {{ dashboard.client_config.maintenance_mode ? '开启' : '关闭' }}
            </span>
            <span class="pill" :class="dashboard.client_config.allow_registration !== false ? 'pill-green' : 'pill-amber'">
              前端注册入口: {{ dashboard.client_config.allow_registration !== false ? '开放' : '关闭（仅登录）' }}
            </span>
          </span>
          <span class="k">客户端功能入口开关</span>
          <span class="v" style="display: flex; gap: 6px; flex-wrap: wrap;">
            <span class="pill" :class="dashboard.client_config.show_contacts !== false ? 'pill-green' : 'pill-slate'">通讯录: {{ dashboard.client_config.show_contacts !== false ? '显示' : '隐藏' }}</span>
            <span class="pill" :class="dashboard.client_config.show_moments ? 'pill-green' : 'pill-slate'">朋友圈: {{ dashboard.client_config.show_moments ? '显示' : '隐藏' }}</span>
            <span class="pill" :class="dashboard.client_config.show_groups ? 'pill-green' : 'pill-slate'">群聊: {{ dashboard.client_config.show_groups ? '显示' : '隐藏' }}</span>
            <span class="pill" :class="dashboard.client_config.allow_image_upload ? 'pill-green' : 'pill-slate'">发图片: {{ dashboard.client_config.allow_image_upload ? '允许' : '隐藏' }}</span>
            <span class="pill" :class="dashboard.client_config.allow_voice_upload ? 'pill-green' : 'pill-slate'">发语音: {{ dashboard.client_config.allow_voice_upload ? '允许' : '隐藏' }}</span>
            <span class="pill" :class="dashboard.client_config.show_quick_replies !== false ? 'pill-green' : 'pill-slate'">常用语: {{ dashboard.client_config.show_quick_replies !== false ? '显示' : '隐藏' }}</span>
            <span class="pill" :class="dashboard.client_config.show_stickers !== false ? 'pill-green' : 'pill-slate'">收藏贴图: {{ dashboard.client_config.show_stickers !== false ? '开启' : '关闭' }}</span>
            <span class="pill" :class="dashboard.client_config.allow_message_export !== false ? 'pill-green' : 'pill-slate'">导出记录: {{ dashboard.client_config.allow_message_export !== false ? '允许' : '禁止' }}</span>
            <span class="pill" :class="dashboard.client_config.show_console_entry ? 'pill-green' : 'pill-slate'">控制台入口: {{ dashboard.client_config.show_console_entry ? '显示' : '隐藏' }}</span>
          </span>
        </div>
      </div>
    </template>

    <div class="card">
      <h3>服务器身份与公开元信息</h3>
      <div class="kv">
        <span class="k">显示名</span><span class="v">{{ metadata.display_name }}</span>
        <span class="k">基础地址</span><span class="v">{{ metadata.base_url }}</span>
        <span class="k">稳定服务器 ID</span><span class="v"><code>{{ metadata.server_id }}</code></span>
        <span class="k">证书指纹（SHA-256）</span><span class="v"><code>{{ metadata.cert_fingerprint }}</code></span>
        <span class="k">服务端版本</span><span class="v">{{ metadata.server_version }}</span>
        <span class="k">契约版本</span><span class="v">{{ metadata.contract_version }}</span>
      </div>
    </div>

    <div class="card">
      <h3>联邦能力声明</h3>
      <div class="state-ok">
        跨服联邦：未启用（首版不做跨服务器协议；机读字段 federation.enabled = {{ metadata.federation.enabled }}）
      </div>
    </div>

    <div class="card">
      <h3>媒体与存储限制</h3>
      <div class="kv">
        <span class="k">单文件大小上限</span><span class="v">{{ formatBytes(metadata.media.max_file_bytes) }}</span>
        <span class="k">语音时长上限</span><span class="v">{{ metadata.media.max_voice_seconds }} 秒</span>
        <span class="k">单账号存储上限</span><span class="v">{{ formatBytes(metadata.media.storage_bytes_per_account) }}</span>
        <template v-if="metadata.transcription">
          <span class="k">转写适配器</span><span class="v">{{ metadata.transcription.adapter }}</span>
        </template>
        <template v-if="metadata.push">
          <span class="k">推送适配器</span><span class="v">{{ metadata.push.adapter }}</span>
        </template>
      </div>
    </div>

    <div v-if="metadata.relay" class="card">
      <h3>中继端点</h3>
      <div class="kv">
        <span class="k">类型</span><span class="v">{{ metadata.relay.relay_type }}</span>
        <span class="k">地址</span><span class="v">{{ metadata.relay.url }}</span>
      </div>
    </div>
  </template>
</template>

<style scoped>
.toggle-inline { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; color: #475569; cursor: pointer; }
.heap-box { margin-bottom: 14px; padding: 10px 12px; background: #f8fafc; border-radius: 8px; border: 1px solid #e2e8f0; }
.heap-meta { display: flex; justify-content: space-between; font-size: 13px; margin-bottom: 6px; gap: 10px; flex-wrap: wrap; }
.progress-track { height: 10px; border-radius: 999px; background: #e2e8f0; overflow: hidden; }
.progress-fill { height: 100%; border-radius: 999px; transition: width 0.3s ease; }
.trend-tabs { display: flex; gap: 6px; flex-wrap: wrap; }
.trend-tab {
  border: 1px solid #cbd5e1;
  background: #f8fafc;
  color: #334155;
  border-radius: 6px;
  padding: 4px 10px;
  font-size: 12px;
  cursor: pointer;
}
.trend-tab.active { background: #13987f; color: #fff; border-color: #13987f; font-weight: 600; }
.trend-legend { display: flex; gap: 16px; font-size: 12px; color: #475569; margin-bottom: 6px; }
.legend-item { display: inline-flex; align-items: center; gap: 6px; }
.legend-dot { width: 10px; height: 10px; border-radius: 50%; display: inline-block; }
.trend-svg { width: 100%; height: 190px; display: block; background: #fbfdfe; border: 1px solid #eef2f6; border-radius: 8px; }
</style>
