<script setup>
// 自助注册配置页：展示元信息中已登记的注册政策只读字段（RegistrationPolicy，T-P1-07 登记）。
// 注册政策的修改属 /api/admin/v1 管理接口，尚未登记；页面只呈现已公布政策，不提供未登记操作。
// D-A-402：加载失败后提供「重试」，传输层瞬断不再要求整页刷新；晚到响应按 attempt 序号丢弃。
import { computed, onMounted } from 'vue'
import { metadataErrorView } from '../api/metadataLoad.js'
import { useMetadata } from '../composables/useMetadata.js'

const { state, load } = useMetadata()
const errorView = computed(() => metadataErrorView(state.value))
const registration = computed(() => state.value.data?.registration ?? {})

onMounted(load)
</script>

<template>
  <h2>自助注册配置</h2>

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
        <span class="v">{{ registration.self_enabled ? '开启' : '关闭' }}</span>
        <template v-if="registration.method !== undefined">
          <span class="k">验证方式</span><span class="v"><code>{{ registration.method }}</code></span>
        </template>
        <template v-if="registration.daily_quota_per_source !== undefined">
          <span class="k">每来源每日配额</span><span class="v">{{ registration.daily_quota_per_source }} 个账号</span>
        </template>
      </div>
      <p class="state-ok">
        以上为 <code>GET /api/server/v1/metadata</code> 公布的部署配置读数（CFG-25 / CFG-26 / CFG-27）；
        真人注册通道不受该开关影响（H04）。
      </p>
    </div>

    <div class="state-pending">
      注册政策的在线修改（开启 / 关闭、调整配额）依赖 <code>/api/admin/v1</code> 管理接口，
      该前缀路由尚未登记（白名单硬门禁：未登记的接口一律不实现）；
      将随对应 T 任务契约登记后在本页开放。当前修改方式：部署环境变量 + 重启实例。
    </div>
  </template>
</template>
