// 统一管理控制台管理员会话 composable（与 ModerationPage.vue 共享 sessionStorage 键，D-A-542）。
// 仅调用已登记接口 POST /api/admin/v1/sessions，遵循 H08 独立管理员鉴权。
import { ref } from 'vue'
import { request } from '../api/client.js'
import { newRequestId } from '../api/ids.js'

export const ADMIN_TOKEN_STORAGE_KEY = 'openchat.admin.token'
const TOKEN_CHANGED_EVENT = 'openchat-admin-token-changed'

const adminToken = ref(readStoredToken())

function readStoredToken() {
  try {
    return globalThis.sessionStorage?.getItem(ADMIN_TOKEN_STORAGE_KEY) || ''
  } catch {
    return ''
  }
}

function writeStoredToken(value) {
  try {
    if (!globalThis.sessionStorage) return
    if (value) globalThis.sessionStorage.setItem(ADMIN_TOKEN_STORAGE_KEY, value)
    else globalThis.sessionStorage.removeItem(ADMIN_TOKEN_STORAGE_KEY)
  } catch {
    // 隐私模式或无存储环境忽略持久化异常
  }
}

if (typeof window !== 'undefined' && window.addEventListener) {
  window.addEventListener(TOKEN_CHANGED_EVENT, () => {
    const latest = readStoredToken()
    if (adminToken.value !== latest) adminToken.value = latest
  })
}

export function setAdminSessionToken(value) {
  const normalized = typeof value === 'string' ? value.trim() : ''
  adminToken.value = normalized
  writeStoredToken(normalized)
  if (typeof window !== 'undefined' && window.dispatchEvent) {
    window.dispatchEvent(new CustomEvent(TOKEN_CHANGED_EVENT))
  }
}

export function syncAdminTokenFromStorage() {
  const latest = readStoredToken()
  if (adminToken.value !== latest) adminToken.value = latest
  return adminToken.value
}

export async function loginAdminSession(username, password) {
  const u = String(username || '').trim()
  const p = String(password || '')
  if (!u || !p) {
    const err = new Error('请输入管理员账号名与口令')
    err.code = 'CLIENT-INPUT'
    throw err
  }
  const payload = await request('/api/admin/v1/sessions', {
    method: 'POST',
    idempotentKey: newRequestId('console-login-'),
    body: { username: u, password: p },
  })
  const issued = payload?.data?.admin_token
  if (!issued) {
    const err = new Error('服务端未返回管理员会话令牌')
    err.code = 'CLIENT-INVALID-RESPONSE'
    throw err
  }
  setAdminSessionToken(issued)
  return issued
}

export function logoutAdminSession() {
  setAdminSessionToken('')
}

export function useAdminSession() {
  syncAdminTokenFromStorage()
  return {
    adminToken,
    syncAdminTokenFromStorage,
    setAdminSessionToken,
    loginAdminSession,
    logoutAdminSession,
  }
}
