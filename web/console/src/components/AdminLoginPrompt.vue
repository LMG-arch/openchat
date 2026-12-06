<script setup>
import { ref } from 'vue'
import { loginAdminSession } from '../composables/useAdminSession.js'

const props = defineProps({
  title: { type: String, default: '解锁服务器控制与全景监控' },
  subtitle: {
    type: String,
    default: '使用部署变量 OCH_ADMIN_INITIAL_ACCOUNT（CFG-05）指定的管理员账号及口令登录后，即可查看详细运行态势与控制前端展示。',
  },
})

const emit = defineEmits(['logged-in'])

const username = ref('')
const password = ref('')
const busy = ref(false)
const error = ref(null)

async function submit() {
  busy.value = true
  error.value = null
  try {
    const token = await loginAdminSession(username.value, password.value)
    password.value = ''
    emit('logged-in', token)
  } catch (exc) {
    error.value = exc
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="card admin-login-card">
    <div class="login-head">
      <div>
        <h3>{{ props.title }}</h3>
        <p class="muted-text">{{ props.subtitle }}</p>
      </div>
      <span class="badge-h08">H08 独立管理员鉴权</span>
    </div>
    <form class="admin-login-form" @submit.prevent="submit">
      <label class="field-inline">
        <span>管理员账号</span>
        <input v-model="username" type="text" autocomplete="username" placeholder="如 admin" required />
      </label>
      <label class="field-inline">
        <span>口令</span>
        <input v-model="password" type="password" autocomplete="current-password" placeholder="管理员口令" required />
      </label>
      <button type="submit" class="btn-primary" :disabled="busy">
        {{ busy ? '正在验证…' : '登录管理员控制台' }}
      </button>
    </form>
    <p v-if="error" class="state-error login-err">
      <code>{{ error.code || 'ERROR' }}</code>：{{ error.message }}
    </p>
  </div>
</template>

<style scoped>
.admin-login-card {
  border-left: 4px solid #13987f;
  background: linear-gradient(135deg, #ffffff 0%, #f4fbf9 100%);
}
.login-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 12px;
}
.muted-text {
  margin: 4px 0 0;
  font-size: 13px;
  color: #5a6b7f;
  line-height: 1.5;
}
.badge-h08 {
  flex-shrink: 0;
  font-size: 11px;
  padding: 3px 9px;
  border-radius: 999px;
  background: #e3f5f1;
  color: #0e7763;
  font-weight: 600;
}
.admin-login-form {
  display: flex;
  gap: 10px;
  align-items: flex-end;
  flex-wrap: wrap;
}
.field-inline {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: #46576b;
  flex: 1 1 180px;
}
.field-inline input {
  padding: 7px 10px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  font-size: 13px;
}
.field-inline input:focus {
  outline: none;
  border-color: #13987f;
}
.login-err {
  margin: 10px 0 0;
}
</style>
