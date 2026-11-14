<script setup>
// 总览页：服务器元信息状态页（规格 2001 行：元信息接口服务于统一 Web 平台状态页）。
// 数据来源仅为已登记接口 GET /api/server/v1/metadata（T-P1-07）；字段缺失时省略显示，不填假值。
import { onMounted, ref } from 'vue'
import { fetchServerMetadata } from '../api/client.js'

const loading = ref(true)
const error = ref(null)
const metadata = ref(null)

onMounted(async () => {
  try {
    metadata.value = (await fetchServerMetadata()).data
  } catch (exc) {
    error.value = exc
  } finally {
    loading.value = false
  }
})

function formatBytes(bytes) {
  const units = [['GB', 1073741824], ['MB', 1048576], ['KB', 1024]]
  for (const [unit, size] of units) {
    if (bytes >= size) return `${(bytes / size).toFixed(1)} ${unit}`
  }
  return `${bytes} B`
}
</script>

<template>
  <h2>总览</h2>

  <p v-if="loading">正在加载服务器元信息…</p>

  <div v-else-if="error" class="state-error">
    元信息获取失败 <code>{{ error.code }}</code>：{{ error.message }}
    <template v-if="error.retryable">（可重试）</template>
  </div>

  <template v-else>
    <div class="card">
      <h3>服务器身份</h3>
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
