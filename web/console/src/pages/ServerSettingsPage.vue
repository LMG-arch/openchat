<script setup>
// 服务器设置页：展示元信息已登记的部署读数（基础地址 / 版本 / 联邦声明 / 中继端点）。
// 数据目录路径与存储用量展示（规格 887 行）依赖管理接口，该接口尚未登记；修改类设置一律不提供，
// 避免未登记接口与伪实现（不存在「命令行绕道」——CLI 命令同样必须走已登记接口）。
// D-A-402：加载失败后提供「重试」，传输层瞬断不再要求整页刷新；晚到响应按 attempt 序号丢弃。
import { computed, onMounted } from 'vue'
import { metadataErrorView } from '../api/metadataLoad.js'
import { useMetadata } from '../composables/useMetadata.js'

const { state, load } = useMetadata()
const errorView = computed(() => metadataErrorView(state.value))
const metadata = computed(() => state.value.data)

onMounted(load)
</script>

<template>
  <h2>服务器设置</h2>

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

    <div class="state-pending">
      数据目录路径与存储用量（规格 10.16：设置页显示绝对路径）依赖管理接口，该接口尚未登记。
      现阶段请以部署配置 <code>OCH_DATA_DIR</code> 为准确认数据根，数据根下的
      <code>db/openchat.sqlite3</code> 与 <code>media/</code> 即存储占用；设置修改接口随
      <code>/api/admin/v1</code> 契约登记后开放。
    </div>
  </template>
</template>
