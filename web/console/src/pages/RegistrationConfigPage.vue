<script setup>
// 自助注册配置页：展示元信息中已登记的注册政策只读字段（RegistrationPolicy），登录后联动展示注册账号分布与注册页提示预览（D-A-542）。
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { fetchAdminDashboard } from '../api/adminControl.js'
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

watch(adminToken, loadStats)

onMounted(load)
onMounted(() => {
  if (adminToken.value) loadStats()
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

    <div v-if="dashboard" class="card">
      <h3>当前注册通道实时产出（管理员统计）</h3>
      <div class="kv">
        <span class="k">注册账号总量</span><span class="v"><strong>{{ dashboard.stats.accounts_total }}</strong></span>
        <span class="k">真人注册账号数</span><span class="v">{{ dashboard.stats.accounts_human }}</span>
        <span class="k">AI Agent 账号数</span><span class="v">{{ dashboard.stats.accounts_ai }}</span>
        <span class="k">注销冷却中 / 已注销</span><span class="v">{{ dashboard.stats.accounts_deactivating }} / {{ dashboard.stats.accounts_deactivated }}</span>
      </div>
    </div>

    <AdminLoginPrompt
      v-else
      title="登录后查看注册渠道真实计数"
      subtitle="基础设施启动参数 OCH_REG_SELF_ENABLED 等为重启生效配置；当前前端展示给用户的注册提示文案可在「服务器设置」中热更新。"
      @logged-in="loadStats"
    />
  </template>
</template>
