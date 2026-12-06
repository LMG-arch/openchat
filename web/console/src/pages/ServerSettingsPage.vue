<script setup>
// 服务器设置页：元信息部署读数 + 登录后实时控制前端内容/展示配置与 17 项运行限制阈値（D-A-542 / CHG-029）。
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { fetchAdminDashboard, fetchClientConfig, patchClientConfig } from '../api/adminControl.js'
import { metadataErrorView } from '../api/metadataLoad.js'
import AdminLoginPrompt from '../components/AdminLoginPrompt.vue'
import { useAdminSession } from '../composables/useAdminSession.js'
import { useMetadata } from '../composables/useMetadata.js'

const { state, load } = useMetadata()
const errorView = computed(() => metadataErrorView(state.value))
const metadata = computed(() => state.value.data)

const { adminToken } = useAdminSession()
const dashboard = ref(null)
const loadingPanel = ref(false)
const loadError = ref(null)
const saving = ref(false)
const saveError = ref(null)
const saveSuccess = ref('')
let disposed = false

const form = reactive({
  site_title: '星语 openchat',
  login_subtitle: '',
  welcome_message: '',
  registration_notice: '',
  announcement_enabled: false,
  announcement_text: '',
  announcement_level: 'info',
  default_skin: 'emerald',
  default_theme: 'light',
  show_moments: true,
  show_groups: true,
  allow_image_upload: true,
  allow_voice_upload: true,
  show_console_entry: true,
  maintenance_mode: false,
  maintenance_message: '',
  allow_registration: true,
  show_contacts: true,
  show_quick_replies: true,
  show_stickers: true,
  allow_message_export: true,
  default_font_size: 'normal',
  custom_footer_text: '',
  preset_quick_replies_text: '',
})

function applyConfigToForm(cfg) {
  if (!cfg) return
  Object.assign(form, {
    site_title: cfg.site_title ?? '星语 openchat',
    login_subtitle: cfg.login_subtitle ?? '',
    welcome_message: cfg.welcome_message ?? '',
    registration_notice: cfg.registration_notice ?? '',
    announcement_enabled: Boolean(cfg.announcement_enabled),
    announcement_text: cfg.announcement_text ?? '',
    announcement_level: cfg.announcement_level ?? 'info',
    default_skin: cfg.default_skin ?? 'emerald',
    default_theme: cfg.default_theme ?? 'light',
    show_moments: cfg.show_moments !== false,
    show_groups: cfg.show_groups !== false,
    allow_image_upload: cfg.allow_image_upload !== false,
    allow_voice_upload: cfg.allow_voice_upload !== false,
    show_console_entry: cfg.show_console_entry !== false,
    maintenance_mode: Boolean(cfg.maintenance_mode),
    maintenance_message: cfg.maintenance_message ?? '',
    allow_registration: cfg.allow_registration !== false,
    show_contacts: cfg.show_contacts !== false,
    show_quick_replies: cfg.show_quick_replies !== false,
    show_stickers: cfg.show_stickers !== false,
    allow_message_export: cfg.allow_message_export !== false,
    default_font_size: cfg.default_font_size || 'normal',
    custom_footer_text: cfg.custom_footer_text ?? '',
    preset_quick_replies_text: Array.isArray(cfg.preset_quick_replies) ? cfg.preset_quick_replies.join('\n') : '',
  })
}

async function loadAdminControls() {
  if (!adminToken.value) {
    dashboard.value = null
    return
  }
  loadingPanel.value = true
  loadError.value = null
  try {
    const [cfgRes, dashRes] = await Promise.all([
      fetchClientConfig(adminToken.value),
      fetchAdminDashboard(adminToken.value),
    ])
    if (disposed) return
    applyConfigToForm(cfgRes.data)
    dashboard.value = dashRes.data
  } catch (exc) {
    if (disposed) return
    loadError.value = exc
  } finally {
    if (!disposed) loadingPanel.value = false
  }
}

function parseQuickReplies() {
  return String(form.preset_quick_replies_text || '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean)
}

async function saveClientConfig() {
  if (!adminToken.value) return
  saveError.value = null
  saveSuccess.value = ''
  if (!String(form.site_title || '').trim()) {
    saveError.value = { code: 'CLIENT-INPUT', message: '站点品牌标题不能为空' }
    return
  }
  const replies = parseQuickReplies()
  if (replies.length > 20) {
    saveError.value = { code: 'CLIENT-INPUT', message: '全站预设常用语最多允许 20 条' }
    return
  }
  if (replies.some((r) => r.length > 80)) {
    saveError.value = { code: 'CLIENT-INPUT', message: '每条预设常用语长度不能超过 80 个字符' }
    return
  }
  saving.value = true
  try {
    const res = await patchClientConfig(adminToken.value, {
      site_title: form.site_title.trim(),
      login_subtitle: form.login_subtitle.trim(),
      welcome_message: form.welcome_message.trim(),
      registration_notice: form.registration_notice.trim(),
      announcement_enabled: form.announcement_enabled,
      announcement_text: form.announcement_text.trim(),
      announcement_level: form.announcement_level,
      default_skin: form.default_skin,
      default_theme: form.default_theme,
      show_moments: form.show_moments,
      show_groups: form.show_groups,
      allow_image_upload: form.allow_image_upload,
      allow_voice_upload: form.allow_voice_upload,
      show_console_entry: form.show_console_entry,
      maintenance_mode: form.maintenance_mode,
      maintenance_message: form.maintenance_message.trim(),
      allow_registration: form.allow_registration,
      show_contacts: form.show_contacts,
      show_quick_replies: form.show_quick_replies,
      show_stickers: form.show_stickers,
      allow_message_export: form.allow_message_export,
      default_font_size: form.default_font_size,
      custom_footer_text: form.custom_footer_text.trim(),
      preset_quick_replies: replies,
    })
    if (disposed) return
    applyConfigToForm(res.data)
    saveSuccess.value = '已保存并写入 settings/frontend-control.json，所有客户端将在刷新元信息后立即生效。'
    load()
  } catch (exc) {
    if (disposed) return
    saveError.value = exc
  } finally {
    if (!disposed) saving.value = false
  }
}

async function resetRecommendedDefaults() {
  const defaultTitle = metadata.value?.display_name || '星语 openchat'
  applyConfigToForm({
    site_title: defaultTitle,
    login_subtitle: '私有可控的星语即时通讯与 AI Agent 协作空间',
    welcome_message: '欢迎回到星语，选择左侧会话开始实时协作与沟通。',
    registration_notice: '本服务器为独立自部署实例，账号、聊天记录与媒体资产仅保存在本实例数据目录中。',
    announcement_enabled: false,
    announcement_text: '',
    announcement_level: 'info',
    default_skin: 'emerald',
    default_theme: 'light',
    show_moments: true,
    show_groups: true,
    allow_image_upload: true,
    allow_voice_upload: true,
    show_console_entry: true,
    maintenance_mode: false,
    maintenance_message: '',
    allow_registration: true,
    show_contacts: true,
    show_quick_replies: true,
    show_stickers: true,
    allow_message_export: true,
    default_font_size: 'normal',
    custom_footer_text: '',
    preset_quick_replies: [],
  })
  await saveClientConfig()
}

function fillSampleQuickReplies() {
  form.preset_quick_replies_text = [
    '好的，收到，马上查看！',
    '正在核对，请稍等几分钟。',
    '请把相关截图或日志发我一下。',
    '已处理完毕，请复核。',
  ].join('\n')
}

watch(adminToken, () => {
  saveSuccess.value = ''
  saveError.value = null
  loadAdminControls()
})

onMounted(load)
onMounted(() => {
  if (adminToken.value) loadAdminControls()
})

onUnmounted(() => {
  disposed = true
})
</script>

<template>
  <div class="page-header">
    <h2>服务器设置与前端控制</h2>
    <div class="header-actions">
      <a href="/console/app/" target="_blank" rel="noopener" class="btn-secondary">打开桌面端预览 ↗</a>
    </div>
  </div>

  <p v-if="state.status === 'idle' || state.status === 'loading'">正在加载部署读数…</p>

  <div v-else-if="state.status === 'error'" class="state-error">
    部署读数获取失败 <code>{{ errorView.code }}</code>：{{ errorView.message }}
    <template v-if="errorView.retryable">（可重试）</template>
    <div class="retry-row">
      <button type="button" @click="load">重试</button>
      <span class="retry-hint">{{ errorView.hint }}</span>
    </div>
  </div>

  <template v-else>
    <AdminLoginPrompt
      v-if="!adminToken"
      title="登录解锁前端内容控制与运行阈值详情"
      subtitle="登录后可实时控制桌面端/移动端站点标题、全站顶部公告、默认皮肤主题以及各功能模块的显示与隐藏，并查看完整数据目录路径。"
      @logged-in="loadAdminControls"
    />

    <template v-if="adminToken">
      <div v-if="loadingPanel" class="card">正在读取前端展示配置与运行阈值…</div>
      <div v-else-if="loadError" class="state-error" style="margin-bottom: 16px;">
        管理控制读取失败 <code>{{ loadError.code || 'ERROR' }}</code>：{{ loadError.message }}
      </div>

      <!-- 板块 A：前端内容与展示实时控制中心 -->
      <div v-else class="card">
        <h3>
          <span>前端内容与展示实时控制（作用于 /console/app/）</span>
          <span class="pill pill-teal">持久化: settings/frontend-control.json</span>
        </h3>

        <!-- 实时维护模式与公告横幅预览 -->
        <div v-if="form.maintenance_mode" class="preview-banner lvl-maint">
          <strong>[维护模式已开启]</strong> {{ form.maintenance_message.trim() || '系统正在进行例行维护升级，部分功能可能短暂受限。' }}
        </div>
        <div
          v-if="form.announcement_enabled && form.announcement_text.trim()"
          class="preview-banner"
          :class="'lvl-' + form.announcement_level"
        >
          <strong>[实时公告预览 · {{ form.announcement_level }}]</strong> {{ form.announcement_text }}
        </div>

        <form class="ctrl-form" @submit.prevent="saveClientConfig">
          <div class="ctrl-section">
            <h4>品牌文案、注册页脚与维护开关</h4>
            <div class="form-grid">
              <label class="field-col">
                <span>站点品牌标题（site_title）</span>
                <input v-model="form.site_title" type="text" maxlength="64" required />
              </label>
              <label class="field-col">
                <span>登录页副标题（login_subtitle）</span>
                <input v-model="form.login_subtitle" type="text" maxlength="160" />
              </label>
              <label class="field-col full-span">
                <span>工作区欢迎语（welcome_message）</span>
                <input v-model="form.welcome_message" type="text" maxlength="240" />
              </label>
              <label class="field-col full-span">
                <span>注册页提示语（registration_notice）</span>
                <input v-model="form.registration_notice" type="text" maxlength="240" />
              </label>
              <label class="field-col full-span">
                <span>登录页底部自定义归属文案（custom_footer_text）</span>
                <input v-model="form.custom_footer_text" type="text" maxlength="160" placeholder="例如：由 研发二部 私有部署 · 内网专线访问" />
              </label>
              <label class="switch-row">
                <input v-model="form.maintenance_mode" type="checkbox" />
                <span style="color: #b91c1c; font-weight: 600;">开启维护提示模式（前端置顶维护条）</span>
              </label>
              <label class="switch-row">
                <input v-model="form.allow_registration" type="checkbox" />
                <span>允许客户端登录页展示「注册新账号」入口</span>
              </label>
              <label class="field-col full-span">
                <span>维护模式提示文案（maintenance_message）</span>
                <input v-model="form.maintenance_message" type="text" maxlength="300" placeholder="输入维护期间展示给用户的通知…" />
              </label>
            </div>
          </div>

          <div class="ctrl-section">
            <h4>全站顶部公告横幅与默认外观 / 字号</h4>
            <div class="form-grid">
              <label class="switch-row">
                <input v-model="form.announcement_enabled" type="checkbox" />
                <span>开启前端顶部全站公告横幅</span>
              </label>
              <label class="field-col">
                <span>公告样式级别（announcement_level）</span>
                <select v-model="form.announcement_level">
                  <option value="info">普通通知（info · 翡翠蓝）</option>
                  <option value="warning">重要提醒（warning · 琥珀橙）</option>
                  <option value="success">喜报上线（success · 翠绿）</option>
                </select>
              </label>
              <label class="field-col full-span">
                <span>公告内容文案（announcement_text）</span>
                <textarea v-model="form.announcement_text" rows="2" maxlength="500" placeholder="输入对全站用户可见的公告说明…"></textarea>
              </label>
              <label class="field-col">
                <span>客户端默认皮肤（未手动覆盖时生效）</span>
                <select v-model="form.default_skin">
                  <option value="emerald">翡翠青（emerald）</option>
                  <option value="simple">极简素雅（simple）</option>
                  <option value="indigo">星语靛蓝（indigo）</option>
                </select>
              </label>
              <label class="field-col">
                <span>客户端默认明暗主题（未手动覆盖时生效）</span>
                <select v-model="form.default_theme">
                  <option value="light">浅色模式（light）</option>
                  <option value="dark">深色模式（dark）</option>
                </select>
              </label>
              <label class="field-col">
                <span>客户端默认字号（default_font_size）</span>
                <select v-model="form.default_font_size">
                  <option value="small">紧凑小号（small）</option>
                  <option value="normal">标准默认（normal）</option>
                  <option value="large">大号舒适（large）</option>
                </select>
              </label>
            </div>
          </div>

          <div class="ctrl-section">
            <h4>前端功能模块与交互细粒度开关</h4>
            <div class="switch-grid">
              <label class="switch-card">
                <input v-model="form.show_contacts" type="checkbox" />
                <span>显示「通讯录」导航入口</span>
              </label>
              <label class="switch-card">
                <input v-model="form.show_moments" type="checkbox" />
                <span>显示「朋友圈动态」模块</span>
              </label>
              <label class="switch-card">
                <input v-model="form.show_groups" type="checkbox" />
                <span>显示「群聊管理」模块</span>
              </label>
              <label class="switch-card">
                <input v-model="form.allow_image_upload" type="checkbox" />
                <span>聊天栏允许「发送图片」</span>
              </label>
              <label class="switch-card">
                <input v-model="form.allow_voice_upload" type="checkbox" />
                <span>聊天栏允许「录制语音」</span>
              </label>
              <label class="switch-card">
                <input v-model="form.show_quick_replies" type="checkbox" />
                <span>聊天栏启用「快捷常用语」</span>
              </label>
              <label class="switch-card">
                <input v-model="form.show_stickers" type="checkbox" />
                <span>启用「收藏贴图」与收藏按钮</span>
              </label>
              <label class="switch-card">
                <input v-model="form.allow_message_export" type="checkbox" />
                <span>会话抽屉允许「导出聊天记录」</span>
              </label>
              <label class="switch-card">
                <input v-model="form.show_console_entry" type="checkbox" />
                <span>客户端展示「管理控制台」入口</span>
              </label>
            </div>
          </div>

          <div class="ctrl-section">
            <h4>
              <span>全站预设快捷常用语模板（每行一条，最多 20 条，每条 ≤ 80 字）</span>
              <button type="button" class="btn-mini-helper" @click="fillSampleQuickReplies">填入推荐常用语</button>
            </h4>
            <label class="field-col">
              <textarea
                v-model="form.preset_quick_replies_text"
                rows="4"
                placeholder="例如：&#10;好的，收到，马上处理！&#10;请把截图或日志发我核对一下。"
              ></textarea>
            </label>
          </div>

          <div class="action-bar">
            <button type="submit" class="btn-primary" :disabled="saving">
              {{ saving ? '正在保存下发…' : '保存并立即下发前端' }}
            </button>
            <button type="button" class="btn-secondary" :disabled="saving" @click="resetRecommendedDefaults">
              恢复默认推荐配置
            </button>
          </div>
          <p v-if="saveError" class="state-error" style="margin-top: 10px;">
            <code v-if="saveError.code">{{ saveError.code }}</code>：{{ saveError.message }}
          </p>
          <p v-if="saveSuccess" class="state-ok" style="margin-top: 10px;">
            {{ saveSuccess }}
          </p>
        </form>
      </div>

      <!-- 板块 B：数据目录与 17 项运行限制阈值 -->
      <div v-if="dashboard" class="card">
        <h3>数据目录与全量运行保护阈值（17 项）</h3>
        <div class="kv" style="margin-bottom: 14px;">
          <span class="k">OCH_DATA_DIR 绝对路径</span><span class="v"><code>{{ dashboard.runtime.data_dir }}</code></span>
          <span class="k">数据库与媒体磁盘占用</span>
          <span class="v">主库 <code>db/openchat.sqlite3</code> 占用 {{ dashboard.runtime.database_bytes }} 字节 · 媒体 {{ dashboard.runtime.media_disk_bytes }} 字节（{{ dashboard.runtime.media_file_count }} 文件）</span>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>配置项</th>
                <th>生效值</th>
                <th>配置项</th>
                <th>生效值</th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td>HTTP 监听端口</td><td><code>{{ dashboard.limits.listen_port }}</code></td>
                <td>单凭证每分钟限流（CFG-31）</td><td>{{ dashboard.limits.rate_limit_requests_per_minute }} 次/分</td>
              </tr>
              <tr>
                <td>默认分页条数（CFG-39）</td><td>{{ dashboard.limits.pagination_default_limit }} 条</td>
                <td>最大分页上限（CFG-40）</td><td>{{ dashboard.limits.pagination_max_limit }} 条</td>
              </tr>
              <tr>
                <td>消息撤回窗口（CFG-38）</td><td>{{ dashboard.limits.recall_window_seconds }} 秒</td>
                <td>事件单次补拉上限（CFG-19）</td><td>{{ dashboard.limits.event_pull_max_count }} 条</td>
              </tr>
              <tr>
                <td>单群最大人数（CFG-23）</td><td>{{ dashboard.limits.group_max_members }} 人</td>
                <td>单账号最大群数（CFG-24）</td><td>{{ dashboard.limits.group_max_per_account }} 个</td>
              </tr>
              <tr>
                <td>动态最大字数（CFG-36）</td><td>{{ dashboard.limits.moment_max_chars }} 字</td>
                <td>动态最大配图数（CFG-37）</td><td>{{ dashboard.limits.moment_max_images }} 张</td>
              </tr>
              <tr>
                <td>设备会话有效期（CFG-07）</td><td>{{ dashboard.limits.session_expires_seconds }} 秒</td>
                <td>单号 Agent 凭证上限（CFG-30）</td><td>{{ dashboard.limits.credential_max_per_account }} 份</td>
              </tr>
              <tr>
                <td>账号注销冷却（CFG-29）</td><td>{{ dashboard.limits.account_deletion_cooldown_seconds }} 秒</td>
                <td>WS 心跳间隔（CFG-16）</td><td>{{ dashboard.limits.ws_heartbeat_seconds }} 秒</td>
              </tr>
              <tr>
                <td>单号 WS 连接上限（CFG-33）</td><td>{{ dashboard.limits.ws_connections_per_account }} 条</td>
                <td>Webhook 投递超时（CFG-14）</td><td>{{ dashboard.limits.webhook_delivery_timeout_ms }} ms</td>
              </tr>
              <tr>
                <td>审计来源标注（CFG-34）</td><td>{{ dashboard.limits.audit_source_tag_enabled ? '开启' : '关闭' }}</td>
                <td>日志级别（CFG-56）</td><td><code>{{ dashboard.runtime.log_level }}</code></td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </template>

    <div class="card">
      <h3>部署读数（元信息公布字段）</h3>
      <div class="kv">
        <span class="k">显示名</span><span class="v">{{ metadata.display_name }}</span>
        <span class="k">基础地址</span><span class="v">{{ metadata.base_url }}</span>
        <span class="k">服务端版本</span><span class="v">{{ metadata.server_version }}</span>
        <span class="k">契约版本</span><span class="v">{{ metadata.contract_version }}</span>
        <span class="k">联邦</span><span class="v">未启用（CFG-53 声明开关：{{ metadata.federation.disabled_notice_enabled ? '开' : '关' }}）</span>
        <template v-if="metadata.relay">
          <span class="k">中继</span><span class="v">{{ metadata.relay.relay_type }} · {{ metadata.relay.url }}</span>
        </template>
      </div>
    </div>

    <div v-if="!adminToken" class="state-pending">
      登录管理员后即可在本页查看 <code>OCH_DATA_DIR</code> 实际路径与存储占盘（<code>db/openchat.sqlite3</code> 与 <code>media/</code>），并实时控制前端内容与模块开关。
    </div>
  </template>
</template>

<style scoped>
.preview-banner {
  padding: 10px 14px;
  border-radius: 8px;
  font-size: 13px;
  margin-bottom: 16px;
}
.lvl-info { background: #e6f6f2; color: #0f5132; border: 1px solid #9adbc8; }
.lvl-warning { background: #fff7ed; color: #9a3412; border: 1px solid #fdba74; }
.lvl-success { background: #ecfdf5; color: #166534; border: 1px solid #86efac; }
.lvl-maint { background: #fef2f2; color: #991b1b; border: 1px solid #fca5a5; }
.ctrl-section { margin-bottom: 18px; padding-bottom: 14px; border-bottom: 1px solid #edf2f7; }
.ctrl-section h4 { margin: 0 0 10px; font-size: 13px; color: #475569; display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.btn-mini-helper {
  background: #f1f5f9;
  border: 1px solid #cbd5e1;
  border-radius: 5px;
  padding: 2px 8px;
  font-size: 12px;
  color: #334155;
  cursor: pointer;
}
.btn-mini-helper:hover { background: #e2e8f0; }
.form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.full-span { grid-column: 1 / -1; }
.field-col { display: flex; flex-direction: column; gap: 5px; font-size: 13px; color: #334155; }
.field-col input, .field-col select, .field-col textarea {
  padding: 8px 10px;
  border: 1px solid #cbd5e1;
  border-radius: 7px;
  font-size: 13px;
  font-family: inherit;
}
.field-col input:focus, .field-col select:focus, .field-col textarea:focus {
  outline: none;
  border-color: #13987f;
}
.switch-row { display: flex; align-items: center; gap: 8px; font-size: 13px; cursor: pointer; align-self: center; }
.switch-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(210px, 1fr)); gap: 10px; }
.switch-card {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  background: #f8fafc;
  font-size: 13px;
  cursor: pointer;
}
.action-bar { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
@media (max-width: 720px) {
  .form-grid { grid-template-columns: 1fr; }
}
</style>
