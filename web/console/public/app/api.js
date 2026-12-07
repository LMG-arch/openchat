// openchat desktop web client API helper (all routes strictly aligned to routes.allowlist.yaml)
import { normalizeServerUrl } from './ux.js'

const API_VERSION = 'v1'
let currentServerBaseUrl = ''

export function getServerBaseUrl() {
  return currentServerBaseUrl
}

export function setServerBaseUrl(url) {
  currentServerBaseUrl = normalizeServerUrl(url || '')
  return currentServerBaseUrl
}

export function resolveApiUrl(path, overrideBaseUrl = currentServerBaseUrl) {
  const base = overrideBaseUrl ? normalizeServerUrl(overrideBaseUrl) : ''
  return base ? `${base}${path}` : path
}

export function newUuidV7() {
  const bytes = new Uint8Array(16)
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    crypto.getRandomValues(bytes)
  } else {
    for (let i = 0; i < 16; i++) bytes[i] = Math.floor(Math.random() * 256)
  }
  const ts = BigInt(Date.now())
  bytes[0] = Number((ts >> 40n) & 0xffn)
  bytes[1] = Number((ts >> 32n) & 0xffn)
  bytes[2] = Number((ts >> 24n) & 0xffn)
  bytes[3] = Number((ts >> 16n) & 0xffn)
  bytes[4] = Number((ts >> 8n) & 0xffn)
  bytes[5] = Number(ts & 0xffn)
  bytes[6] = (bytes[6] & 0x0f) | 0x70
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

export function newId(prefix = 'och') {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return `${prefix}-${crypto.randomUUID()}`
  }
  return `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

export class ApiError extends Error {
  constructor(status, code, message, retryAfterSeconds = null) {
    super(message || code || `HTTP ${status}`)
    this.status = status
    this.code = code || `HTTP-${status}`
    this.retryAfterSeconds = retryAfterSeconds
  }
}

async function rawRequest(path, { method = 'GET', token = null, body = undefined, rawBody = undefined, contentType = 'application/json; charset=utf-8', idempotencyKey = null, includeMeta = false, baseUrl = undefined } = {}) {
  const headers = {
    'X-Openchat-Api-Version': API_VERSION,
    'X-Openchat-Request-Id': newUuidV7(),
  }
  if (token) {
    headers['Authorization'] = `Bearer ${token}`
  }
  const upper = method.toUpperCase()
  if (upper === 'POST' || upper === 'PATCH' || upper === 'PUT' || upper === 'DELETE') {
    headers['X-Openchat-Idempotency-Key'] = idempotencyKey || newId('idem')
  }
  const init = { method: upper, headers }
  if (rawBody !== undefined) {
    headers['Content-Type'] = contentType
    init.body = rawBody
  } else if (body !== undefined) {
    headers['Content-Type'] = contentType
    init.body = JSON.stringify(body)
  }

  let res
  const targetUrl = resolveApiUrl(path, baseUrl === undefined ? currentServerBaseUrl : baseUrl)
  try {
    res = await fetch(targetUrl, init)
  } catch (err) {
    throw new ApiError(0, 'NETWORK', `无法连接到服务器：${err?.message || '网络异常'}`)
  }

  const text = await res.text()
  let parsed = null
  if (text) {
    try {
      parsed = JSON.parse(text)
    } catch {
      parsed = null
    }
  }

  if (!res.ok) {
    const errObj = parsed && parsed.error ? parsed.error : null
    const gatewayHint = !errObj && (res.status === 502 || res.status === 503 || res.status === 504)
      ? `网关暂时无法连接目标服务器（HTTP ${res.status}，若是公网穿透地址可能已过期，请在电脑端重新获取最新地址或改用局域网地址）`
      : ''
    throw new ApiError(
      res.status,
      errObj?.code || `HTTP-${res.status}`,
      errObj?.message || gatewayHint || text || `请求失败 (${res.status})`,
      errObj?.retry_after_seconds ?? null,
    )
  }
  if (parsed && parsed.error) {
    throw new ApiError(res.status, parsed.error.code, parsed.error.message, parsed.error.retry_after_seconds ?? null)
  }
  if (includeMeta) {
    return {
      data: parsed ? (parsed.data ?? null) : null,
      meta: parsed ? (parsed.meta ?? null) : null,
    }
  }
  return parsed ? parsed.data : null
}

export const desktopApi = {
  getMetadata() {
    return rawRequest('/api/server/v1/metadata')
  },
  probeServerMetadata(baseUrl) {
    const clean = normalizeServerUrl(baseUrl || '')
    return rawRequest('/api/server/v1/metadata', { baseUrl: clean })
  },
  register({ displayName, username, password, deviceId = 'pc-desktop-app' }) {
    return rawRequest('/api/app/v1/auth/registrations', {
      method: 'POST',
      body: {
        display_name: displayName,
        username,
        password,
        device_id: deviceId,
      },
    })
  },
  login({ username, password, deviceId = 'pc-desktop-app' }) {
    return rawRequest('/api/app/v1/auth/sessions', {
      method: 'POST',
      body: {
        username,
        password,
        device_id: deviceId,
      },
    })
  },
  getProfile(token) {
    return rawRequest('/api/app/v1/accounts/me/profile', { token })
  },
  updateProfile(token, {
    displayName,
    avatarMediaId,
    coverMediaId,
    signature,
    bio,
    gender,
    birthday,
    region,
    occupation,
    website,
    tags,
    expectedRowVersion,
  }) {
    const payload = {}
    if (displayName !== undefined) payload.display_name = displayName
    if (avatarMediaId !== undefined) payload.avatar_media_id = avatarMediaId
    if (coverMediaId !== undefined) payload.cover_media_id = coverMediaId
    if (signature !== undefined) payload.signature = signature
    if (bio !== undefined) payload.bio = bio
    if (gender !== undefined) payload.gender = gender
    if (birthday !== undefined) payload.birthday = birthday
    if (region !== undefined) payload.region = region
    if (occupation !== undefined) payload.occupation = occupation
    if (website !== undefined) payload.website = website
    if (tags !== undefined) payload.tags = tags
    if (expectedRowVersion !== undefined && expectedRowVersion !== null) {
      payload.expected_row_version = expectedRowVersion
    }
    return rawRequest('/api/app/v1/accounts/me/profile', {
      method: 'PATCH',
      token,
      body: payload,
    })
  },
  getAccountStatus(token) {
    return rawRequest('/api/app/v1/accounts/status', { token })
  },
  updateAccountStatus(token, status) {
    return rawRequest('/api/app/v1/accounts/status', {
      method: 'PATCH',
      token,
      body: { status },
    })
  },
  sendRelationRequest(token, { recipientAccountId, message = '' }) {
    const body = { recipient_account_id: recipientAccountId }
    if (message && message.trim()) body.message = message.trim()
    return rawRequest('/api/app/v1/relations/requests', {
      method: 'POST',
      token,
      body,
    })
  },
  acceptRelationRequest(token, requestId) {
    return rawRequest(`/api/app/v1/relations/requests/${encodeURIComponent(requestId)}/acceptance`, {
      method: 'POST',
      token,
      body: {},
    })
  },
  listRelations(token) {
    return rawRequest('/api/app/v1/relations', { token })
  },
  listRelationRequests(token) {
    return rawRequest('/api/app/v1/relations/requests', { token })
  },
  listConversations(token, limit = 50) {
    return rawRequest(`/api/app/v1/conversations?limit=${limit}`, { token })
  },
  getConversationMessages(token, conversationId, limit = 50, cursor = null) {
    const qs = new URLSearchParams({ limit: String(limit) })
    if (cursor) qs.set('cursor', cursor)
    return rawRequest(`/api/app/v1/conversations/${encodeURIComponent(conversationId)}/messages?${qs.toString()}`, { token })
  },
  getConversationMessagesPage(token, conversationId, { limit = 30, cursor = null } = {}) {
    const qs = new URLSearchParams({ limit: String(limit) })
    if (cursor) qs.set('cursor', cursor)
    return rawRequest(`/api/app/v1/conversations/${encodeURIComponent(conversationId)}/messages?${qs.toString()}`, { token, includeMeta: true })
  },
  searchMessages(token, { q, cursor = null, limit = 30 }) {
    const qs = new URLSearchParams({ q: String(q || ''), limit: String(limit) })
    if (cursor) qs.set('cursor', cursor)
    return rawRequest(`/api/app/v1/messages/search?${qs.toString()}`, { token })
  },
  sendDirectMessage(token, { toAccountId, content = null, mediaId = null, quotedMessageId = null }) {
    const body = { to_account_id: toAccountId }
    if (content) body.content = content
    if (mediaId) body.media_id = mediaId
    if (quotedMessageId) body.quoted_message_id = quotedMessageId
    return rawRequest('/api/app/v1/messages', {
      method: 'POST',
      token,
      body,
    })
  },
  forwardDirectMessage(token, { toAccountId, forwardFromMessageId }) {
    return rawRequest('/api/app/v1/messages', {
      method: 'POST',
      token,
      body: {
        to_account_id: toAccountId,
        forward_from_message_id: forwardFromMessageId,
      },
    })
  },
  sendConversationMessage(token, conversationId, { content = null, mediaId = null, quotedMessageId = null }) {
    const body = {}
    if (content) body.content = content
    if (mediaId) body.media_id = mediaId
    if (quotedMessageId) body.quoted_message_id = quotedMessageId
    return rawRequest(`/api/app/v1/conversations/${encodeURIComponent(conversationId)}/messages`, {
      method: 'POST',
      token,
      body,
    })
  },
  forwardConversationMessage(token, conversationId, forwardFromMessageId) {
    return rawRequest(`/api/app/v1/conversations/${encodeURIComponent(conversationId)}/messages`, {
      method: 'POST',
      token,
      body: {
        forward_from_message_id: forwardFromMessageId,
      },
    })
  },
  markRead(token, conversationId, lastReadSeq) {
    return rawRequest(`/api/app/v1/conversations/${encodeURIComponent(conversationId)}/read_position`, {
      method: 'PATCH',
      token,
      body: { last_read_seq: lastReadSeq },
    })
  },
  recallMessage(token, messageId) {
    return rawRequest(`/api/app/v1/messages/${encodeURIComponent(messageId)}`, {
      method: 'DELETE',
      token,
    })
  },
  deleteMessageForSelf(token, messageId) {
    return rawRequest(`/api/app/v1/messages/${encodeURIComponent(messageId)}/self_view`, {
      method: 'DELETE',
      token,
    })
  },
  listGroups(token) {
    return rawRequest('/api/app/v1/groups', { token })
  },
  createGroup(token, { name, memberAccountIds = [] }) {
    return rawRequest('/api/app/v1/groups', {
      method: 'POST',
      token,
      body: {
        name,
        member_account_ids: memberAccountIds,
      },
    })
  },
  getGroupMembers(token, conversationId) {
    return rawRequest(`/api/app/v1/groups/${encodeURIComponent(conversationId)}/members`, { token })
  },
  inviteGroupMember(token, conversationId, accountId) {
    return rawRequest(`/api/app/v1/groups/${encodeURIComponent(conversationId)}/invites`, {
      method: 'POST',
      token,
      body: { account_id: accountId },
    })
  },
  acceptGroupInvite(token, conversationId, accountId) {
    return rawRequest(`/api/app/v1/groups/${encodeURIComponent(conversationId)}/invites/accept`, {
      method: 'POST',
      token,
      body: { account_id: accountId },
    })
  },
  leaveGroup(token, conversationId) {
    return rawRequest(`/api/app/v1/groups/${encodeURIComponent(conversationId)}/leave`, {
      method: 'POST',
      token,
      body: {},
    })
  },
  renameGroup(token, conversationId, name) {
    return rawRequest(`/api/app/v1/groups/${encodeURIComponent(conversationId)}`, {
      method: 'PATCH',
      token,
      body: { name },
    })
  },
  dissolveGroup(token, conversationId) {
    return rawRequest(`/api/app/v1/groups/${encodeURIComponent(conversationId)}`, {
      method: 'DELETE',
      token,
    })
  },
  changeGroupMemberRole(token, conversationId, accountId, role) {
    return rawRequest(`/api/app/v1/groups/${encodeURIComponent(conversationId)}/members/${encodeURIComponent(accountId)}/role`, {
      method: 'PATCH',
      token,
      body: { role },
    })
  },
  removeGroupMember(token, conversationId, accountId) {
    return rawRequest(`/api/app/v1/groups/${encodeURIComponent(conversationId)}/members/${encodeURIComponent(accountId)}`, {
      method: 'DELETE',
      token,
    })
  },
  async uploadVoice(token, wavBytes, durationMs) {
    const bytes = wavBytes instanceof Uint8Array ? wavBytes : new Uint8Array(wavBytes)
    const baseKey = newId('voice')
    const created = await rawRequest('/api/app/v1/media/uploads', {
      method: 'POST',
      token,
      idempotencyKey: baseKey,
      body: {
        media_type: 'voice',
        format: 'wav',
        byte_size: bytes.byteLength,
        duration_ms: Math.max(100, Math.round(durationMs || 1000)),
      },
    })
    return rawRequest(`/api/app/v1/media/uploads/${encodeURIComponent(created.media_id)}/content`, {
      method: 'POST',
      token,
      idempotencyKey: `${baseKey}:content`,
      rawBody: bytes,
      contentType: 'application/octet-stream',
    })
  },
  getMediaMeta(token, mediaId) {
    return rawRequest(`/api/app/v1/media/${encodeURIComponent(mediaId)}`, { token })
  },
  async uploadImage(token, file) {
    const prepared = await prepareImageFile(file)
    const baseKey = newId('media')
    const created = await rawRequest('/api/app/v1/media/uploads', {
      method: 'POST',
      token,
      idempotencyKey: baseKey,
      body: {
        media_type: 'image',
        format: prepared.format,
        byte_size: prepared.bytes.byteLength,
        width: prepared.width,
        height: prepared.height,
      },
    })
    return rawRequest(`/api/app/v1/media/uploads/${encodeURIComponent(created.media_id)}/content`, {
      method: 'POST',
      token,
      idempotencyKey: `${baseKey}:content`,
      rawBody: prepared.bytes,
      contentType: 'application/octet-stream',
    })
  },
  async fetchMediaBlobUrl(token, mediaId) {
    const res = await fetch(resolveApiUrl(`/api/app/v1/media/${encodeURIComponent(mediaId)}/content`), {
      method: 'GET',
      headers: {
        'X-Openchat-Api-Version': API_VERSION,
        'X-Openchat-Request-Id': newUuidV7(),
        'Authorization': `Bearer ${token}`,
      },
    })
    if (!res.ok) {
      throw new ApiError(res.status, `HTTP-${res.status}`, '媒体加载失败')
    }
    const blob = await res.blob()
    return URL.createObjectURL(blob)
  },
  listMoments(token, limit = 30) {
    return rawRequest(`/api/app/v1/moments?limit=${limit}`, { token })
  },
  listMomentsPage(token, { limit = 20, cursor = null } = {}) {
    const qs = new URLSearchParams({ limit: String(limit) })
    if (cursor) qs.set('cursor', cursor)
    return rawRequest(`/api/app/v1/moments?${qs.toString()}`, { token, includeMeta: true })
  },
  listAccountMoments(token, accountId, { limit = 20, cursor = null } = {}) {
    const qs = new URLSearchParams({ limit: String(limit) })
    if (cursor) qs.set('cursor', cursor)
    return rawRequest(`/api/app/v1/accounts/${encodeURIComponent(accountId)}/moments?${qs.toString()}`, { token, includeMeta: true })
  },
  publishMoment(token, { content, mediaIds = [], scope = 'all_contacts', targetAccountIds = [] }) {
    const audience = { scope }
    if (scope === 'specified') {
      audience.target_account_ids = targetAccountIds
    }
    const body = {
      content,
      media_ids: mediaIds,
      audience,
    }
    return rawRequest('/api/app/v1/moments', {
      method: 'POST',
      token,
      body,
    })
  },
  deleteMoment(token, momentId) {
    return rawRequest(`/api/app/v1/moments/${encodeURIComponent(momentId)}`, {
      method: 'DELETE',
      token,
    })
  },
  likeMoment(token, momentId) {
    return rawRequest('/api/app/v1/interactions/likes', {
      method: 'POST',
      token,
      body: { moment_id: momentId },
    })
  },
  unlikeMoment(token, momentId) {
    return rawRequest(`/api/app/v1/interactions/likes/${encodeURIComponent(momentId)}`, {
      method: 'DELETE',
      token,
    })
  },
  commentMoment(token, { momentId, content }) {
    return rawRequest('/api/app/v1/interactions/comments', {
      method: 'POST',
      token,
      body: { moment_id: momentId, content },
    })
  },
  deleteComment(token, commentId) {
    return rawRequest(`/api/app/v1/interactions/comments/${encodeURIComponent(commentId)}`, {
      method: 'DELETE',
      token,
    })
  },
  listBlocks(token) {
    return rawRequest('/api/app/v1/interactions/blocks', { token })
  },
  blockAccount(token, accountId) {
    return rawRequest('/api/app/v1/interactions/blocks', {
      method: 'POST',
      token,
      body: { account_id: accountId },
    })
  },
  unblockAccount(token, accountId) {
    return rawRequest(`/api/app/v1/interactions/blocks/${encodeURIComponent(accountId)}`, {
      method: 'DELETE',
      token,
    })
  },
  getMomentDraft(token) {
    return rawRequest('/api/app/v1/moment_drafts', { token })
  },
  saveMomentDraft(token, { content = '', mediaIds = [] }) {
    return rawRequest('/api/app/v1/moment_drafts', {
      method: 'POST',
      token,
      body: {
        content,
        media_ids: mediaIds,
      },
    })
  },
  deleteMomentDraft(token) {
    return rawRequest('/api/app/v1/moment_drafts', {
      method: 'DELETE',
      token,
    })
  },
  updateMomentAudience(token, momentId, scope, targetAccountIds = []) {
    const body = { scope }
    if (scope === 'specified') {
      body.target_account_ids = targetAccountIds
    }
    return rawRequest(`/api/app/v1/moments/${encodeURIComponent(momentId)}/audience`, {
      method: 'PATCH',
      token,
      body,
    })
  },
  submitReport(token, { resourceType, resourceId, reasonCode, reasonDetail = '', conversationId = null }) {
    const body = {
      resource_type: resourceType,
      resource_id: resourceId,
      reason_code: reasonCode,
    }
    if (reasonDetail && reasonDetail.trim()) body.reason_detail = reasonDetail.trim()
    if (conversationId) body.conversation_id = conversationId
    return rawRequest('/api/app/v1/reports', {
      method: 'POST',
      token,
      body,
    })
  },
  listReports(token, limit = 30) {
    return rawRequest(`/api/app/v1/reports?limit=${limit}`, { token })
  },
  withdrawReport(token, reportId) {
    return rawRequest(`/api/app/v1/reports/${encodeURIComponent(reportId)}`, {
      method: 'DELETE',
      token,
    })
  },
  getAccountDeletion(token) {
    return rawRequest('/api/app/v1/accounts/deletion', { token })
  },
  issueDeletionConfirmation(token) {
    return rawRequest('/api/app/v1/accounts/deletion/confirmation', {
      method: 'POST',
      token,
      body: {},
    })
  },
  requestAccountDeletion(token, confirmationToken) {
    return rawRequest('/api/app/v1/accounts/deletion', {
      method: 'POST',
      token,
      body: { confirmation_token: confirmationToken },
    })
  },
  cancelAccountDeletion(token) {
    return rawRequest('/api/app/v1/accounts/deletion', {
      method: 'DELETE',
      token,
    })
  },
  syncChanges(token, { cursor = null, limit = 50 } = {}) {
    const qs = new URLSearchParams({ limit: String(limit) })
    if (cursor !== null && cursor !== undefined && cursor !== '') {
      qs.set('cursor', String(cursor))
    }
    return rawRequest(`/api/app/v1/sync?${qs.toString()}`, { token, includeMeta: true })
  },
  deleteMedia(token, mediaId) {
    return rawRequest(`/api/app/v1/media/${encodeURIComponent(mediaId)}`, {
      method: 'DELETE',
      token,
    })
  },
  getMoment(token, momentId) {
    return rawRequest(`/api/app/v1/moments/${encodeURIComponent(momentId)}`, { token })
  },
  getGroup(token, conversationId) {
    return rawRequest(`/api/app/v1/groups/${encodeURIComponent(conversationId)}`, { token })
  },
  listPushTokens(token) {
    return rawRequest('/api/app/v1/accounts/me/push_tokens', { token })
  },
  registerPushToken(token, { pushToken, platform = 'web', provider = 'fcm', deviceId = 'pc-desktop-app' }) {
    const body = {
      token: pushToken,
      platform,
      provider,
    }
    if (deviceId && deviceId.trim()) {
      body.device_id = deviceId.trim()
    }
    return rawRequest('/api/app/v1/accounts/me/push_tokens', {
      method: 'POST',
      token,
      body,
    })
  },
  revokePushToken(token, tokenId) {
    return rawRequest(`/api/app/v1/accounts/me/push_tokens/${encodeURIComponent(tokenId)}`, {
      method: 'DELETE',
      token,
    })
  },
  listAgentCredentials(token) {
    return rawRequest('/api/app/v1/accounts/me/agent_credentials', { token })
  },
  issueAgentCredential(token, { ttlSeconds = 2592000, permissionSet = null } = {}) {
    const body = { ttl_seconds: Number(ttlSeconds) }
    if (Array.isArray(permissionSet) && permissionSet.length > 0) {
      body.permission_set = permissionSet
    }
    return rawRequest('/api/app/v1/accounts/me/agent_credentials', {
      method: 'POST',
      token,
      body,
    })
  },
  revokeAgentCredential(token, credentialId) {
    return rawRequest(`/api/app/v1/accounts/me/agent_credentials/${encodeURIComponent(credentialId)}`, {
      method: 'DELETE',
      token,
    })
  },
}

async function prepareImageFile(file) {
  const mime = (file.type || '').toLowerCase()
  const rawBuffer = await file.arrayBuffer()
  const bytes = new Uint8Array(rawBuffer)
  const format = detectFormatByMagic(bytes) || (
    mime.includes('png') ? 'png' : mime.includes('webp') ? 'webp' : 'jpeg'
  )

  const dims = await readImageDimensions(file)
  if (dims.width > 0 && dims.height > 0 && ['jpeg', 'png', 'webp'].includes(format) && detectFormatByMagic(bytes)) {
    return { format, bytes, width: dims.width, height: dims.height }
  }

  // Fallback re-encode as PNG through canvas so server magic check & dimensions always match
  const imgUrl = URL.createObjectURL(file)
  try {
    const img = await loadHtmlImage(imgUrl)
    const width = Math.max(1, img.naturalWidth || 128)
    const height = Math.max(1, img.naturalHeight || 128)
    const canvas = document.createElement('canvas')
    canvas.width = width
    canvas.height = height
    const ctx = canvas.getContext('2d')
    ctx.drawImage(img, 0, 0, width, height)
    const pngBlob = await new Promise((resolve) => canvas.toBlob(resolve, 'image/png'))
    const pngBytes = new Uint8Array(await pngBlob.arrayBuffer())
    return { format: 'png', bytes: pngBytes, width, height }
  } finally {
    URL.revokeObjectURL(imgUrl)
  }
}

function detectFormatByMagic(bytes) {
  if (bytes.length >= 8 && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47) {
    return 'png'
  }
  if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    return 'jpeg'
  }
  if (
    bytes.length >= 12 &&
    bytes[0] === 0x52 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x46 &&
    bytes[8] === 0x57 && bytes[9] === 0x45 && bytes[10] === 0x42 && bytes[11] === 0x50
  ) {
    return 'webp'
  }
  return null
}

async function readImageDimensions(file) {
  const url = URL.createObjectURL(file)
  try {
    const img = await loadHtmlImage(url)
    return { width: img.naturalWidth || 0, height: img.naturalHeight || 0 }
  } catch {
    return { width: 0, height: 0 }
  } finally {
    URL.revokeObjectURL(url)
  }
}

function loadHtmlImage(src) {
  return new Promise((resolve, reject) => {
    const img = new Image()
    img.onload = () => resolve(img)
    img.onerror = reject
    img.src = src
  })
}
