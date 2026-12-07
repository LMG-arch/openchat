import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

import { desktopApi, getServerBaseUrl, newUuidV7, setServerBaseUrl } from '../public/app/api.js'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const ALLOWLIST_PATH = path.resolve(__dirname, '../../../contracts/routes.allowlist.yaml')

function loadAllowlistRoutes() {
  const raw = fs.readFileSync(ALLOWLIST_PATH, 'utf8')
  const routes = []
  let current = null
  for (const line of raw.split(/\r?\n/)) {
    const mStart = /^\s*-\s+method:\s*(\S+)/.exec(line)
    if (mStart) {
      if (current) routes.push(current)
      current = { method: mStart[1].toUpperCase(), path: '', surface: '', idempotent: false }
      continue
    }
    if (!current) continue
    const mPath = /^\s+path:\s*(\S+)/.exec(line)
    if (mPath) current.path = mPath[1]
    const mSurface = /^\s+surface:\s*(\S+)/.exec(line)
    if (mSurface) current.surface = mSurface[1]
    const mIdem = /^\s+idempotent:\s*(true|false)/.exec(line)
    if (mIdem) current.idempotent = mIdem[1] === 'true'
  }
  if (current) routes.push(current)
  return routes
}

function matchAllowlistRoute(routes, method, pathname) {
  const segs = pathname.split('/').filter(Boolean)
  return routes.find((r) => {
    if (r.method !== method.toUpperCase()) return false
    const tSegs = r.path.split('/').filter(Boolean)
    if (tSegs.length !== segs.length) return false
    return tSegs.every((t, idx) => (t.startsWith('{') && t.endsWith('}')) || t === segs[idx])
  })
}

const UUID = '01950000-0000-7000-8000-000000000001'
const TOKEN = 'test-access-token'

const METHOD_INVOCATIONS = {
  getMetadata: () => desktopApi.getMetadata(),
  probeServerMetadata: () => desktopApi.probeServerMetadata('http://127.0.0.1:18117'),
  register: () => desktopApi.register({ displayName: 'Alice', username: 'alice', password: 'password123' }),
  login: () => desktopApi.login({ username: 'alice', password: 'password123' }),
  getProfile: () => desktopApi.getProfile(TOKEN),
  updateProfile: () => desktopApi.updateProfile(TOKEN, { displayName: 'Alice2' }),
  getAccountStatus: () => desktopApi.getAccountStatus(TOKEN),
  updateAccountStatus: () => desktopApi.updateAccountStatus(TOKEN, 'online'),
  sendRelationRequest: () => desktopApi.sendRelationRequest(TOKEN, { recipientAccountId: UUID, message: 'hi' }),
  acceptRelationRequest: () => desktopApi.acceptRelationRequest(TOKEN, UUID),
  listRelations: () => desktopApi.listRelations(TOKEN),
  listRelationRequests: () => desktopApi.listRelationRequests(TOKEN),
  listConversations: () => desktopApi.listConversations(TOKEN, 20),
  getConversationMessages: () => desktopApi.getConversationMessages(TOKEN, UUID, 20),
  getConversationMessagesPage: () => desktopApi.getConversationMessagesPage(TOKEN, UUID, { limit: 20 }),
  searchMessages: () => desktopApi.searchMessages(TOKEN, { q: 'hello' }),
  sendDirectMessage: () => desktopApi.sendDirectMessage(TOKEN, { toAccountId: UUID, content: 'hi' }),
  forwardDirectMessage: () => desktopApi.forwardDirectMessage(TOKEN, { toAccountId: UUID, forwardFromMessageId: UUID }),
  sendConversationMessage: () => desktopApi.sendConversationMessage(TOKEN, UUID, { content: 'hi' }),
  forwardConversationMessage: () => desktopApi.forwardConversationMessage(TOKEN, UUID, UUID),
  markRead: () => desktopApi.markRead(TOKEN, UUID, 1),
  recallMessage: () => desktopApi.recallMessage(TOKEN, UUID),
  deleteMessageForSelf: () => desktopApi.deleteMessageForSelf(TOKEN, UUID),
  listGroups: () => desktopApi.listGroups(TOKEN),
  createGroup: () => desktopApi.createGroup(TOKEN, { name: 'Team', memberAccountIds: [UUID] }),
  getGroupMembers: () => desktopApi.getGroupMembers(TOKEN, UUID),
  inviteGroupMember: () => desktopApi.inviteGroupMember(TOKEN, UUID, UUID),
  acceptGroupInvite: () => desktopApi.acceptGroupInvite(TOKEN, UUID, UUID),
  leaveGroup: () => desktopApi.leaveGroup(TOKEN, UUID),
  renameGroup: () => desktopApi.renameGroup(TOKEN, UUID, 'NewTeam'),
  dissolveGroup: () => desktopApi.dissolveGroup(TOKEN, UUID),
  changeGroupMemberRole: () => desktopApi.changeGroupMemberRole(TOKEN, UUID, UUID, 'admin'),
  removeGroupMember: () => desktopApi.removeGroupMember(TOKEN, UUID, UUID),
  uploadVoice: () => desktopApi.uploadVoice(TOKEN, new Uint8Array(64), 1000),
  getMediaMeta: () => desktopApi.getMediaMeta(TOKEN, UUID),
  uploadImage: () => {
    // 最小合法 PNG 魔数头（配合 stub Image 与 URL.createObjectURL）
    const pngBytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0])
    const fakeFile = { type: 'image/png', async arrayBuffer() { return pngBytes.buffer } }
    return desktopApi.uploadImage(TOKEN, fakeFile)
  },
  fetchMediaBlobUrl: () => desktopApi.fetchMediaBlobUrl(TOKEN, UUID),
  listMoments: () => desktopApi.listMoments(TOKEN, 20),
  listMomentsPage: () => desktopApi.listMomentsPage(TOKEN, { limit: 20 }),
  listAccountMoments: () => desktopApi.listAccountMoments(TOKEN, UUID, { limit: 20 }),
  publishMoment: () => desktopApi.publishMoment(TOKEN, { content: 'hello moment' }),
  deleteMoment: () => desktopApi.deleteMoment(TOKEN, UUID),
  likeMoment: () => desktopApi.likeMoment(TOKEN, UUID),
  unlikeMoment: () => desktopApi.unlikeMoment(TOKEN, UUID),
  commentMoment: () => desktopApi.commentMoment(TOKEN, { momentId: UUID, content: 'nice' }),
  deleteComment: () => desktopApi.deleteComment(TOKEN, UUID),
  listBlocks: () => desktopApi.listBlocks(TOKEN),
  blockAccount: () => desktopApi.blockAccount(TOKEN, UUID),
  unblockAccount: () => desktopApi.unblockAccount(TOKEN, UUID),
  getMomentDraft: () => desktopApi.getMomentDraft(TOKEN),
  saveMomentDraft: () => desktopApi.saveMomentDraft(TOKEN, { content: 'draft' }),
  deleteMomentDraft: () => desktopApi.deleteMomentDraft(TOKEN),
  updateMomentAudience: () => desktopApi.updateMomentAudience(TOKEN, UUID, 'all_contacts'),
  submitReport: () => desktopApi.submitReport(TOKEN, { resourceType: 'message', resourceId: UUID, reasonCode: 'spam' }),
  listReports: () => desktopApi.listReports(TOKEN, 20),
  withdrawReport: () => desktopApi.withdrawReport(TOKEN, UUID),
  getAccountDeletion: () => desktopApi.getAccountDeletion(TOKEN),
  issueDeletionConfirmation: () => desktopApi.issueDeletionConfirmation(TOKEN),
  requestAccountDeletion: () => desktopApi.requestAccountDeletion(TOKEN, 'conf-token'),
  cancelAccountDeletion: () => desktopApi.cancelAccountDeletion(TOKEN),
  syncChanges: () => desktopApi.syncChanges(TOKEN, { limit: 50 }),
  deleteMedia: () => desktopApi.deleteMedia(TOKEN, UUID),
  getMoment: () => desktopApi.getMoment(TOKEN, UUID),
  getGroup: () => desktopApi.getGroup(TOKEN, UUID),
  listPushTokens: () => desktopApi.listPushTokens(TOKEN),
  registerPushToken: () => desktopApi.registerPushToken(TOKEN, { pushToken: 'tok-xyz' }),
  revokePushToken: () => desktopApi.revokePushToken(TOKEN, UUID),
  listAgentCredentials: () => desktopApi.listAgentCredentials(TOKEN),
  issueAgentCredential: () => desktopApi.issueAgentCredential(TOKEN, { ttlSeconds: 86400 }),
  revokeAgentCredential: () => desktopApi.revokeAgentCredential(TOKEN, UUID),
}

test('newUuidV7 符合 RFC 9562 UUID v7 规范', () => {
  const id = newUuidV7()
  assert.match(id, /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
})

test('desktopApi 全部方法与 contracts/routes.allowlist.yaml 逐条匹配且覆盖 61/61 App 路由', async () => {
  const routes = loadAllowlistRoutes()
  const appAndServerRoutes = routes.filter((r) => r.surface === 'app' || r.surface === 'server')
  assert.ok(appAndServerRoutes.length >= 62, `期望至少 62 条 app+server 路由，实际 ${appAndServerRoutes.length}`)

  // 封闭检查：desktopApi 任何新增方法必须纳入契约一致性测试
  const exportedMethods = Object.keys(desktopApi).sort()
  const testedMethods = Object.keys(METHOD_INVOCATIONS).sort()
  assert.deepEqual(exportedMethods, testedMethods, 'desktopApi 导出方法集与契约测试用例集不一致')

  const calls = []
  const origFetch = globalThis.fetch
  const origImage = globalThis.Image
  const origCreateObjectURL = URL.createObjectURL
  const origRevokeObjectURL = URL.revokeObjectURL

  globalThis.fetch = async (url, init = {}) => {
    calls.push({ url: String(url), method: (init.method || 'GET').toUpperCase(), headers: init.headers || {} })
    return {
      ok: true,
      status: 200,
      async text() {
        return JSON.stringify({ data: { media_id: UUID }, meta: {}, error: null })
      },
      async blob() {
        return new Blob([new Uint8Array([1, 2, 3])])
      },
    }
  }
  globalThis.Image = class FakeImage {
    set src(_val) {
      this.naturalWidth = 64
      this.naturalHeight = 64
      queueMicrotask(() => this.onload?.())
    }
  }
  URL.createObjectURL = () => 'blob:mock'
  URL.revokeObjectURL = () => {}

  const hitKeys = new Set()
  try {
    for (const [name, invoke] of Object.entries(METHOD_INVOCATIONS)) {
      const before = calls.length
      await invoke()
      const emitted = calls.slice(before)
      assert.ok(emitted.length >= 1, `方法 desktopApi.${name} 未发出任何请求`)

      for (const req of emitted) {
        const pathname = req.url.startsWith('http://') || req.url.startsWith('https://')
          ? new URL(req.url).pathname
          : req.url.split('?')[0]
        const matched = matchAllowlistRoute(appAndServerRoutes, req.method, pathname)
        assert.ok(
          matched,
          `desktopApi.${name} 调用了未在 routes.allowlist.yaml 登记的路由：${req.method} ${pathname}`,
        )
        hitKeys.add(`${matched.method} ${matched.path}`)

        // 统一协议头核查
        assert.equal(req.headers['X-Openchat-Api-Version'], 'v1', `${name} 缺少 X-Openchat-Api-Version: v1`)
        assert.match(
          String(req.headers['X-Openchat-Request-Id'] || ''),
          /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/,
          `${name} 的 X-Openchat-Request-Id 必须为 UUID v7`,
        )
        if (matched.idempotent) {
          assert.ok(
            String(req.headers['X-Openchat-Idempotency-Key'] || '').length > 0,
            `${name} 对应写路由 ${matched.method} ${matched.path} 必须携带 X-Openchat-Idempotency-Key`,
          )
        }
      }
    }
  } finally {
    globalThis.fetch = origFetch
    if (origImage === undefined) delete globalThis.Image
    else globalThis.Image = origImage
    URL.createObjectURL = origCreateObjectURL
    URL.revokeObjectURL = origRevokeObjectURL
  }

  // 验证 61 条 app 路由 + 1 条 server metadata 路由全部被覆盖
  const missing = appAndServerRoutes
    .map((r) => `${r.method} ${r.path}`)
    .filter((k) => !hitKeys.has(k))
  assert.deepEqual(missing, [], `以下已登记 App/Server 路由未被 desktopApi 覆盖：${missing.join(', ')}`)
})

test('setServerBaseUrl 与 probeServerMetadata 正确路由至指定服务器地址且不污染默认状态', async () => {
  const seenUrls = []
  const origFetch = globalThis.fetch
  globalThis.fetch = async (url) => {
    seenUrls.push(String(url))
    return {
      ok: true,
      status: 200,
      async text() {
        return JSON.stringify({ data: { display_name: '远端星语服' }, meta: {}, error: null })
      },
    }
  }
  try {
    setServerBaseUrl('http://127.0.0.1:18117/')
    assert.equal(getServerBaseUrl(), 'http://127.0.0.1:18117')
    await desktopApi.getMetadata()
    assert.equal(seenUrls[0], 'http://127.0.0.1:18117/api/server/v1/metadata')

    await desktopApi.probeServerMetadata('http://192.168.1.9:17650/console/app/')
    assert.equal(seenUrls[1], 'http://192.168.1.9:17650/api/server/v1/metadata')
  } finally {
    setServerBaseUrl('')
    globalThis.fetch = origFetch
  }
  assert.equal(getServerBaseUrl(), '')
})

test('502/503/504 网关异常且无星语错误体时返回可理解中文提示', async () => {
  const origFetch = globalThis.fetch
  globalThis.fetch = async () => ({
    ok: false,
    status: 502,
    async text() {
      return ''
    },
  })
  try {
    await assert.rejects(
      () => desktopApi.getMetadata(),
      (err) => {
        assert.equal(err.status, 502)
        assert.match(err.message, /HTTP 502/)
        assert.match(err.message, /穿透/)
        return true
      },
    )
  } finally {
    globalThis.fetch = origFetch
  }
})
