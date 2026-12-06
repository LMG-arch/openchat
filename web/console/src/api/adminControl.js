// 服务器控制中心管理面 API 客户端（D-A-542 / CHG-029 / FG-18）。
// 严格遵循白名单硬门禁（CK-03 / test_console_routes_guard / test_console_auth_guard）：
// 每次调用第一实参均为契约已登记的 /api/admin/v1/* 字面量路径，并显式传入 authToken（写请求传 idempotentKey）。
import { request } from './client.js'
import { newRequestId } from './ids.js'

export function fetchAdminDashboard(authToken) {
  return request('/api/admin/v1/server/dashboard', { authToken })
}

export function fetchClientConfig(authToken) {
  return request('/api/admin/v1/server/client-config', { authToken })
}

export function patchClientConfig(authToken, patch) {
  return request('/api/admin/v1/server/client-config', {
    method: 'PATCH',
    authToken,
    idempotentKey: newRequestId('console-'),
    body: patch,
  })
}

function buildQuery(entries) {
  const params = new URLSearchParams()
  for (const [k, v] of entries) {
    if (v !== undefined && v !== null && String(v).trim() !== '') {
      params.set(k, String(v).trim())
    }
  }
  const encoded = params.toString()
  return encoded ? `?${encoded}` : ''
}

export function fetchAdminAccounts(authToken, { q = '', actorType = '', status = '', cursor = '', limit = 20 } = {}) {
  const qs = buildQuery([
    ['q', q],
    ['actor_type', actorType],
    ['status', status],
    ['cursor', cursor],
    ['limit', limit],
  ])
  return request(`/api/admin/v1/accounts${qs}`, { authToken })
}

export function fetchAdminAuditLogs(authToken, { source = '', result = '', cursor = '', limit = 20 } = {}) {
  const qs = buildQuery([
    ['source', source],
    ['result', result],
    ['cursor', cursor],
    ['limit', limit],
  ])
  return request(`/api/admin/v1/audit/logs${qs}`, { authToken })
}

export function fetchAdminGroups(authToken, { q = '', status = '', cursor = '', limit = 20 } = {}) {
  const qs = buildQuery([
    ['q', q],
    ['status', status],
    ['cursor', cursor],
    ['limit', limit],
  ])
  return request(`/api/admin/v1/groups${qs}`, { authToken })
}

export function fetchAccountSessions(authToken, accountId) {
  return request(`/api/admin/v1/accounts/${encodeURIComponent(accountId)}/sessions`, { authToken })
}

export function revokeAccountAll(authToken, accountId) {
  return request(`/api/admin/v1/accounts/${encodeURIComponent(accountId)}/revoke-all`, {
    method: 'POST',
    authToken,
    idempotentKey: newRequestId('console-'),
  })
}

export function fetchRegistrationInvites(authToken, { status = '', cursor = '', limit = 20 } = {}) {
  const qs = buildQuery([
    ['status', status],
    ['cursor', cursor],
    ['limit', limit],
  ])
  return request(`/api/admin/v1/registration/invites${qs}`, { authToken })
}

export function issueRegistrationInvite(authToken, { maxUses = 1, ttlSeconds = 604800 } = {}) {
  return request('/api/admin/v1/registration/invites', {
    method: 'POST',
    authToken,
    idempotentKey: newRequestId('console-'),
    body: {
      max_uses: Number(maxUses),
      ttl_seconds: Number(ttlSeconds),
    },
  })
}

export function revokeRegistrationInvite(authToken, inviteId) {
  return request(`/api/admin/v1/registration/invites/${encodeURIComponent(inviteId)}`, {
    method: 'DELETE',
    authToken,
    idempotentKey: newRequestId('console-'),
  })
}
