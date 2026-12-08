import { desktopApi, setServerBaseUrl } from '/console/app/api.js'
import {
  EMOJI_GROUPS,
  ICONS,
  LOCAL_SERVER_KEY,
  loadUserPrefs,
  saveUserPrefs,
  normalizeServerUrl,
  loadSavedServers,
  saveSavedServers,
  filterAccountsByServer,
  serverScopedPrefsKey,
  buildServerConsoleUrl,
  avatarStyleFor,
  hashPin,
  parseWavDurationMs,
  createVoiceRecorder,
  showContextMenu,
  hideContextMenu,
  openImageLightbox,
  notifyDesktop,
  playNotificationChime,
  openAvatarCropperModal,
  downloadTextFile,
  estimateAccountStorageBytes,
  formatDateDivider,
  escapeHtml,
  linkifyEscapedText,
  renderSafeRichText,
  formatFileSize,
  formatGenderLabel,
  deriveAgeAndZodiac,
  sanitizeExternalUrl,
  collectMomentActivityAlerts,
  isMobileViewport,
  resolveMobileChatPaneMode,
} from '/console/app/ux.js'

const ACCOUNTS_KEY = 'openchat.desktop.accounts.v1'
const ACTIVE_KEY = 'openchat.desktop.active_id'
const SERVER_ACTIVE_MAP_KEY = 'openchat.desktop.server_active_accounts.v1'
const SERVERS_KEY = 'openchat.desktop.servers.v1'
const ACTIVE_SERVER_KEY = 'openchat.desktop.active_server'
const THEME_KEY = 'openchat.desktop.theme'
const SKIN_KEY = 'openchat.desktop.skin'
const DISMISSED_ANN_KEY = 'openchat.desktop.dismissed_announcement'

const initialSavedServers = loadSavedServers()
const storedActiveServerKey = localStorage.getItem(ACTIVE_SERVER_KEY) || LOCAL_SERVER_KEY
const initialServerObj = initialSavedServers.find((s) => s.key === storedActiveServerKey) || initialSavedServers[0]
const initialServerKey = initialServerObj?.key || LOCAL_SERVER_KEY
setServerBaseUrl(initialServerObj?.baseUrl || '')

const SKIN_OPTIONS = [
  { id: 'emerald', label: '翡翠青', color: '#13987f' },
  { id: 'simple', label: '极简素雅', color: '#3a4048' },
  { id: 'indigo', label: '星语靛蓝', color: '#4f46e5' },
]

const state = {
  metadata: null,
  servers: initialSavedServers,
  activeServerKey: initialServerKey,
  dismissedAnnouncement: localStorage.getItem(DISMISSED_ANN_KEY) || '',
  pollMetaTick: 0,
  accounts: loadAccounts(),
  activeAccountId: localStorage.getItem(ACTIVE_KEY) || '',
  theme: localStorage.getItem(THEME_KEY) || 'light',
  skin: localStorage.getItem(SKIN_KEY) || 'emerald',
  prefs: loadUserPrefs(serverScopedPrefsKey(localStorage.getItem(ACTIVE_KEY) || '', initialServerKey)),
  authTab: 'login',
  nav: 'chats',
  conversations: [],
  convFilter: '',
  selectedConvId: '',
  pendingDirectPeerId: '',
  mobileChatOpen: false,
  messages: [],
  msgNextCursor: null,
  msgHasMore: false,
  preserveChatScroll: false,
  multiSelectMode: false,
  selectedMsgIds: new Set(),
  showChatDrawer: false,
  showScrollBottom: false,
  quotingMessage: null,
  showEmojiPicker: false,
  showQuickReply: false,
  emojiTab: 0,
  showAvatarMenu: false,
  locked: false,
  flashMessageId: '',
  recalledDrafts: {},
  voiceRecorder: null,
  voiceRecSeconds: 0,
  voiceRecTimer: null,
  voiceTranscriptions: {},
  groupMembersByConv: {},
  mentionQuery: null,
  relations: [],
  contactSearch: '',
  relationRequests: [],
  groups: [],
  selectedGroupId: '',
  groupMembers: [],
  moments: [],
  momentNextCursor: null,
  momentHasMore: false,
  momentComposeText: '',
  momentScope: 'all_contacts',
  momentSpecIds: [],
  momentDraft: null,
  momentUnreadCount: 0,
  momentUnreadAlerts: [],
  momentHistoryAlerts: [],
  momentCommentDrafts: {},
  pageScrollPositions: {},
  lastRenderedNav: '',
  blocks: [],
  reports: [],
  pushTokens: [],
  agentCredentials: [],
  latestIssuedAgentCredential: null,
  lastSyncInfo: null,
  accountDeletion: null,
  deletionConfirmation: null,
  profile: null,
  accountStatus: null,
  profileTab: 'moments',
  myHomeMoments: [],
  settingsTab: 'account',
  lastSentRequest: null,
  momentUploadIds: [],
  mediaUrls: {},
  pollTimer: null,
  pollFailCount: 0,
  offline: false,
  busy: false,
}

applyTheme(resolveEffectiveTheme(), false)
applySkin(resolveEffectiveSkin(), false)
applyFontSize(resolveEffectiveFontSize(), false)

function getClientConfig() {
  const raw = state.metadata?.client_config || {}
  const fallbackTitle = state.metadata?.display_name || '星语 openchat 桌面端'
  return {
    site_title: raw.site_title || fallbackTitle,
    login_subtitle: raw.login_subtitle || '本地自托管 · 真人 / Agent 协同社交工作台',
    welcome_message: raw.welcome_message || '从左侧选择一段对话，或直接发起新的私聊与群聊协作。',
    registration_notice: raw.registration_notice || '',
    announcement_enabled: Boolean(raw.announcement_enabled),
    announcement_text: String(raw.announcement_text || ''),
    announcement_level: raw.announcement_level || 'info',
    default_skin: raw.default_skin || 'emerald',
    default_theme: raw.default_theme || 'light',
    show_moments: raw.show_moments !== false,
    show_groups: raw.show_groups !== false,
    allow_image_upload: raw.allow_image_upload !== false,
    allow_voice_upload: raw.allow_voice_upload !== false,
    show_console_entry: raw.show_console_entry !== false,
    maintenance_mode: Boolean(raw.maintenance_mode),
    maintenance_message: String(raw.maintenance_message || ''),
    allow_registration: raw.allow_registration !== false,
    show_contacts: raw.show_contacts !== false,
    show_quick_replies: raw.show_quick_replies !== false,
    show_stickers: raw.show_stickers !== false,
    allow_message_export: raw.allow_message_export !== false,
    default_font_size: raw.default_font_size === 'small' || raw.default_font_size === 'large' ? raw.default_font_size : 'normal',
    custom_footer_text: String(raw.custom_footer_text || ''),
    preset_quick_replies: Array.isArray(raw.preset_quick_replies) ? raw.preset_quick_replies.map((x) => String(x)).filter(Boolean) : [],
  }
}

function resolveEffectiveTheme() {
  const manual = localStorage.getItem(THEME_KEY)
  if (manual === 'light' || manual === 'dark') return manual
  return getClientConfig().default_theme === 'dark' ? 'dark' : 'light'
}

function resolveEffectiveSkin() {
  const prefSkin = state.prefs?.skin
  if (prefSkin === 'emerald' || prefSkin === 'simple' || prefSkin === 'indigo') return prefSkin
  const manual = localStorage.getItem(SKIN_KEY)
  if (manual === 'emerald' || manual === 'simple' || manual === 'indigo') return manual
  const srv = getClientConfig().default_skin
  return srv === 'simple' || srv === 'indigo' ? srv : 'emerald'
}

function resolveEffectiveFontSize() {
  const pref = state.prefs?.fontSize
  if (pref === 'small' || pref === 'normal' || pref === 'large') return pref
  return getClientConfig().default_font_size
}

function applyServerClientConfig() {
  const cfg = getClientConfig()
  applyTheme(resolveEffectiveTheme(), false)
  applySkin(resolveEffectiveSkin(), false)
  applyFontSize(resolveEffectiveFontSize(), false)
  if (!cfg.allow_registration && state.authTab === 'register') {
    state.authTab = 'login'
  }
  if (!cfg.show_contacts && state.nav === 'contacts') {
    state.nav = 'chats'
  }
  if (!cfg.show_moments && state.nav === 'moments') {
    state.nav = 'chats'
  }
  if (!cfg.show_groups && state.nav === 'groups') {
    state.nav = 'chats'
  }
  if (!cfg.show_quick_replies) {
    state.showQuickReply = false
  }
  if (!cfg.show_stickers && state.emojiTab === 'stickers') {
    state.emojiTab = 0
  }
  syncWindowTitle()
}

function renderMaintenanceBanner() {
  const cfg = getClientConfig()
  if (!cfg.maintenance_mode) return ''
  const msg = cfg.maintenance_message.trim() || '系统正在进行例行维护升级，部分功能可能短暂受限。'
  return `
    <div class="site-maintenance-banner" id="site-maintenance-banner">
      <span class="site-maintenance-tag">维护模式</span>
      <span>${escapeHtml(msg)}</span>
    </div>
  `
}

function renderAnnouncementBanner() {
  const cfg = getClientConfig()
  const text = cfg.announcement_text.trim()
  if (!cfg.announcement_enabled || !text) return ''
  if (state.dismissedAnnouncement === text) return ''
  const lvl = cfg.announcement_level === 'warning' || cfg.announcement_level === 'success' ? cfg.announcement_level : 'info'
  const label = lvl === 'warning' ? '系统提醒' : lvl === 'success' ? '新动态' : '全站公告'
  return `
    <div class="site-announcement-banner level-${lvl}" id="site-announcement-banner">
      <div class="site-announcement-main">
        <span class="site-announcement-tag">${label}</span>
        <span>${escapeHtml(text)}</span>
      </div>
      <button type="button" class="site-announcement-close" id="btn-dismiss-announcement" title="暂时关闭本条公告">✕</button>
    </div>
  `
}

function loadAccounts() {
  try {
    const raw = localStorage.getItem(ACCOUNTS_KEY)
    const list = raw ? JSON.parse(raw) : []
    return Array.isArray(list) ? list : []
  } catch {
    return []
  }
}

function loadServerActiveMap() {
  try {
    const raw = localStorage.getItem(SERVER_ACTIVE_MAP_KEY)
    const obj = raw ? JSON.parse(raw) : {}
    return obj && typeof obj === 'object' ? obj : {}
  } catch {
    return {}
  }
}

function getActiveAccountIdForServer(serverKey) {
  const map = loadServerActiveMap()
  const key = serverKey || LOCAL_SERVER_KEY
  return typeof map[key] === 'string' ? map[key] : ''
}

function saveAccounts() {
  localStorage.setItem(ACCOUNTS_KEY, JSON.stringify(state.accounts))
  const srvKey = activeServer().key
  const map = loadServerActiveMap()
  if (state.activeAccountId) {
    localStorage.setItem(ACTIVE_KEY, state.activeAccountId)
    if (activeServerAccounts().some((a) => a.account_id === state.activeAccountId)) {
      map[srvKey] = state.activeAccountId
      localStorage.setItem(SERVER_ACTIVE_MAP_KEY, JSON.stringify(map))
    }
  } else {
    localStorage.removeItem(ACTIVE_KEY)
    delete map[srvKey]
    localStorage.setItem(SERVER_ACTIVE_MAP_KEY, JSON.stringify(map))
  }
}

function activeServer() {
  return state.servers.find((s) => s.key === state.activeServerKey) || state.servers[0] || {
    key: LOCAL_SERVER_KEY,
    name: '当前托管服务器',
    baseUrl: '',
    isDefault: true,
  }
}

function activeServerDisplayAddress(srv = activeServer()) {
  if (!srv || srv.key === LOCAL_SERVER_KEY || !srv.baseUrl) {
    return typeof window !== 'undefined' && window.location ? window.location.origin : '当前访问地址'
  }
  return srv.baseUrl
}

function activeServerAccounts() {
  return filterAccountsByServer(state.accounts, activeServer().key)
}

function currentPrefsKey(accountId) {
  return serverScopedPrefsKey(accountId, activeServer().key)
}

function revokeAllMediaUrls() {
  Object.values(state.mediaUrls || {}).forEach((u) => {
    try { URL.revokeObjectURL(u) } catch {}
  })
  state.mediaUrls = {}
}

function currentAccount() {
  return activeServerAccounts().find((a) => a.account_id === state.activeAccountId) || null
}

function upsertAccount(entry) {
  const srvKey = activeServer().key
  const scopedEntry = { ...entry, server_key: srvKey }
  const idx = state.accounts.findIndex(
    (a) => (a.server_key || LOCAL_SERVER_KEY) === srvKey && a.account_id === scopedEntry.account_id,
  )
  if (idx >= 0) {
    state.accounts[idx] = { ...state.accounts[idx], ...scopedEntry }
  } else {
    state.accounts.unshift(scopedEntry)
  }
  state.activeAccountId = scopedEntry.account_id
  state.prefs = loadUserPrefs(currentPrefsKey(scopedEntry.account_id))
  applySkin(resolveEffectiveSkin(), false)
  applyFontSize(resolveEffectiveFontSize(), false)
  saveAccounts()
}

function persistPrefs() {
  const acc = currentAccount()
  if (acc) saveUserPrefs(currentPrefsKey(acc.account_id), state.prefs)
}

function applyTheme(theme, persist = false) {
  state.theme = theme === 'dark' ? 'dark' : 'light'
  if (persist) localStorage.setItem(THEME_KEY, state.theme)
  if (state.theme === 'dark') {
    document.documentElement.dataset.theme = 'dark'
  } else {
    delete document.documentElement.dataset.theme
  }
}

function applySkin(skin, persist = false) {
  const v = skin === 'simple' || skin === 'indigo' ? skin : 'emerald'
  state.skin = v
  if (persist) {
    if (state.prefs) state.prefs.skin = v
    localStorage.setItem(SKIN_KEY, v)
  }
  document.documentElement.dataset.skin = v
}

function applyFontSize(size, persist = true) {
  const v = size === 'small' || size === 'large' ? size : 'normal'
  if (persist && state.prefs) state.prefs.fontSize = v
  if (v === 'normal') {
    delete document.documentElement.dataset.font
  } else {
    document.documentElement.dataset.font = v
  }
}

function syncWindowTitle() {
  const siteTitle = getClientConfig().site_title
  const acc = currentAccount()
  if (!acc) {
    document.title = siteTitle
    return
  }
  const unreadTotal = state.conversations.reduce((sum, c) => sum + (c.unread_count || 0), 0)
  const totalAlerts = unreadTotal + (state.momentUnreadCount || 0)
  document.title = totalAlerts > 0 ? `(${totalAlerts}) ${siteTitle}` : siteTitle
}

// escapeHtml 由 /console/app/ux.js 统一提供，确保单测与渲染路径使用唯一转义实现。

function highlightKeyword(text, kw) {
  const src = String(text ?? '')
  const q = String(kw ?? '').trim()
  if (!q) return escapeHtml(src)
  const lowerSrc = src.toLowerCase()
  const lowerQ = q.toLowerCase()
  let out = ''
  let pos = 0
  while (pos < src.length) {
    const hit = lowerSrc.indexOf(lowerQ, pos)
    if (hit < 0) {
      out += escapeHtml(src.slice(pos))
      break
    }
    out += escapeHtml(src.slice(pos, hit))
    out += `<mark class="hl">${escapeHtml(src.slice(hit, hit + q.length))}</mark>`
    pos = hit + q.length
  }
  return out
}

function showToast(msg, kind = 'info', durationMs = 3200) {
  const el = document.getElementById('toast')
  if (!el) return
  el.textContent = msg
  el.className = `toast ${kind}`
  clearTimeout(el._timer)
  el._timer = setTimeout(() => {
    el.className = 'toast hidden'
  }, durationMs)
}

function cancelVoiceRecording() {
  if (state.voiceRecTimer) {
    clearInterval(state.voiceRecTimer)
    state.voiceRecTimer = null
  }
  if (state.voiceRecorder) {
    try { state.voiceRecorder.cancel() } catch {}
    state.voiceRecorder = null
  }
  state.voiceRecSeconds = 0
}

function resetSessionWorkspaceState() {
  cancelVoiceRecording()
  hideContextMenu()
  state.conversations = []
  state.convFilter = ''
  state.selectedConvId = ''
  state.pendingDirectPeerId = ''
  state.mobileChatOpen = false
  state.messages = []
  state.msgNextCursor = null
  state.msgHasMore = false
  state.preserveChatScroll = false
  state.multiSelectMode = false
  state.selectedMsgIds = new Set()
  state.showChatDrawer = false
  state.showScrollBottom = false
  state.quotingMessage = null
  state.showEmojiPicker = false
  state.showQuickReply = false
  state.showAvatarMenu = false
  state.locked = false
  state.flashMessageId = ''
  state.recalledDrafts = {}
  state.mentionQuery = null
  state.voiceTranscriptions = {}
  state.groupMembersByConv = {}
  state.relations = []
  state.contactSearch = ''
  state.relationRequests = []
  state.groups = []
  state.selectedGroupId = ''
  state.groupMembers = []
  state.moments = []
  state.momentNextCursor = null
  state.momentHasMore = false
  state.momentComposeText = ''
  state.momentScope = 'all_contacts'
  state.momentSpecIds = []
  state.momentDraft = null
  state.momentUnreadCount = 0
  state.momentUnreadAlerts = []
  state.momentHistoryAlerts = []
  state.momentCommentDrafts = {}
  state.pageScrollPositions = {}
  state.lastRenderedNav = ''
  state.blocks = []
  state.reports = []
  state.pushTokens = []
  state.agentCredentials = []
  state.latestIssuedAgentCredential = null
  state.lastSyncInfo = null
  state.accountDeletion = null
  state.deletionConfirmation = null
  state.profile = null
  state.accountStatus = null
  state.profileTab = 'moments'
  state.myHomeMoments = []
  state.settingsTab = 'account'
  state.lastSentRequest = null
  state.momentUploadIds = []
  state.pollFailCount = 0
  state.offline = false
  syncWindowTitle()
}

function handleError(err, fallback = '操作失败') {
  const msg = err?.message || fallback
  showToast(err?.code ? `[${err.code}] ${msg}` : msg, 'error')
  if (err && (err.code === 'OCH-2001' || err.code === 'OCH-2002' || err.code === 'OCH-2003' || err.code === 'OCH-2004')) {
    const acc = currentAccount()
    if (acc) {
      const srvKey = activeServer().key
      state.accounts = state.accounts.filter(
        (a) => !((a.server_key || LOCAL_SERVER_KEY) === srvKey && a.account_id === acc.account_id),
      )
      state.activeAccountId = activeServerAccounts()[0]?.account_id || ''
      state.prefs = loadUserPrefs(currentPrefsKey(state.activeAccountId))
      applySkin(resolveEffectiveSkin(), false)
      applyFontSize(resolveEffectiveFontSize(), false)
      saveAccounts()
      stopPolling()
      resetSessionWorkspaceState()
      render()
    }
  }
}

async function copyText(value, label = '内容') {
  try {
    await navigator.clipboard.writeText(value)
    showToast(`已复制${label}`, 'success')
  } catch {
    showToast(`请手动复制：${value}`, 'info')
  }
}

function formatTime(iso) {
  if (!iso) return ''
  try {
    const d = new Date(iso)
    if (Number.isNaN(d.getTime())) return ''
    return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
  } catch {
    return ''
  }
}

function displayNameForAccount(accountId) {
  if (!accountId) return '未知'
  const acc = currentAccount()
  if (acc && acc.account_id === accountId) return state.profile?.display_name || acc.display_name || '我'
  const localRemark = state.prefs?.contactRemarks?.[accountId]
  if (localRemark) return localRemark
  const rel = state.relations.find((r) => r.other_account_id === accountId)
  if (rel) return rel.remark || rel.other_display_name || shortAccountId(accountId, rel.other_account_no)
  return shortAccountId(accountId)
}

function shortAccountId(accountId, explicitNo = null) {
  if (explicitNo && String(explicitNo).trim()) return String(explicitNo).trim()
  if (!accountId) return ''
  const acc = currentAccount()
  if (acc && acc.account_id === accountId) {
    if (state.profile?.account_no) return String(state.profile.account_no)
    if (acc.account_no) return String(acc.account_no)
  }
  const rel = state.relations.find((r) => r.other_account_id === accountId)
  if (rel?.other_account_no) return String(rel.other_account_no)
  const req = state.relationRequests.find((r) => r.requester_account_id === accountId || r.recipient_account_id === accountId)
  if (req) {
    if (req.requester_account_id === accountId && req.requester_account_no) return String(req.requester_account_no)
    if (req.recipient_account_id === accountId && req.recipient_account_no) return String(req.recipient_account_no)
  }
  return String(accountId).slice(0, 8)
}

function avatarMediaIdForAccount(accountId) {
  if (!accountId) return ''
  const acc = currentAccount()
  if (acc && acc.account_id === accountId) return state.profile?.avatar_media_id || ''
  const rel = state.relations.find((r) => r.other_account_id === accountId)
  return rel?.other_avatar_media_id || ''
}

function formatDateTimeFull(iso) {
  if (!iso) return ''
  try {
    const d = new Date(iso)
    if (Number.isNaN(d.getTime())) return ''
    const pad = (n) => String(n).padStart(2, '0')
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
  } catch {
    return ''
  }
}

async function openDirectChatWithPeer(peerId) {
  const acc = currentAccount()
  if (!acc || !peerId) return
  state.nav = 'chats'
  state.showAvatarMenu = false
  state.showChatDrawer = false
  state.quotingMessage = null
  state.showEmojiPicker = false
  state.showQuickReply = false
  state.multiSelectMode = false
  state.selectedMsgIds = new Set()
  // 若本地尚未加载过最新会话列表，先查现有列表；若未命中再静默刷新一次会话列表确认是否已存在私聊
  let existing = state.conversations.find(
    (c) => c.type === 'direct' && (c.counterpart_account_id === peerId || c.peer_account_id === peerId),
  )
  if (!existing) {
    try {
      const convPage = await desktopApi.listConversations(acc.access_token)
      if (Array.isArray(convPage?.items)) state.conversations = convPage.items
      existing = state.conversations.find(
        (c) => c.type === 'direct' && (c.counterpart_account_id === peerId || c.peer_account_id === peerId),
      )
    } catch {
      // 忽略网络抖动，直接按新私聊页打开
    }
  }
  if (existing) {
    state.pendingDirectPeerId = ''
    await selectConversation(existing.conversation_id)
  } else {
    state.selectedConvId = ''
    state.pendingDirectPeerId = peerId
    state.mobileChatOpen = true
    state.messages = []
    state.msgHasMore = false
    state.msgNextCursor = null
    render()
  }
  setTimeout(() => document.getElementById('chat-input')?.focus(), 30)
}

async function dispatchChatPayload({ content = null, mediaId = null, quotedMessageId = null }) {
  const acc = currentAccount()
  if (!acc) return null
  if (state.selectedConvId) {
    const payload = {}
    if (content !== null) payload.content = content
    if (mediaId !== null) payload.mediaId = mediaId
    if (quotedMessageId) payload.quotedMessageId = quotedMessageId
    const sent = await desktopApi.sendConversationMessage(acc.access_token, state.selectedConvId, payload)
    await selectConversation(state.selectedConvId)
    return sent
  }
  if (state.pendingDirectPeerId) {
    const peerId = state.pendingDirectPeerId
    const payload = { toAccountId: peerId }
    if (content !== null) payload.content = content
    if (mediaId !== null) payload.mediaId = mediaId
    const sent = await desktopApi.sendDirectMessage(acc.access_token, payload)
    state.pendingDirectPeerId = ''
    const convPage = await desktopApi.listConversations(acc.access_token).catch(() => null)
    if (Array.isArray(convPage?.items)) state.conversations = convPage.items
    const nextConvId = sent?.conversation_id
      || state.conversations.find((c) => c.type === 'direct' && (c.counterpart_account_id === peerId || c.peer_account_id === peerId))?.conversation_id
      || ''
    if (nextConvId) {
      await selectConversation(nextConvId)
    } else {
      render()
    }
    return sent
  }
  return null
}

function conversationTitle(conv) {
  if (!conv) return '会话'
  if (conv.type === 'group') {
    const g = state.groups.find((x) => x.conversation_id === conv.conversation_id)
    return g ? `群聊：${g.name}` : `群聊 (${conv.conversation_id.slice(0, 6)})`
  }
  const peerId = conv.counterpart_account_id || conv.peer_account_id || ''
  const localRemark = peerId ? state.prefs?.contactRemarks?.[peerId] : ''
  return localRemark || conv.peer_display_name || (peerId ? displayNameForAccount(peerId) : '私聊')
}

function getReadSeq(conv) {
  if (!conv) return 0
  if (typeof conv.read_position === 'number') return conv.read_position
  if (conv.read_position && typeof conv.read_position === 'object') {
    return Number(conv.read_position.last_read_seq ?? conv.read_position.server_seq ?? 0)
  }
  return 0
}

function messageBrief(m) {
  if (!m) return ''
  if (m.status === 'recalled') return '已撤回'
  if (m.media) return m.media.media_type === 'voice' ? '[语音消息]' : '[图片消息]'
  return String(m.content || '').slice(0, 60)
}

function renderAvatarHtml({ seed, label, mediaId = '', size = '' }) {
  const cls = size ? `avatar-circle ${size}` : 'avatar-circle'
  const initial = String(label || seed || 'O').trim().slice(0, 1).toUpperCase() || 'O'
  const bg = avatarStyleFor(seed || label)
  if (mediaId) {
    return `<span class="${cls}" style="${bg}"><img data-media-id="${escapeHtml(mediaId)}" alt="" /></span>`
  }
  return `<span class="${cls}" style="${bg}">${escapeHtml(initial)}</span>`
}

function renderRolePillHtml(role) {
  if (role === 'owner') return '<span class="role-pill owner">群主</span>'
  if (role === 'admin') return '<span class="role-pill admin">管理员</span>'
  return '<span class="role-pill">成员</span>'
}

function closeModal() {
  const modal = document.getElementById('modal-root')
  if (!modal) return
  modal.classList.add('hidden')
  modal.innerHTML = ''
}

function openModal(html, bindFn) {
  const modal = document.getElementById('modal-root')
  if (!modal) return
  modal.innerHTML = `<div class="modal-card">${html}</div>`
  modal.classList.remove('hidden')
  modal.onclick = (e) => {
    if (e.target === modal) closeModal()
  }
  if (bindFn) bindFn(modal)
}

async function ensureMediaUrl(mediaId) {
  if (!mediaId) return null
  if (state.mediaUrls[mediaId]) return state.mediaUrls[mediaId]
  const acc = currentAccount()
  if (!acc) return null
  const url = await desktopApi.fetchMediaBlobUrl(acc.access_token, mediaId)
  state.mediaUrls[mediaId] = url
  return url
}

function hydrateImages() {
  document.querySelectorAll('img[data-media-id]').forEach((img) => {
    const mid = img.getAttribute('data-media-id')
    if (!mid) return
    ensureMediaUrl(mid)
      .then((url) => {
        if (url) img.src = url
      })
      .catch(() => {})
  })
  document.querySelectorAll('audio[data-media-id]').forEach((aud) => {
    const mid = aud.getAttribute('data-media-id')
    if (!mid || aud.src) return
    ensureMediaUrl(mid)
      .then((url) => {
        if (url) aud.src = url
      })
      .catch(() => {})
  })
}

function isAudioPlaying() {
  return Array.from(document.querySelectorAll('audio')).some((a) => !a.paused && !a.ended)
}

function updateRailBadgesInPlace() {
  const acc = currentAccount()
  if (!acc) return
  const unreadTotal = state.conversations.reduce((sum, c) => sum + (c.unread_count || 0), 0)
  const pendingCount = state.relationRequests.filter((r) => r.recipient_account_id === acc.account_id).length
  const setBadge = (navName, count) => {
    const btn = document.querySelector(`.rail-btn[data-nav="${navName}"]`)
    if (!btn) return
    let badge = btn.querySelector('.rail-badge')
    if (count > 0) {
      if (!badge) {
        badge = document.createElement('span')
        badge.className = 'rail-badge'
        btn.appendChild(badge)
      }
      badge.textContent = String(count)
    } else if (badge) {
      badge.remove()
    }
  }
  setBadge('chats', unreadTotal)
  setBadge('contacts', pendingCount)
  setBadge('moments', state.momentUnreadCount || 0)
  syncWindowTitle()
}

function resolveMomentActorName(accountId, fallbackName = '') {
  const remark = (state.prefs?.contactRemarks?.[accountId] || '').trim()
  if (remark) return remark
  if (fallbackName && fallbackName.trim()) return fallbackName.trim()
  return displayNameForAccount(accountId)
}

function mergeMomentsById(primary, secondary) {
  const map = new Map()
  for (const m of primary || []) {
    if (m?.moment_id) map.set(m.moment_id, m)
  }
  for (const m of secondary || []) {
    if (m?.moment_id && !map.has(m.moment_id)) map.set(m.moment_id, m)
  }
  return Array.from(map.values())
}

function markMomentsActivitySeen(items) {
  const acc = currentAccount()
  if (!acc) return
  const sourceMoments = Array.isArray(items) && items.length > 0
    ? mergeMomentsById(items, state.myHomeMoments)
    : mergeMomentsById(state.moments, state.myHomeMoments)
  const prev = state.prefs.seenMomentActivity || { initialized: false, likeKeys: [], commentIds: [] }
  const collected = collectMomentActivityAlerts({
    moments: sourceMoments,
    myAccountId: acc.account_id,
    seenActivity: prev,
    resolveActorName: resolveMomentActorName,
  })
  const mergedLikes = Array.from(new Set([...(prev.likeKeys || []), ...collected.allMomentLikeKeys])).slice(-400)
  const mergedCmts = Array.from(new Set([...(prev.commentIds || []), ...collected.allMomentCommentIds])).slice(-400)
  state.prefs.seenMomentActivity = { initialized: true, version: 2, likeKeys: mergedLikes, commentIds: mergedCmts }
  state.momentUnreadCount = 0
  state.momentUnreadAlerts = []
  state.momentHistoryAlerts = collected.allHistory.map((item) => ({ ...item, unread: false }))
  if (state._notifiedMomentKeys) {
    for (const k of [...collected.activeLikeKeys, ...collected.activeCommentIds]) {
      state._notifiedMomentKeys.add(k)
    }
  }
  persistPrefs()
  updateRailBadgesInPlace()
}

function processMomentNotifications(items, { allowNotify = true } = {}) {
  const acc = currentAccount()
  if (!acc || !Array.isArray(items)) return { changed: false, newCount: 0, justTriggered: false }
  const prev = state.prefs.seenMomentActivity
  const hadInitialized = Boolean(prev?.initialized)
  const collected = collectMomentActivityAlerts({
    moments: items,
    myAccountId: acc.account_id,
    seenActivity: prev,
    resolveActorName: resolveMomentActorName,
  })

  if (!hadInitialized) {
    // 首次登录时，将超过 24 小时的历史互动记入已读基线；最近 24 小时的他人赞/评保留为未读提醒
    const unreadKeySet = new Set(collected.unreadAlerts.map((a) => a.key || a.id))
    state.prefs.seenMomentActivity = {
      initialized: true,
      version: 2,
      likeKeys: collected.allMomentLikeKeys.filter((k) => !unreadKeySet.has(k)).slice(-400),
      commentIds: collected.allMomentCommentIds.filter((c) => !unreadKeySet.has(c)).slice(-400),
    }
    persistPrefs()
  }

  state.momentHistoryAlerts = collected.allHistory
  state.momentUnreadAlerts = collected.unreadAlerts
  state.momentUnreadCount = collected.unreadAlerts.length

  if (!state._notifiedMomentKeys) state._notifiedMomentKeys = new Set()
  // 移除已取消点赞的缓存 key，确保取消后再重新点赞能再次触发提醒
  const activeAlertKeys = new Set(collected.unreadAlerts.map((a) => a.key || a.id))
  const activeHistoryKeys = new Set(collected.allHistory.map((a) => a.key || a.id))
  for (const cachedKey of Array.from(state._notifiedMomentKeys)) {
    if (!activeHistoryKeys.has(cachedKey)) {
      state._notifiedMomentKeys.delete(cachedKey)
    }
  }

  let justTriggered = false
  if (allowNotify && collected.unreadAlerts.length > 0) {
    const freshAlerts = collected.unreadAlerts.filter((a) => !state._notifiedMomentKeys.has(a.key || a.id))
    if (freshAlerts.length > 0) {
      justTriggered = true
      freshAlerts.forEach((a) => state._notifiedMomentKeys.add(a.key || a.id))
      const topMsg = freshAlerts.length === 1 ? freshAlerts[0].text : `${freshAlerts[0].text} 等 ${freshAlerts.length} 条朋友圈互动`
      showToast(topMsg, 'info', 4500)
      if (state.prefs.soundEnabled !== false) playNotificationChime()
      if (state.prefs.desktopNotify) notifyDesktop('朋友圈新互动', topMsg)
    }
  }
  updateRailBadgesInPlace()
  return {
    changed: activeAlertKeys.size > 0,
    newCount: collected.unreadAlerts.length,
    justTriggered,
  }
}

function momentsSignature(list) {
  return (list || []).map((m) => {
    const likesSig = (Array.isArray(m.likes) ? m.likes : []).map((l) => l.account_id).join(',')
    const cmtsSig = (Array.isArray(m.comments) ? m.comments : []).map((c) => c.comment_id).join(',')
    return `${m.moment_id}:${m.audience_scope}:${m.audience_version}:${likesSig}:${cmtsSig}`
  }).join('|')
}

function captureCurrentPageScroll() {
  const sc = document.querySelector('#content-area .page-scroll')
  if (sc && state.nav) {
    state.pageScrollPositions[state.nav] = sc.scrollTop
  }
  document.querySelectorAll('.mom-comment-input').forEach((el) => {
    const mid = el.getAttribute('data-mom-id')
    if (mid) state.momentCommentDrafts[mid] = el.value
  })
}

function stopPolling() {
  if (state.pollTimer) {
    clearInterval(state.pollTimer)
    state.pollTimer = null
  }
}

function startPolling() {
  stopPolling()
  state.pollTimer = setInterval(async () => {
    const acc = currentAccount()
    if (!acc || state.locked) return
    try {
      const [convPage, reqPage, momPage, myMomPage] = await Promise.all([
        desktopApi.listConversations(acc.access_token),
        desktopApi.listRelationRequests(acc.access_token),
        desktopApi.listMomentsPage(acc.access_token, { limit: 20 }).catch(() => null),
        desktopApi.listAccountMoments(acc.access_token, acc.account_id, { limit: 50 }).catch(() => null),
      ])
      const wasOffline = state.offline
      state.pollFailCount = 0
      state.offline = false

      let momentsChanged = false
      let momentAlertResult = { changed: false, newCount: 0, justTriggered: false }
      if (myMomPage?.data?.items) {
        state.myHomeMoments = myMomPage.data.items
      }
      if (momPage?.data?.items || myMomPage?.data?.items) {
        const latestMom = momPage?.data?.items || []
        const latestIds = new Set(latestMom.map((x) => x.moment_id))
        const olderKept = state.moments.filter((x) => !latestIds.has(x.moment_id))
        const mergedMom = [...latestMom, ...olderKept]
        momentsChanged = momentsSignature(mergedMom) !== momentsSignature(state.moments)
        state.moments = mergedMom
        const notifyPool = mergeMomentsById(latestMom, state.myHomeMoments)
        momentAlertResult = processMomentNotifications(notifyPool, { allowNotify: true })
        updateRailBadgesInPlace()
      }

      const prevReqs = state.relationRequests
      const nextReqs = reqPage?.items || []
      const reqSig = (list) => list.map((r) => `${r.request_id}:${r.status}`).join('|')
      const reqChanged = reqSig(nextReqs) !== reqSig(prevReqs)
      state.relationRequests = nextReqs

      const prevUnread = state.conversations.reduce((sum, c) => sum + (c.unread_count || 0), 0)
      state.conversations = convPage?.items || []
      const nextUnread = state.conversations.reduce((sum, c) => sum + (c.unread_count || 0), 0)

      if (nextUnread > prevUnread) {
        const latest = state.conversations.find((c) => (c.unread_count || 0) > 0)
        if (latest && !state.prefs.mutedConvs.includes(latest.conversation_id)) {
          if (state.prefs.soundEnabled !== false) playNotificationChime()
          if (state.prefs.desktopNotify) {
            notifyDesktop(conversationTitle(latest), latest.last_message_content || '收到新消息')
          }
        }
      }

      if (state.nav === 'chats' && state.selectedConvId) {
        const page = await desktopApi.getConversationMessagesPage(acc.access_token, state.selectedConvId, { limit: 30 })
        const latestItems = page?.data?.items || []
        const latestMap = new Map(latestItems.map((x) => [x.message_id, x]))
        // 合并保留已向前翻页的更早历史
        const olderKept = state.messages.filter((m) => !latestMap.has(m.message_id) && (m.server_seq ?? 0) < (latestItems[latestItems.length - 1]?.server_seq ?? Infinity))
        const nextMsgs = [...olderKept, ...latestItems].sort((a, b) => (a.server_seq ?? 0) - (b.server_seq ?? 0))
        const sig = (list) => list.map((x) => `${x.message_id}:${x.status}`).join('|')
        const activeConv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
        if (activeConv && (activeConv.last_seq ?? 0) > getReadSeq(activeConv)) {
          desktopApi.markRead(acc.access_token, activeConv.conversation_id, activeConv.last_seq).catch(() => {})
          activeConv.unread_count = 0
          activeConv.read_position = { ...(activeConv.read_position || {}), last_read_seq: activeConv.last_seq }
        }
        syncWindowTitle()
        if (sig(nextMsgs) !== sig(state.messages)) {
          state.messages = nextMsgs
          if (state.msgNextCursor === null && page?.meta?.has_more) {
            state.msgHasMore = true
            state.msgNextCursor = page.meta.next_cursor || null
          }
          if (isAudioPlaying()) {
            updateRailBadgesInPlace()
            return
          }
          renderPreservingFocus()
          return
        }
      }

      syncWindowTitle()
      if (isAudioPlaying() && !wasOffline) {
        updateRailBadgesInPlace()
        return
      }
      if (wasOffline || reqChanged) {
        if (reqChanged && state.nav === 'contacts') {
          const relList = await desktopApi.listRelations(acc.access_token)
          state.relations = relList?.items || []
        }
        renderPreservingFocus()
      } else if ((momentsChanged || momentAlertResult.justTriggered) && (state.nav === 'moments' || state.nav === 'profile')) {
        renderPreservingFocus()
      } else if (nextUnread !== prevUnread) {
        renderPreservingFocus()
      }
    } catch {
      state.pollFailCount += 1
      if (state.pollFailCount >= 2 && !state.offline) {
        state.offline = true
        renderPreservingFocus()
      }
    }
    state.pollMetaTick = (state.pollMetaTick || 0) + 1
    if (state.pollMetaTick % 6 === 0) {
      try {
        const nextMeta = await desktopApi.getMetadata()
        if (JSON.stringify(nextMeta?.client_config || null) !== JSON.stringify(state.metadata?.client_config || null)) {
          state.metadata = nextMeta
          applyServerClientConfig()
          if (!isAudioPlaying()) renderPreservingFocus()
        } else {
          state.metadata = nextMeta
        }
      } catch {
        // 元信息轮询失败不影响主聊天消息轮询
      }
    }
  }, 3500)
}

function renderPreservingFocus() {
  const active = document.activeElement
  const activeId = active?.id || ''
  const selStart = typeof active?.selectionStart === 'number' ? active.selectionStart : null
  const selEnd = typeof active?.selectionEnd === 'number' ? active.selectionEnd : null
  render()
  if (activeId) {
    const nextEl = document.getElementById(activeId)
    if (nextEl) {
      nextEl.focus()
      if (selStart !== null && typeof nextEl.setSelectionRange === 'function') {
        try { nextEl.setSelectionRange(selStart, selEnd ?? selStart) } catch {}
      }
    }
  }
}

async function loadInitialWorkspace() {
  const acc = currentAccount()
  if (!acc) return
  state.prefs = loadUserPrefs(currentPrefsKey(acc.account_id))
  applySkin(resolveEffectiveSkin(), false)
  applyFontSize(resolveEffectiveFontSize(), false)
  try {
    const [profile, status, relList, reqPage, convPage, groupPage, momPage, myMomPage] = await Promise.all([
      desktopApi.getProfile(acc.access_token),
      desktopApi.getAccountStatus(acc.access_token),
      desktopApi.listRelations(acc.access_token),
      desktopApi.listRelationRequests(acc.access_token),
      desktopApi.listConversations(acc.access_token),
      desktopApi.listGroups(acc.access_token),
      desktopApi.listMomentsPage(acc.access_token, { limit: 20 }).catch(() => null),
      desktopApi.listAccountMoments(acc.access_token, acc.account_id, { limit: 50 }).catch(() => null),
    ])
    state.profile = profile
    state.accountStatus = status
    state.relations = relList?.items || []
    state.relationRequests = reqPage?.items || []
    state.conversations = convPage?.items || []
    state.groups = groupPage?.items || []
    state.moments = momPage?.data?.items || []
    state.myHomeMoments = myMomPage?.data?.items || []
    state.momentHasMore = !!momPage?.meta?.has_more
    state.momentNextCursor = momPage?.meta?.next_cursor || null
    state._notifiedMomentKeys = new Set()
    const initNotifyPool = mergeMomentsById(state.moments, state.myHomeMoments)
    if (initNotifyPool.length > 0) {
      processMomentNotifications(initNotifyPool, { allowNotify: true })
    }
    if (profile?.display_name || profile?.username || profile?.account_no) {
      if (profile.display_name) acc.display_name = profile.display_name
      if (profile.username) acc.username = profile.username
      if (profile.account_no) acc.account_no = profile.account_no
      saveAccounts()
    }
    if (!state.selectedConvId && state.conversations.length > 0) {
      await selectConversation(state.conversations[0].conversation_id, false)
    }
    syncWindowTitle()
    startPolling()
  } catch (err) {
    handleError(err, '加载账号数据失败')
  }
}

async function selectConversation(conversationId, doRender = true, limit = 30) {
  const acc = currentAccount()
  if (!acc) return
  if (state.selectedConvId && state.selectedConvId !== conversationId) {
    state.quotingMessage = null
    state.showEmojiPicker = false
    state.mentionQuery = null
    state.multiSelectMode = false
    state.selectedMsgIds = new Set()
    state.showScrollBottom = false
  }
  state.pendingDirectPeerId = ''
  state.selectedConvId = conversationId
  if (doRender) {
    state.mobileChatOpen = true
  }
  try {
    const page = await desktopApi.getConversationMessagesPage(acc.access_token, conversationId, { limit })
    const items = page?.data?.items || []
    state.messages = [...items].sort((a, b) => (a.server_seq ?? 0) - (b.server_seq ?? 0))
    state.msgHasMore = !!page?.meta?.has_more
    state.msgNextCursor = page?.meta?.next_cursor || null

    const conv = state.conversations.find((c) => c.conversation_id === conversationId)
    if (conv && (conv.last_seq ?? 0) > getReadSeq(conv)) {
      await desktopApi.markRead(acc.access_token, conversationId, conv.last_seq).catch(() => {})
      conv.unread_count = 0
      conv.read_position = { ...(conv.read_position || {}), last_read_seq: conv.last_seq }
    }
    if (conv && conv.type === 'group' && !state.groupMembersByConv[conversationId]) {
      desktopApi.getGroupMembers(acc.access_token, conversationId)
        .then((res) => { state.groupMembersByConv[conversationId] = res?.items || [] })
        .catch(() => {})
    }
    syncWindowTitle()
  } catch (err) {
    handleError(err, '读取消息历史失败')
  }
  if (doRender) render()
}

async function loadOlderMessages() {
  const acc = currentAccount()
  if (!acc || !state.selectedConvId || !state.msgNextCursor) return
  try {
    const page = await desktopApi.getConversationMessagesPage(acc.access_token, state.selectedConvId, {
      limit: 30,
      cursor: state.msgNextCursor,
    })
    const older = page?.data?.items || []
    const existingIds = new Set(state.messages.map((m) => m.message_id))
    const merged = [...older.filter((m) => !existingIds.has(m.message_id)), ...state.messages]
      .sort((a, b) => (a.server_seq ?? 0) - (b.server_seq ?? 0))
    state.messages = merged
    state.msgHasMore = !!page?.meta?.has_more
    state.msgNextCursor = page?.meta?.next_cursor || null
    state.preserveChatScroll = true
    render()
  } catch (err) {
    handleError(err, '加载更早消息失败')
  }
}

async function refreshNavData(nav) {
  const acc = currentAccount()
  if (!acc) return
  try {
    if (nav === 'chats') {
      const [convPage, relList, groupPage] = await Promise.all([
        desktopApi.listConversations(acc.access_token),
        desktopApi.listRelations(acc.access_token),
        desktopApi.listGroups(acc.access_token),
      ])
      state.conversations = convPage?.items || []
      state.relations = relList?.items || []
      state.groups = groupPage?.items || []
      if (state.selectedConvId) {
        await selectConversation(state.selectedConvId, false)
      }
      syncWindowTitle()
    } else if (nav === 'contacts') {
      const [relList, reqPage] = await Promise.all([
        desktopApi.listRelations(acc.access_token),
        desktopApi.listRelationRequests(acc.access_token),
      ])
      state.relations = relList?.items || []
      state.relationRequests = reqPage?.items || []
    } else if (nav === 'groups') {
      const [groupPage, relList] = await Promise.all([
        desktopApi.listGroups(acc.access_token),
        desktopApi.listRelations(acc.access_token),
      ])
      state.groups = groupPage?.items || []
      state.relations = relList?.items || []
      if (state.selectedGroupId) {
        const memPage = await desktopApi.getGroupMembers(acc.access_token, state.selectedGroupId)
        state.groupMembers = memPage?.items || []
      }
    } else if (nav === 'moments') {
      const [momPage, myMomPage, draft] = await Promise.all([
        desktopApi.listMomentsPage(acc.access_token, { limit: 20 }),
        desktopApi.listAccountMoments(acc.access_token, acc.account_id, { limit: 50 }).catch(() => null),
        desktopApi.getMomentDraft(acc.access_token).catch(() => null),
      ])
      state.moments = momPage?.data?.items || []
      if (myMomPage?.data?.items) {
        state.myHomeMoments = myMomPage.data.items
      }
      state.momentHasMore = !!momPage?.meta?.has_more
      state.momentNextCursor = momPage?.meta?.next_cursor || null
      state.momentDraft = draft || null
      processMomentNotifications(mergeMomentsById(state.moments, state.myHomeMoments), { allowNotify: false })
    } else if (nav === 'profile') {
      const [profile, status, relList, myMomPage] = await Promise.all([
        desktopApi.getProfile(acc.access_token),
        desktopApi.getAccountStatus(acc.access_token),
        desktopApi.listRelations(acc.access_token),
        desktopApi.listAccountMoments(acc.access_token, acc.account_id, { limit: 20 }).catch(() => null),
      ])
      state.profile = profile
      state.accountStatus = status
      state.relations = relList?.items || []
      state.myHomeMoments = myMomPage?.data?.items || []
      if (profile?.display_name || profile?.username || profile?.account_no) {
        if (profile.display_name) acc.display_name = profile.display_name
        if (profile.username) acc.username = profile.username
        if (profile.account_no) acc.account_no = profile.account_no
        saveAccounts()
      }
    } else if (nav === 'settings') {
      const [profile, status, blkPage, rptPage, delView, pushPage, credPage] = await Promise.all([
        desktopApi.getProfile(acc.access_token),
        desktopApi.getAccountStatus(acc.access_token),
        desktopApi.listBlocks(acc.access_token),
        desktopApi.listReports(acc.access_token).catch(() => ({ items: [] })),
        desktopApi.getAccountDeletion(acc.access_token).catch(() => null),
        desktopApi.listPushTokens(acc.access_token).catch(() => ({ items: [] })),
        desktopApi.listAgentCredentials(acc.access_token).catch(() => ({ items: [] })),
      ])
      state.profile = profile
      if (profile?.display_name || profile?.username) {
        if (profile.display_name) acc.display_name = profile.display_name
        if (profile.username) acc.username = profile.username
        saveAccounts()
      }
      state.accountStatus = status
      state.blocks = blkPage?.items || []
      state.reports = rptPage?.items || []
      state.accountDeletion = delView || null
      state.pushTokens = pushPage?.items || []
      state.agentCredentials = credPage?.items || []
    }
  } catch (err) {
    handleError(err, '刷新数据失败')
  }
  render()
}

function renderAuthScreen() {
  const meta = state.metadata
  const cfg = getClientConfig()
  const srv = activeServer()
  const srvDisplayName = meta?.display_name || srv.name || '本机服务端'
  const srvAddr = activeServerDisplayAddress(srv)
  const consoleUrl = buildServerConsoleUrl(srv.baseUrl)
  const scopedAccounts = activeServerAccounts()
  const savedHtml = scopedAccounts.length > 0 ? `
    <div style="margin-bottom:16px;">
      <div style="font-size:12px;color:var(--text-secondary);margin-bottom:6px;font-weight:600;">该服务器已保存的账号（点击直接进入）：</div>
      <div class="row-flex">
        ${scopedAccounts.map((a) => `
          <button class="btn btn-sm saved-acc-btn" data-acc-id="${escapeHtml(a.account_id)}">
            ${escapeHtml(a.display_name || a.username)} (@${escapeHtml(a.username)})
          </button>
        `).join('')}
      </div>
    </div>
  ` : ''

  return `
    <div class="app-viewport">
      ${renderMaintenanceBanner()}
      ${renderAnnouncementBanner()}
      <div class="auth-shell">
        <div class="auth-card">
          <div class="brand-head">
            <img src="/console/app/icon.svg" alt="openchat" />
            <div>
              <h1 class="brand-title">${escapeHtml(cfg.site_title)}</h1>
              <p class="brand-sub">${escapeHtml(cfg.login_subtitle)}</p>
            </div>
            <button type="button" class="btn btn-icon" id="btn-auth-theme" title="切换浅色 / 深色" style="margin-left:auto;">
              ${state.theme === 'dark' ? ICONS.sun : ICONS.moon}
            </button>
          </div>

          <div class="server-pill" id="auth-server-pill">
            <div style="min-width:0;">
              <div>服务器：<strong>${escapeHtml(srvDisplayName)}</strong></div>
              <div style="font-size:11px;color:var(--text-muted);margin-top:2px;word-break:break-all;">${escapeHtml(srvAddr)}</div>
            </div>
            <div class="row-flex" style="gap:6px;flex-shrink:0;">
              <button type="button" class="btn btn-sm" id="btn-auth-switch-server">${ICONS.server} 切换服务器</button>
              ${cfg.show_console_entry ? `<a href="${escapeHtml(consoleUrl)}" id="btn-auth-open-console" class="btn btn-sm" style="color:var(--accent);text-decoration:none;font-weight:600;">控制中心 →</a>` : ''}
            </div>
          </div>

        ${savedHtml}

        <div class="tabs">
          <button class="tab-btn ${state.authTab === 'login' ? 'active' : ''}" id="tab-login">账号登录</button>
          ${cfg.allow_registration ? `<button class="tab-btn ${state.authTab === 'register' ? 'active' : ''}" id="tab-register">注册新账号</button>` : ''}
        </div>

        <form id="auth-form">
          ${state.authTab === 'register' && cfg.allow_registration ? `
            <div class="form-group">
              <label for="f-display">昵称</label>
              <input id="f-display" type="text" placeholder="例如：Alice" required />
            </div>
          ` : ''}
          <div class="form-group">
            <label for="f-user">用户名</label>
            <input id="f-user" type="text" placeholder="英文或数字用户名" required />
          </div>
          <div class="form-group">
            <label for="f-pass">登录口令${state.authTab === 'register' && cfg.allow_registration ? '（至少 8 位）' : ''}</label>
            <input id="f-pass" type="password" placeholder="请输入密码" required />
          </div>
          <button id="btn-auth-submit" type="submit" class="btn btn-primary btn-block">
            ${state.authTab === 'register' && cfg.allow_registration ? '注册并进入桌面端' : '立即登录'}
          </button>
          ${state.authTab === 'register' && cfg.allow_registration && cfg.registration_notice ? `<div class="reg-notice-box">${escapeHtml(cfg.registration_notice)}</div>` : ''}
        </form>
        ${cfg.custom_footer_text.trim() ? `<div class="auth-custom-footer" id="auth-custom-footer">${escapeHtml(cfg.custom_footer_text.trim())}</div>` : ''}
        </div>
      </div>
    </div>
  `
}

function getSortedFilteredConversations() {
  const kw = state.convFilter.trim().toLowerCase()
  const pinnedSet = new Set(state.prefs.pinnedConvs || [])
  const list = state.conversations.filter((c) => {
    if (!kw) return true
    const title = conversationTitle(c).toLowerCase()
    const sub = String(c.last_message_content || '').toLowerCase()
    return title.includes(kw) || sub.includes(kw)
  })
  return [...list].sort((a, b) => {
    const ap = pinnedSet.has(a.conversation_id) ? 1 : 0
    const bp = pinnedSet.has(b.conversation_id) ? 1 : 0
    if (ap !== bp) return bp - ap
    return String(b.last_message_at || '').localeCompare(String(a.last_message_at || ''))
  })
}

function renderChatListPane() {
  const acc = currentAccount()
  const items = getSortedFilteredConversations()
  const pinnedSet = new Set(state.prefs.pinnedConvs || [])
  const mutedSet = new Set(state.prefs.mutedConvs || [])
  const drafts = state.prefs.chatDrafts || {}
  const listWidth = Math.max(236, Math.min(420, Number(state.prefs.listWidth || 292)))
  return `
    <div class="list-pane" id="chat-list-pane" style="width:${listWidth}px;">
      <div class="pane-header">
        <div>
          <h2 class="pane-title">消息会话</h2>
          ${acc ? `<div class="pane-account-meta" id="pane-current-account" title="当前登录账号">${escapeHtml(state.profile?.display_name || acc.display_name || acc.username || '当前用户')}${acc.username ? ` · @${escapeHtml(acc.username)}` : ''}</div>` : ''}
        </div>
        <div class="row-flex">
          <button class="btn btn-icon mobile-only-btn" id="btn-mobile-switch-server" title="切换服务器 / 控制中心">${ICONS.server}</button>
          <button class="btn btn-primary btn-sm" id="btn-new-dm">${ICONS.plus} 私聊</button>
          <button class="btn btn-icon" id="btn-quick-plus" title="快捷菜单（建群 / 加好友 / 搜索）">${ICONS.plus}</button>
        </div>
      </div>
      <div class="list-search-box">
        <input id="conv-search-input" type="text" value="${escapeHtml(state.convFilter)}" placeholder="筛选会话…" />
        <button class="btn btn-icon" id="btn-global-search" title="全局搜索历史消息 (Ctrl+K)">${ICONS.search}</button>
      </div>
      <div class="scroll-list">
        ${items.length === 0 ? `<div class="empty-state" style="padding:24px;">暂无匹配会话<br/><span style="font-size:12px;">点击上方「+ 私聊」或在通讯录中选择好友开始聊天</span></div>` : items.map((c) => {
          const isPinned = pinnedSet.has(c.conversation_id)
          const isMuted = mutedSet.has(c.conversation_id)
          const draftText = (drafts[c.conversation_id] || '').trim()
          const showDraft = draftText && c.conversation_id !== state.selectedConvId
          const title = conversationTitle(c)
          const peerId = c.type === 'group' ? c.conversation_id : (c.counterpart_account_id || c.peer_account_id || c.conversation_id)
          const avatarMediaId = c.type === 'group' ? '' : (c.peer_avatar_media_id || avatarMediaIdForAccount(peerId))
          return `
          <div class="list-item conv-item ${isPinned ? 'pinned' : ''} ${c.conversation_id === state.selectedConvId ? 'active' : ''}" data-conv-id="${escapeHtml(c.conversation_id)}">
            ${renderAvatarHtml({ seed: peerId, label: title, mediaId: avatarMediaId })}
            <div class="list-item-body">
              <div class="item-top">
                <span class="item-name">${isPinned ? '<span title="已置顶">📌</span> ' : ''}${escapeHtml(title)}</span>
                <span class="conv-flags">
                  ${isMuted ? '<span title="已免打扰">🔕</span>' : ''}
                  ${c.unread_count > 0 ? `<span class="badge">${c.unread_count}</span>` : `<span class="conv-time-text">${formatTime(c.last_message_at)}</span>`}
                </span>
              </div>
              <div class="item-sub">
                ${showDraft ? `<span class="conv-draft-tag">[草稿]</span>${escapeHtml(draftText)}` : escapeHtml(c.last_message_content || '暂无消息')}
              </div>
            </div>
          </div>
          `
        }).join('')}
      </div>
      <div class="resize-handle" id="list-resize-handle" title="拖动调整会话栏宽度"></div>
    </div>
  `
}

function renderMessageMediaHtml(m) {
  if (!m.media || m.status === 'recalled') return ''
  if (m.media.media_type === 'image') {
    return `<img class="chat-img" data-media-id="${escapeHtml(m.media.media_id)}" alt="图片消息" title="点击查看大图" />`
  }
  if (m.media.media_type === 'voice') {
    const secs = Math.max(1, Math.round((m.media.duration_ms || 1000) / 1000))
    const tr = state.voiceTranscriptions[m.media.media_id]
    return `
      <div class="voice-card">
        <audio controls preload="metadata" data-media-id="${escapeHtml(m.media.media_id)}"></audio>
        <div class="voice-meta-row">
          <span>🎙️ 语音 (${secs}s)</span>
          <button type="button" class="link-btn btn-voice-transcribe" data-media-id="${escapeHtml(m.media.media_id)}" style="color:inherit;text-decoration:underline;">查看转写</button>
        </div>
        ${tr ? `<div class="voice-transcript">${escapeHtml(tr)}</div>` : ''}
      </div>
    `
  }
  return `<div style="font-size:12px;opacity:0.85;">[媒体消息 ${escapeHtml(m.media.media_type)}]</div>`
}

function renderChatDrawer(conv) {
  if (!state.showChatDrawer || !conv) return ''
  const isPinned = (state.prefs.pinnedConvs || []).includes(conv.conversation_id)
  const isMuted = (state.prefs.mutedConvs || []).includes(conv.conversation_id)
  const peerId = conv.counterpart_account_id || conv.peer_account_id || ''
  const grp = conv.type === 'group' ? state.groups.find((g) => g.conversation_id === conv.conversation_id) : null
  const grpMembers = conv.type === 'group' ? (state.groupMembersByConv[conv.conversation_id] || []) : []
  return `
    <aside class="chat-drawer" id="chat-drawer">
      <div class="row-between" style="padding:0 0 8px;">
        <strong>${conv.type === 'group' ? '群聊详情' : '会话详情'}</strong>
        <button class="btn btn-sm" id="btn-drawer-close">✕</button>
      </div>
      <div class="drawer-section">
        <div class="drawer-label">名称</div>
        <div><strong>${escapeHtml(conversationTitle(conv))}</strong></div>
        <div style="font-size:11px;color:var(--text-muted);margin-top:4px;">会话 ID：<code class="mono">${escapeHtml(conv.conversation_id.slice(0, 12))}…</code></div>
        ${peerId ? `<div style="font-size:11px;color:var(--text-muted);margin-top:4px;">对方账号 ID：<code class="mono">${escapeHtml(shortAccountId(peerId))}</code></div>` : ''}
      </div>
      <div class="drawer-section">
        <div class="drawer-label">快捷设置</div>
        <div class="row-flex">
          <button class="btn btn-sm" id="btn-drawer-pin">${isPinned ? '取消置顶' : '📌 置顶会话'}</button>
          <button class="btn btn-sm" id="btn-drawer-mute">${isMuted ? '取消免打扰' : '🔕 免打扰'}</button>
        </div>
      </div>
      <div class="drawer-section">
        <div class="drawer-label">记录与工具</div>
        <div class="row-flex">
          <button class="btn btn-sm" id="btn-drawer-history">${ICONS.history} 分类聊天记录</button>
          ${getClientConfig().allow_message_export ? `<button class="btn btn-sm" id="btn-drawer-export">${ICONS.download} 导出记录 (.md)</button>` : ''}
        </div>
      </div>
      ${conv.type === 'direct' && peerId ? `
        <div class="drawer-section">
          <div class="drawer-label">对方空间与关系</div>
          <div class="row-flex">
            <button class="btn btn-sm" id="btn-drawer-friend-detail" data-acc-id="${escapeHtml(peerId)}">查看资料</button>
            <button class="btn btn-primary btn-sm" id="btn-drawer-user-moments" data-acc-id="${escapeHtml(peerId)}">查看动态空间</button>
            <button class="btn btn-sm" id="btn-drawer-copy-peer" data-acc-id="${escapeHtml(peerId)}">复制账号 ID</button>
          </div>
        </div>
      ` : ''}
      ${conv.type === 'group' ? `
        <div class="drawer-section">
          <div class="drawer-label">群成员 (${grp?.active_member_count ?? grpMembers.length})</div>
          <div style="display:flex;flex-direction:column;gap:6px;max-height:220px;overflow-y:auto;">
            ${grpMembers.slice(0, 20).map((gm) => {
              const memberName = displayNameForAccount(gm.account_id)
              return `
              <div style="font-size:12px;display:flex;align-items:center;justify-content:space-between;gap:8px;">
                <span class="row-flex" style="gap:6px;">
                  ${renderAvatarHtml({ seed: gm.account_id, label: memberName, size: 'sm' })}
                  <span>${escapeHtml(memberName)}</span>
                </span>
                ${renderRolePillHtml(gm.role)}
              </div>
              `
            }).join('') || '<div style="font-size:12px;color:var(--text-muted);">载入中…</div>'}
          </div>
          <div class="row-flex" style="margin-top:8px;">
            <button class="btn btn-primary btn-sm" id="btn-drawer-open-grp-mgr">进入完整群管理</button>
            <button class="btn btn-sm" id="btn-drawer-copy-grp-invite">复制群邀请</button>
          </div>
        </div>
      ` : ''}
    </aside>
  `
}

function renderChatMainPane() {
  const acc = currentAccount()
  const cfg = getClientConfig()
  const conv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
  if (!conv && state.pendingDirectPeerId) {
    const peerId = state.pendingDirectPeerId
    const rel = state.relations.find((r) => r.other_account_id === peerId)
    const peerName = displayNameForAccount(peerId)
    const peerNo = shortAccountId(peerId, rel?.other_account_no)
    const peerAvatarId = avatarMediaIdForAccount(peerId)
    const draftKey = `peer:${peerId}`
    const draftVal = state.prefs.chatDrafts?.[draftKey] || ''
    return `
      <div class="main-pane" id="chat-main-pane" data-pending-peer-id="${escapeHtml(peerId)}">
        <div class="pane-header">
          <div class="row-flex" style="min-width:0;">
            <button class="btn btn-icon mobile-only-btn" id="btn-mobile-chat-back" title="返回会话列表">${ICONS.back}</button>
            ${renderAvatarHtml({ seed: peerId, label: peerName, mediaId: peerAvatarId, size: 'sm' })}
            <div style="min-width:0;">
              <div class="pane-title" id="chat-pane-title">${escapeHtml(peerName)}</div>
              <div style="font-size:11px;color:var(--text-muted);">
                私聊会话 · 账号 ID: <code class="mono">${escapeHtml(peerNo)}</code>${rel?.other_online ? ' · <span style="color:var(--success,#16a34a);">在线</span>' : ''}
              </div>
            </div>
          </div>
          <div class="row-flex">
            ${rel ? `<button class="btn btn-sm" id="btn-pending-friend-detail" data-peer-id="${escapeHtml(peerId)}">${ICONS.info} 好友资料</button>` : ''}
            <button class="btn btn-sm" id="btn-pending-user-moments" data-peer-id="${escapeHtml(peerId)}">看动态</button>
          </div>
        </div>
        <div class="chat-messages" id="chat-scroll">
          <div class="empty-state" style="padding:48px 20px;">
            ${renderAvatarHtml({ seed: peerId, label: peerName, mediaId: peerAvatarId })}
            <div style="margin-top:10px;font-weight:700;color:var(--text-primary);font-size:15px;">${escapeHtml(peerName)}</div>
            ${rel?.other_signature ? `<div style="margin-top:4px;font-size:12px;color:var(--text-secondary);">${escapeHtml(rel.other_signature)}</div>` : ''}
            <div style="margin-top:6px;font-size:12px;color:var(--text-muted);">还没有发送过消息，在下方输入第一条消息即可立即开始对话</div>
          </div>
        </div>
        <div class="composer-box" id="composer-drop-zone">
          ${state.showEmojiPicker ? `
            <div class="emoji-popover" id="emoji-popover">
              <div class="emoji-tabs">
                <button type="button" class="emoji-tab ${state.emojiTab === 'recent' ? 'active' : ''}" data-emoji-tab="recent">最近</button>
                ${EMOJI_GROUPS.map((g, idx) => `<button type="button" class="emoji-tab ${state.emojiTab === idx ? 'active' : ''}" data-emoji-tab="${idx}">${escapeHtml(g.name)}</button>`).join('')}
              </div>
              <div class="emoji-grid">
                ${(state.emojiTab === 'recent'
                  ? (state.prefs.recentEmojis || [])
                  : (EMOJI_GROUPS[Number(state.emojiTab)] || EMOJI_GROUPS[0]).items
                ).map((em) => `<button type="button" class="emoji-cell" data-emoji="${escapeHtml(em)}">${escapeHtml(em)}</button>`).join('') || `<div style="grid-column:1/-1;padding:10px;text-align:center;font-size:12px;color:var(--text-muted);">暂无最近使用记录</div>`}
              </div>
            </div>
          ` : ''}
          ${cfg.show_quick_replies && state.showQuickReply ? `
            <div class="quick-reply-popover" id="quick-reply-popover">
              <div style="font-size:12px;font-weight:700;margin-bottom:6px;">快捷常用语（点击填入）</div>
              <div class="quick-reply-list">
                ${(state.prefs.quickReplies || []).map((qr, qIdx) => `
                  <div class="quick-reply-row">
                    <button type="button" class="quick-reply-text btn-pick-quick-reply" data-qr-text="${escapeHtml(qr)}" title="${escapeHtml(qr)}">${escapeHtml(qr)}</button>
                    <button type="button" class="btn btn-primary btn-sm btn-send-quick-reply" data-qr-text="${escapeHtml(qr)}">直发</button>
                    <button type="button" class="link-btn btn-del-quick-reply" data-qr-idx="${qIdx}" title="删除">✕</button>
                  </div>
                `).join('')}
              </div>
            </div>
          ` : ''}
          <div class="composer-toolbar">
            <button type="button" class="btn btn-sm ${state.showEmojiPicker ? 'btn-primary' : ''}" id="btn-emoji">${ICONS.emoji} 表情</button>
            ${cfg.show_quick_replies ? `<button type="button" class="btn btn-sm ${state.showQuickReply ? 'btn-primary' : ''}" id="btn-quick-reply">${ICONS.zap} 常用语</button>` : ''}
            ${cfg.allow_image_upload ? `
              <input type="file" id="chat-image-input" accept="image/jpeg,image/png,image/webp" class="hidden" />
              <button type="button" class="btn btn-sm" id="btn-send-image">${ICONS.image} 图片</button>
            ` : ''}
            ${cfg.allow_voice_upload ? `
              <button type="button" class="btn btn-sm ${state.voiceRecorder ? 'btn-danger' : ''}" id="btn-voice-rec">
                ${state.voiceRecorder ? `⏹ 停止并发送 (${state.voiceRecSeconds}s)` : `${ICONS.mic} 录语音`}
              </button>
              <input type="file" id="chat-voice-input" accept="audio/wav,.wav" class="hidden" />
              <button type="button" class="btn btn-sm" id="btn-voice-file">${ICONS.audioFile} 传WAV</button>
            ` : ''}
            <span style="flex:1;"></span>
            <button type="button" class="link-btn" id="btn-toggle-send-mode" title="点击切换发送快捷键">
              ${state.prefs.sendMode === 'ctrl_enter' ? 'Ctrl+Enter 发送' : 'Enter 发送'}
            </button>
          </div>
          <div class="composer-input-row">
            <textarea id="chat-input" placeholder="给 ${escapeHtml(peerName)} 发送消息… 支持粘贴/拖拽图片">${escapeHtml(draftVal)}</textarea>
            <button class="btn btn-primary" id="btn-send-msg">${ICONS.send} 发送</button>
          </div>
        </div>
      </div>
    `
  }
  if (!conv) {
    return `
      <div class="main-pane">
        <div class="empty-state">
          <div class="welcome-panel">
            <img src="/console/app/icon.svg" alt="openchat" style="width:64px;height:64px;border-radius:16px;box-shadow:var(--shadow);" />
            <h3 style="margin:4px 0 0;color:var(--text-primary);font-size:19px;">欢迎使用${escapeHtml(cfg.site_title)}</h3>
            <p style="margin:0;font-size:13px;line-height:1.6;">${escapeHtml(cfg.welcome_message)}</p>
            <div class="welcome-tips">
              <span class="welcome-tip">Ctrl + K 全局搜索消息</span>
              <span class="welcome-tip">Ctrl + L 一键安全锁屏</span>
              <span class="welcome-tip">支持拖拽/粘贴图片与语音</span>
            </div>
            <button type="button" class="btn btn-primary btn-sm" id="btn-welcome-dm" style="margin-top:6px;">${ICONS.plus} 发起一段私聊</button>
          </div>
        </div>
      </div>
    `
  }
  const draftVal = state.prefs.chatDrafts?.[conv.conversation_id] || ''
  const isPinned = (state.prefs.pinnedConvs || []).includes(conv.conversation_id)
  const isMuted = (state.prefs.mutedConvs || []).includes(conv.conversation_id)
  const groupMembers = conv.type === 'group' ? (state.groupMembersByConv[conv.conversation_id] || []) : []
  const mentionHits = state.mentionQuery !== null && conv.type === 'group'
    ? groupMembers.filter((gm) => {
        const name = displayNameForAccount(gm.account_id).toLowerCase()
        return name.includes(state.mentionQuery.toLowerCase())
      }).slice(0, 8)
    : []

  let lastDay = ''
  const messageRowsHtml = state.messages.map((m) => {
    const day = formatDateDivider(m.created_at)
    const dividerHtml = day && day !== lastDay ? `<div class="date-divider">${escapeHtml(day)}</div>` : ''
    if (day) lastDay = day

    const mine = m.sender_account_id === acc?.account_id
    const senderName = displayNameForAccount(m.sender_account_id)
    const senderAvatarId = avatarMediaIdForAccount(m.sender_account_id)
    const recalled = m.status === 'recalled'
    const flashed = state.flashMessageId === m.message_id ? 'highlight' : ''
    const checked = state.selectedMsgIds.has(m.message_id) ? 'checked' : ''
    const mediaHtml = renderMessageMediaHtml(m)
    const quoteHtml = !recalled && m.quote_summary
      ? `<div class="msg-quote" data-jump-msg="${escapeHtml(m.quoted_message_id || '')}">引用：${escapeHtml(m.quote_summary)}</div>`
      : ''
    const fwdHtml = !recalled && m.forward_from_message_id
      ? `<div class="msg-forward-tag">↪ 已转发消息</div>`
      : ''
    const isFavSticker = !!(m.media?.media_type === 'image' && (state.prefs.favoriteStickers || []).some((s) => s.media_id === m.media.media_id))
    const recalledDraft = mine && recalled ? (state.recalledDrafts[m.message_id] || '') : ''
    const contentHtml = recalled
      ? `<div class="msg-text">${mine ? '你撤回了一条消息' : '对方撤回了一条消息'}${recalledDraft ? ` <button type="button" class="link-btn btn-reedit-recalled" data-msg-id="${escapeHtml(m.message_id)}" style="margin-left:6px;color:inherit;text-decoration:underline;">重新编辑</button>` : ''}</div>`
      : (m.content ? `<div class="msg-text">${linkifyEscapedText(escapeHtml(m.content))}</div>` : '')
    return `
      ${dividerHtml}
      <div class="msg-row ${mine ? 'mine' : 'theirs'} ${flashed}" data-msg-id="${escapeHtml(m.message_id)}">
        <div class="msg-line">
          ${renderAvatarHtml({ seed: m.sender_account_id, label: senderName, mediaId: senderAvatarId, size: 'sm' })}
          <div class="msg-col">
            <div class="msg-meta">${escapeHtml(senderName)} · ${formatTime(m.created_at)}</div>
            <div class="msg-select-wrap">
              ${state.multiSelectMode ? `<input type="checkbox" class="msg-select-chk" data-msg-id="${escapeHtml(m.message_id)}" ${checked} />` : ''}
              <div class="msg-bubble ${recalled ? 'recalled' : ''}">${fwdHtml}${quoteHtml}${contentHtml}${mediaHtml}</div>
            </div>
            ${!state.multiSelectMode ? `
              <div class="msg-actions">
                ${!recalled && m.content ? `<button class="link-btn btn-copy-msg" data-msg-id="${escapeHtml(m.message_id)}">复制</button>` : ''}
                ${cfg.show_stickers && !recalled && m.media?.media_type === 'image' ? `<button class="link-btn btn-fav-sticker" data-media-id="${escapeHtml(m.media.media_id)}">${isFavSticker ? '已藏贴图' : '收藏贴图'}</button>` : ''}
                ${!recalled ? `<button class="link-btn btn-quote-msg" data-msg-id="${escapeHtml(m.message_id)}">引用</button>` : ''}
                ${!recalled ? `<button class="link-btn btn-fwd-msg" data-msg-id="${escapeHtml(m.message_id)}">转发</button>` : ''}
                ${mine && !recalled ? `<button class="link-btn btn-recall" data-msg-id="${escapeHtml(m.message_id)}">撤回</button>` : ''}
                <button class="link-btn btn-del-self" data-msg-id="${escapeHtml(m.message_id)}">删记录</button>
                ${!mine && !recalled ? `<button class="link-btn btn-report-msg" data-msg-id="${escapeHtml(m.message_id)}">举报</button>` : ''}
              </div>
            ` : ''}
          </div>
        </div>
      </div>
    `
  }).join('')

  const convTitle = conversationTitle(conv)
  const convPeerId = conv.type === 'group' ? '' : (conv.counterpart_account_id || conv.peer_account_id || '')
  const convSeed = conv.type === 'group' ? conv.conversation_id : (convPeerId || conv.conversation_id)
  const convAvatarId = conv.type === 'group' ? '' : (conv.peer_avatar_media_id || avatarMediaIdForAccount(convPeerId))
  const convSubInfo = conv.type === 'group'
    ? `群组会话`
    : `私聊会话 · 账号 ID: ${shortAccountId(convPeerId)}`
  return `
    <div class="main-pane" id="chat-main-pane">
      <div class="pane-header">
        <div class="row-flex" style="min-width:0;">
          <button class="btn btn-icon mobile-only-btn" id="btn-mobile-chat-back" title="返回会话列表">${ICONS.back}</button>
          ${renderAvatarHtml({ seed: convSeed, label: convTitle, mediaId: convAvatarId, size: 'sm' })}
          <div style="min-width:0;">
            <div class="pane-title" id="chat-pane-title">${isPinned ? '📌 ' : ''}${escapeHtml(convTitle)} ${isMuted ? '🔕' : ''}</div>
            <div style="font-size:11px;color:var(--text-muted);">${escapeHtml(convSubInfo)}</div>
          </div>
        </div>
        <div class="row-flex">
          <button class="btn btn-sm desktop-only-action" id="btn-chat-history" title="分类记录与图片画廊">${ICONS.history} 记录</button>
          <button class="btn btn-sm desktop-only-action ${state.multiSelectMode ? 'btn-primary' : ''}" id="btn-toggle-multiselect">${ICONS.checkSquare} ${state.multiSelectMode ? '退出多选' : '多选'}</button>
          <button class="btn btn-sm desktop-only-action ${isPinned ? 'btn-primary' : ''}" id="btn-conv-pin">${ICONS.pin} ${isPinned ? '已置顶' : '置顶'}</button>
          <button class="btn btn-sm desktop-only-action ${isMuted ? 'btn-primary' : ''}" id="btn-conv-mute">${ICONS.mute} ${isMuted ? '已静音' : '免打扰'}</button>
          ${conv.type === 'group' ? `<button class="btn btn-sm desktop-only-action" id="btn-chat-group-manage">${ICONS.group} 群管理</button>` : ''}
          <button class="btn btn-sm ${state.showChatDrawer ? 'btn-primary' : ''}" id="btn-toggle-drawer">${ICONS.info} 详情</button>
          <button class="btn btn-icon" id="btn-refresh-chat" title="刷新当前会话">${ICONS.refresh}</button>
        </div>
      </div>
      <div class="chat-messages" id="chat-scroll">
        ${state.msgHasMore ? `
          <div class="load-more-bar">
            <button type="button" class="btn btn-sm" id="btn-load-more-msgs">加载更早消息</button>
          </div>
        ` : ''}
        ${messageRowsHtml}
      </div>
      <button type="button" class="scroll-bottom-btn ${state.showScrollBottom ? '' : 'hidden'}" id="btn-scroll-bottom">↓ 回到底部</button>
      ${state.multiSelectMode ? `
        <div class="multi-select-bar">
          <span>已选择 <strong>${state.selectedMsgIds.size}</strong> 条消息</span>
          <div class="row-flex">
            <button type="button" class="btn btn-primary btn-sm" id="btn-multi-forward">逐条转发</button>
            <button type="button" class="btn btn-sm" id="btn-multi-merge-forward">合并转发</button>
            <button type="button" class="btn btn-danger btn-sm" id="btn-multi-delete">批量删除</button>
            <button type="button" class="btn btn-sm" id="btn-multi-exit">取消</button>
          </div>
        </div>
      ` : `
        <div class="composer-box" id="composer-drop-zone">
          ${state.quotingMessage ? `
            <div class="reply-banner">
              <span>引用 <strong>${escapeHtml(displayNameForAccount(state.quotingMessage.sender_account_id))}</strong>：${escapeHtml(messageBrief(state.quotingMessage))}</span>
              <button type="button" class="link-btn" id="btn-cancel-quote">✕ 取消</button>
            </div>
          ` : ''}
          ${state.showEmojiPicker ? `
            <div class="emoji-popover" id="emoji-popover">
              <div class="emoji-tabs">
                <button type="button" class="emoji-tab ${state.emojiTab === 'recent' ? 'active' : ''}" data-emoji-tab="recent">最近</button>
                ${EMOJI_GROUPS.map((g, idx) => `<button type="button" class="emoji-tab ${state.emojiTab === idx ? 'active' : ''}" data-emoji-tab="${idx}">${escapeHtml(g.name)}</button>`).join('')}
                ${cfg.show_stickers ? `<button type="button" class="emoji-tab ${state.emojiTab === 'stickers' ? 'active' : ''}" data-emoji-tab="stickers">收藏贴图 (${(state.prefs.favoriteStickers || []).length})</button>` : ''}
              </div>
              ${cfg.show_stickers && state.emojiTab === 'stickers' ? `
                ${(state.prefs.favoriteStickers || []).length === 0
                  ? `<div style="padding:14px;text-align:center;font-size:12px;color:var(--text-muted);">暂未收藏贴图，可在聊天图片下方点击「收藏贴图」。</div>`
                  : `<div class="sticker-grid">
                      ${(state.prefs.favoriteStickers || []).map((st, sIdx) => `
                        <div class="sticker-tile" data-sticker-media-id="${escapeHtml(st.media_id)}" title="点击直接发送贴图">
                          <img data-media-id="${escapeHtml(st.media_id)}" alt="贴图" />
                          <button type="button" class="sticker-remove" data-sticker-idx="${sIdx}" title="取消收藏">✕</button>
                        </div>
                      `).join('')}
                    </div>`}
              ` : `
                <div class="emoji-grid">
                  ${(state.emojiTab === 'recent'
                    ? (state.prefs.recentEmojis || [])
                    : (EMOJI_GROUPS[Number(state.emojiTab)] || EMOJI_GROUPS[0]).items
                  ).map((em) => `<button type="button" class="emoji-cell" data-emoji="${escapeHtml(em)}">${escapeHtml(em)}</button>`).join('') || `<div style="grid-column:1/-1;padding:10px;text-align:center;font-size:12px;color:var(--text-muted);">暂无最近使用记录</div>`}
                </div>
              `}
            </div>
          ` : ''}
          ${cfg.show_quick_replies && state.showQuickReply ? `
            <div class="quick-reply-popover" id="quick-reply-popover">
              <div style="font-size:12px;font-weight:700;margin-bottom:6px;display:flex;justify-content:space-between;align-items:center;">
                <span>快捷常用语（点击填入）</span>
                <span style="font-size:11px;color:var(--text-muted);">个人 ${(state.prefs.quickReplies || []).length} 条${cfg.preset_quick_replies.length ? ` · 预设 ${cfg.preset_quick_replies.length} 条` : ''}</span>
              </div>
              <div class="quick-reply-list">
                ${cfg.preset_quick_replies.length ? `
                  <div class="quick-reply-preset-head">管理员全站预设</div>
                  ${cfg.preset_quick_replies.map((qr) => `
                    <div class="quick-reply-row is-preset">
                      <button type="button" class="quick-reply-text btn-pick-quick-reply" data-qr-text="${escapeHtml(qr)}" title="${escapeHtml(qr)}">${escapeHtml(qr)}</button>
                      <button type="button" class="btn btn-primary btn-sm btn-send-quick-reply" data-qr-text="${escapeHtml(qr)}">直发</button>
                    </div>
                  `).join('')}
                ` : ''}
                ${(state.prefs.quickReplies || []).map((qr, qIdx) => `
                  <div class="quick-reply-row">
                    <button type="button" class="quick-reply-text btn-pick-quick-reply" data-qr-text="${escapeHtml(qr)}" title="${escapeHtml(qr)}">${escapeHtml(qr)}</button>
                    <button type="button" class="btn btn-primary btn-sm btn-send-quick-reply" data-qr-text="${escapeHtml(qr)}">直发</button>
                    <button type="button" class="link-btn btn-del-quick-reply" data-qr-idx="${qIdx}" title="删除">✕</button>
                  </div>
                `).join('') || (!cfg.preset_quick_replies.length ? `<div style="font-size:12px;color:var(--text-muted);padding:8px;">暂无常用语，请在下方添加。</div>` : '')}
              </div>
              <div class="row-flex">
                <input id="quick-reply-new-input" type="text" placeholder="添加自定义常用语…" style="flex:1;padding:6px 10px;font-size:12px;" />
                <button type="button" class="btn btn-primary btn-sm" id="btn-add-quick-reply">添加</button>
              </div>
            </div>
          ` : ''}
          ${mentionHits.length > 0 ? `
            <div class="mention-popover" id="mention-popover">
              ${mentionHits.map((gm) => {
                const label = displayNameForAccount(gm.account_id)
                return `<button type="button" class="mention-item" data-mention-name="${escapeHtml(label)}">@${escapeHtml(label)}</button>`
              }).join('')}
            </div>
          ` : ''}
          <div class="composer-toolbar">
            <button type="button" class="btn btn-sm ${state.showEmojiPicker ? 'btn-primary' : ''}" id="btn-emoji">${ICONS.emoji} 表情</button>
            ${cfg.show_quick_replies ? `<button type="button" class="btn btn-sm ${state.showQuickReply ? 'btn-primary' : ''}" id="btn-quick-reply">${ICONS.zap} 常用语</button>` : ''}
            ${cfg.allow_image_upload ? `
              <input type="file" id="chat-image-input" accept="image/jpeg,image/png,image/webp" class="hidden" />
              <button type="button" class="btn btn-sm" id="btn-send-image">${ICONS.image} 图片</button>
            ` : ''}
            ${cfg.allow_voice_upload ? `
              <button type="button" class="btn btn-sm ${state.voiceRecorder ? 'btn-danger' : ''}" id="btn-voice-rec">
                ${state.voiceRecorder ? `⏹ 停止并发送 (${state.voiceRecSeconds}s)` : `${ICONS.mic} 录语音`}
              </button>
              <input type="file" id="chat-voice-input" accept="audio/wav,.wav" class="hidden" />
              <button type="button" class="btn btn-sm" id="btn-voice-file">${ICONS.audioFile} 传WAV</button>
            ` : ''}
            <span style="flex:1;"></span>
            <button type="button" class="link-btn" id="btn-toggle-send-mode" title="点击切换发送快捷键">
              ${state.prefs.sendMode === 'ctrl_enter' ? 'Ctrl+Enter 发送' : 'Enter 发送'}
            </button>
          </div>
          <div class="composer-input-row">
            <textarea id="chat-input" placeholder="输入消息内容… 支持粘贴/拖拽图片、空框按 ↑ 快捷编辑${conv.type === 'group' ? '，输入 @ 可提及群成员' : ''}">${escapeHtml(draftVal)}</textarea>
            <button class="btn btn-primary" id="btn-send-msg">${ICONS.send} 发送</button>
          </div>
        </div>
      `}
    </div>
    ${renderChatDrawer(conv)}
  `
}

function renderContactsView() {
  const acc = currentAccount()
  const myId = acc?.account_id || ''
  const myNo = shortAccountId(myId)
  const incoming = state.relationRequests.filter((r) => r.recipient_account_id === myId)
  const outgoing = state.relationRequests.filter((r) => r.requester_account_id === myId)
  return `
    <div class="page-scroll">
      <div class="page-container">
        <div class="card">
          <div class="card-title">
            <span>我的身份名片</span>
            <div class="row-flex">
              <button class="btn btn-sm" id="btn-copy-my-id">${ICONS.copy} 复制账号 ID (${escapeHtml(myNo)})</button>
              <button class="btn btn-primary btn-sm" id="btn-copy-invite-card">复制加好友名片</button>
            </div>
          </div>
          <div class="row-flex">
            ${renderAvatarHtml({ seed: myId, label: state.profile?.display_name || acc?.display_name || acc?.username, mediaId: state.profile?.avatar_media_id || '' })}
            <div>
              <div>昵称：<strong>${escapeHtml(state.profile?.display_name || acc?.display_name || '')}</strong></div>
              <div style="font-size:12px;color:var(--text-secondary);margin-top:2px;">登录账号：<code class="mono">${escapeHtml(state.profile?.username || acc?.username || '未设置')}</code></div>
              <div style="font-size:12px;color:var(--text-muted);margin-top:2px;">账号 ID：<code class="mono" id="contacts-my-account-no">${escapeHtml(myNo)}</code></div>
            </div>
          </div>
        </div>

        <div class="card">
          <div class="card-title">
            <span>收到的好友申请（${incoming.length}）</span>
            <button class="btn btn-sm" id="btn-refresh-requests">${ICONS.refresh} 刷新申请</button>
          </div>
          ${incoming.length === 0 ? `<div style="color:var(--text-muted);">暂无待处理的他人好友申请。</div>` : incoming.map((r) => {
            const reqName = r.requester_display_name || shortAccountId(r.requester_account_id, r.requester_account_no)
            const reqNo = shortAccountId(r.requester_account_id, r.requester_account_no)
            return `
            <div class="row-between">
              <div class="row-flex" style="min-width:0;">
                ${renderAvatarHtml({ seed: r.requester_account_id, label: reqName, size: 'sm' })}
                <div>
                  <div>
                    <strong>${escapeHtml(reqName)}</strong>
                    <span style="font-size:12px;color:var(--text-muted);margin-left:8px;">${formatTime(r.created_at)}</span>
                  </div>
                  ${r.message ? `<div style="font-size:13px;color:var(--text-secondary);margin-top:3px;">附言：${escapeHtml(r.message)}</div>` : ''}
                  <div style="font-size:11px;color:var(--text-muted);margin-top:2px;">对方账号 ID: <code class="mono">${escapeHtml(reqNo)}</code></div>
                </div>
              </div>
              <button class="btn btn-primary btn-sm btn-quick-accept-req" data-req-id="${escapeHtml(r.request_id)}">同意</button>
            </div>
            `
          }).join('')}
        </div>

        <div class="card">
          <div class="card-title">添加好友</div>
          <div class="row-flex">
            <div style="flex:2;min-width:220px;">
              <input id="rel-target-id" type="text" placeholder="输入对方账号 ID（如 01、02）" />
            </div>
            <div style="flex:2;min-width:180px;">
              <input id="rel-message" type="text" placeholder="验证语（可选）" value="你好，我是${escapeHtml(state.profile?.display_name || acc?.username || '')}" />
            </div>
            <button class="btn btn-primary" id="btn-send-rel-req">发送好友申请</button>
          </div>
          ${state.lastSentRequest ? `
            <div class="highlight-box">
              <div>好友申请已发送！对方在「通讯录」中即可直接点同意（申请 ID 如下）：</div>
              <div class="row-flex" style="margin-top:6px;">
                <code class="mono">${escapeHtml(state.lastSentRequest.request_id)}</code>
                <button class="btn btn-sm" id="btn-copy-req-id">复制申请 ID</button>
              </div>
            </div>
          ` : ''}
          ${outgoing.length > 0 ? `
            <div style="margin-top:12px;">
              <div style="font-size:12px;color:var(--text-secondary);margin-bottom:6px;font-weight:600;">我发出的申请（待对方确认：${outgoing.length}）</div>
              ${outgoing.map((r) => {
                const recNo = shortAccountId(r.recipient_account_id, r.recipient_account_no)
                return `
                <div class="row-between" style="padding:6px 0;">
                  <span>发送给：<strong>${escapeHtml(r.recipient_display_name || recNo)}</strong> · ID <code class="mono">${escapeHtml(recNo)}</code></span>
                  <span style="font-size:12px;color:var(--text-muted);">${formatTime(r.created_at)} · 等待对方同意</span>
                </div>
                `
              }).join('')}
            </div>
          ` : ''}
        </div>

        <div class="card">
          <div class="card-title">
            <span>我的好友（${state.relations.length}）</span>
            <div class="row-flex">
              <input id="contact-search-input" type="text" value="${escapeHtml(state.contactSearch)}" placeholder="按昵称/备注/ID 筛选…" style="width:190px;padding:5px 10px;font-size:12px;" />
              <button class="btn btn-sm" id="btn-refresh-contacts">刷新列表</button>
            </div>
          </div>
          ${(() => {
            const kw = state.contactSearch.trim().toLowerCase()
            const filtered = state.relations.filter((r) => {
              if (!kw) return true
              const remark = state.prefs?.contactRemarks?.[r.other_account_id] || ''
              const orig = r.remark || r.other_display_name || ''
              const accNo = String(r.other_account_no || '').toLowerCase()
              const uname = String(r.other_username || '').toLowerCase()
              return remark.toLowerCase().includes(kw) || orig.toLowerCase().includes(kw) || accNo.includes(kw) || uname.includes(kw) || r.other_account_id.toLowerCase().includes(kw)
            })
            if (state.relations.length === 0) return '<div style="color:var(--text-muted);">暂无已建立的好友关系。</div>'
            if (filtered.length === 0) return '<div style="color:var(--text-muted);">没有匹配该关键词的好友。</div>'
            return filtered.map((r) => {
              const localRemark = state.prefs?.contactRemarks?.[r.other_account_id] || ''
              const origName = r.remark || r.other_display_name || '联系人'
              const friendName = localRemark || origName
              const friendNo = shortAccountId(r.other_account_id, r.other_account_no)
              const onlineTag = r.other_online
                ? '<span class="contact-online-pill online">在线</span>'
                : '<span class="contact-online-pill offline">离线</span>'
              return `
              <div class="row-between contact-row">
                <div class="row-flex contact-item-clickable btn-friend-detail" data-peer-id="${escapeHtml(r.other_account_id)}" title="点击查看好友详细信息" style="min-width:0;flex:1;cursor:pointer;">
                  ${renderAvatarHtml({ seed: r.other_account_id, label: friendName, mediaId: r.other_avatar_media_id || '' })}
                  <div style="min-width:0;">
                    <div class="row-flex" style="gap:6px;flex-wrap:wrap;">
                      <strong>${escapeHtml(friendName)}</strong>
                      ${localRemark && localRemark !== origName ? `<span style="font-size:12px;color:var(--text-muted);">(${escapeHtml(origName)})</span>` : ''}
                      ${onlineTag}
                      <span style="font-size:12px;color:var(--text-muted);">ID: <code class="mono">${escapeHtml(friendNo)}</code></span>
                    </div>
                    <div class="contact-sig-preview">
                      ${r.other_signature ? escapeHtml(r.other_signature) : (r.other_bio ? escapeHtml(r.other_bio) : '点击查看好友详细资料')}
                    </div>
                  </div>
                </div>
                <div class="row-flex">
                  <button class="btn btn-primary btn-sm btn-dm-friend" data-peer-id="${escapeHtml(r.other_account_id)}">发消息</button>
                  <button class="btn btn-sm btn-friend-detail" data-peer-id="${escapeHtml(r.other_account_id)}">${ICONS.info} 详情</button>
                  <button class="btn btn-sm btn-edit-remark" data-peer-id="${escapeHtml(r.other_account_id)}">${ICONS.edit} 备注</button>
                  <button class="btn btn-sm btn-view-user-moments" data-peer-id="${escapeHtml(r.other_account_id)}">看动态</button>
                  <button class="btn btn-sm btn-report-account" data-peer-id="${escapeHtml(r.other_account_id)}">举报</button>
                  <button class="btn btn-danger btn-sm btn-block-peer" data-peer-id="${escapeHtml(r.other_account_id)}">屏蔽</button>
                </div>
              </div>
              `
            }).join('')
          })()}
        </div>

        <div class="card">
          <div class="card-title">手动通过好友申请（备用）</div>
          <div class="row-flex">
            <div style="flex:1;min-width:260px;">
              <input id="rel-accept-id" type="text" placeholder="输入收到的好友申请 ID (request_id)" />
            </div>
            <button class="btn btn-sm" id="btn-accept-rel-req">按 ID 同意</button>
          </div>
        </div>
      </div>
    </div>
  `
}

function renderGroupsView() {
  const acc = currentAccount()
  const selectedGroup = state.groups.find((g) => g.conversation_id === state.selectedGroupId)
  const myMember = state.groupMembers.find((m) => m.account_id === acc?.account_id)
  const myRole = myMember?.role || ''
  const isOwner = myRole === 'owner'
  const isManager = isOwner || myRole === 'admin'
  return `
    <div class="page-scroll">
      <div class="page-container">
        <div class="card">
          <div class="card-title">创建新群聊</div>
          ${state.relations.length > 0 ? `
            <div style="font-size:12px;color:var(--text-secondary);margin-bottom:6px;">快捷勾选已有好友：</div>
            <div class="member-check-grid">
              ${state.relations.map((r) => `
                <label class="member-check-chip">
                  <input type="checkbox" class="grp-friend-check" value="${escapeHtml(r.other_account_id)}" />
                  <span>${escapeHtml(r.remark || r.other_display_name || r.other_account_id.slice(0, 8))}</span>
                </label>
              `).join('')}
            </div>
          ` : ''}
          <div class="row-flex">
            <div style="flex:2;min-width:200px;">
              <input id="grp-name" type="text" placeholder="群名称，例如：项目协作群" />
            </div>
            <div style="flex:2;min-width:220px;">
              <input id="grp-members" type="text" placeholder="追加成员 ID（多个用逗号分隔，可留空）" />
            </div>
            <button class="btn btn-primary" id="btn-create-group">创建群聊</button>
          </div>
        </div>

        <div class="card">
          <div class="card-title">接受群聊邀请</div>
          <div class="row-flex">
            <div style="flex:1;min-width:260px;">
              <input id="grp-accept-id" type="text" placeholder="输入受邀群会话 ID (conversation_id)" />
            </div>
            <button class="btn btn-primary" id="btn-accept-group">加入群聊</button>
          </div>
        </div>

        <div class="card">
          <div class="card-title">
            <span>我的群聊（${state.groups.length}）</span>
            <button class="btn btn-sm" id="btn-refresh-groups">刷新</button>
          </div>
          ${state.groups.length === 0 ? `<div style="color:var(--text-muted);">暂未加入任何群聊。</div>` : state.groups.map((g) => `
            <div class="row-between">
              <div class="row-flex" style="min-width:0;">
                ${renderAvatarHtml({ seed: g.conversation_id, label: g.name })}
                <div>
                  <div><strong>${escapeHtml(g.name)}</strong> <span style="font-size:12px;color:var(--text-muted);">(${g.active_member_count} 人)</span></div>
                  <div style="font-size:12px;color:var(--text-muted);margin-top:2px;">群 ID: <code class="mono">${escapeHtml(g.conversation_id)}</code></div>
                </div>
              </div>
              <div class="row-flex">
                <button class="btn btn-primary btn-sm btn-open-group-chat" data-grp-id="${escapeHtml(g.conversation_id)}">进入群聊</button>
                <button class="btn btn-sm btn-inspect-group" data-grp-id="${escapeHtml(g.conversation_id)}">成员与管理</button>
              </div>
            </div>
          `).join('')}
        </div>

        ${selectedGroup ? `
          <div class="card">
            <div class="card-title">
              <span>群管理：${escapeHtml(selectedGroup.name)}</span>
              <div class="row-flex">
                ${isOwner ? `<button class="btn btn-danger btn-sm" id="btn-dissolve-group">解散群聊</button>` : ''}
                <button class="btn btn-danger btn-sm" id="btn-leave-group">退出该群</button>
              </div>
            </div>
            ${isManager ? `
              <div class="row-flex" style="margin-bottom:10px;">
                <div style="flex:1;min-width:200px;">
                  <input id="grp-rename-input" type="text" value="${escapeHtml(selectedGroup.name)}" placeholder="输入新的群名称" />
                </div>
                <button class="btn btn-sm" id="btn-rename-group">修改群名称</button>
              </div>
            ` : ''}
            <div class="row-flex" style="margin-bottom:12px;">
              ${state.relations.length > 0 ? `
                <select id="grp-invite-pick" style="width:auto;min-width:140px;">
                  <option value="">-- 选择好友 --</option>
                  ${state.relations.map((r) => `<option value="${escapeHtml(r.other_account_id)}">${escapeHtml(r.other_display_name || r.other_account_id.slice(0, 8))}</option>`).join('')}
                </select>
              ` : ''}
              <div style="flex:1;min-width:200px;">
                <input id="grp-invite-acc" type="text" placeholder="邀请入群的账号 ID" />
              </div>
              <button class="btn btn-primary btn-sm" id="btn-invite-group">发送群邀请</button>
            </div>
            <div>
              ${state.groupMembers.map((m) => {
                const isSelf = m.account_id === acc?.account_id
                const isRowOwner = m.role === 'owner'
                const nextRole = m.role === 'admin' ? 'member' : 'admin'
                const memberName = displayNameForAccount(m.account_id)
                return `
                <div class="row-between">
                  <div class="row-flex" style="min-width:0;">
                    ${renderAvatarHtml({ seed: m.account_id, label: memberName, size: 'sm' })}
                    <div>
                      <span><strong>${escapeHtml(memberName)}</strong> (<code class="mono">${escapeHtml(m.account_id)}</code>)</span>
                      <span style="margin-left:8px;">${renderRolePillHtml(m.role)} <span style="font-size:12px;color:var(--text-muted);">· ${escapeHtml(m.status)}</span></span>
                    </div>
                  </div>
                  <div class="row-flex">
                    ${isOwner && !isSelf && !isRowOwner && m.status === 'active' ? `
                      <button class="btn btn-sm btn-toggle-admin" data-acc-id="${escapeHtml(m.account_id)}" data-next-role="${nextRole}">
                        ${m.role === 'admin' ? '撤管理员' : '设为管理员'}
                      </button>
                    ` : ''}
                    ${isManager && !isSelf && !isRowOwner && m.status === 'active' ? `
                      <button class="btn btn-danger btn-sm btn-remove-member" data-acc-id="${escapeHtml(m.account_id)}">移出</button>
                    ` : ''}
                  </div>
                </div>
                `
              }).join('')}
            </div>
          </div>
        ` : ''}
      </div>
    </div>
  `
}

function renderMomentsView() {
  const acc = currentAccount()
  return `
    <div class="page-scroll">
      <div class="page-container">
        <div class="card">
          <div class="card-title">
            <span>发布朋友圈动态</span>
            <div class="row-flex">
              <button class="btn btn-sm" id="btn-save-mom-draft">保存草稿</button>
              ${state.momentDraft ? `<button class="btn btn-sm" id="btn-clear-mom-draft">清除草稿</button>` : ''}
            </div>
          </div>
          ${state.momentDraft ? `
            <div class="highlight-box" style="margin-top:0;margin-bottom:10px;display:flex;align-items:center;justify-content:space-between;gap:8px;">
              <span>服务端已有草稿（${formatTime(state.momentDraft.updated_at)}）：${escapeHtml((state.momentDraft.content || '').slice(0, 40) || '[含图片]')}</span>
              <button class="btn btn-sm btn-primary" id="btn-load-mom-draft">恢复到编辑框</button>
            </div>
          ` : ''}
          <div class="form-group">
            <textarea id="mom-content" rows="3" placeholder="分享新鲜事…">${escapeHtml(state.momentComposeText)}</textarea>
          </div>
          ${state.momentUploadIds.length > 0 ? `
            <div class="moment-upload-preview">
              ${state.momentUploadIds.map((mid, idx) => `
                <div class="thumb-chip">
                  <img data-media-id="${escapeHtml(mid)}" alt="已传配图" />
                  <button type="button" class="thumb-remove btn-remove-mom-img" data-idx="${idx}" title="移除配图">✕</button>
                </div>
              `).join('')}
            </div>
          ` : ''}
          ${state.momentScope === 'specified' ? `
            <div style="margin-bottom:10px;">
              <div style="font-size:12px;color:var(--text-secondary);margin-bottom:6px;">勾选可查看该动态的好友：</div>
              <div class="member-check-grid">
                ${state.relations.length === 0 ? '<span style="font-size:12px;color:var(--text-muted);">暂无好友可选</span>' : state.relations.map((r) => `
                  <label class="member-check-chip">
                    <input type="checkbox" class="mom-spec-friend" value="${escapeHtml(r.other_account_id)}" ${state.momentSpecIds.includes(r.other_account_id) ? 'checked' : ''} />
                    <span>${escapeHtml(r.remark || r.other_display_name || r.other_account_id.slice(0, 8))}</span>
                  </label>
                `).join('')}
              </div>
            </div>
          ` : ''}
          <div class="row-flex" style="justify-content:space-between;">
            <div class="row-flex">
              <input type="file" id="mom-image-input" accept="image/jpeg,image/png,image/webp" class="hidden" />
              <button class="btn btn-sm" id="btn-mom-add-img">添加配图（已选 ${state.momentUploadIds.length} 张）</button>
              <select id="mom-scope" style="width:auto;">
                <option value="all_contacts" ${state.momentScope === 'all_contacts' ? 'selected' : ''}>全部好友可见</option>
                <option value="self_only" ${state.momentScope === 'self_only' ? 'selected' : ''}>仅自己可见</option>
                <option value="specified" ${state.momentScope === 'specified' ? 'selected' : ''}>指定好友可见</option>
              </select>
            </div>
            <button class="btn btn-primary" id="btn-publish-moment">发布动态</button>
          </div>
        </div>

        <div class="card">
          ${(() => {
            const unreadAlerts = state.momentUnreadAlerts || []
            const firstAlert = unreadAlerts[0]
            const alertSummary = unreadAlerts.length === 1
              ? firstAlert.text
              : (unreadAlerts.length > 1 ? `${firstAlert.text} 等 ${unreadAlerts.length} 条新互动` : '')
            return `
              <div class="card-title">
                <span>动态广场（${state.moments.length}）</span>
                <div class="row-flex">
                  <button type="button" class="btn btn-sm ${unreadAlerts.length > 0 ? 'btn-primary' : ''}" id="btn-open-moment-inbox">
                    ${ICONS.bell} 互动消息${unreadAlerts.length > 0 ? ` (${unreadAlerts.length})` : ''}
                  </button>
                  <button class="btn btn-sm" id="btn-refresh-moments">刷新</button>
                </div>
              </div>
              ${unreadAlerts.length > 0 ? `
                <div class="moment-unread-banner" id="moment-unread-banner">
                  <div class="moment-unread-banner-text">${escapeHtml(alertSummary)}</div>
                  <div class="row-flex">
                    <button type="button" class="btn btn-primary btn-sm" id="btn-view-moment-alerts">查看详情</button>
                    <button type="button" class="btn btn-sm" id="btn-mark-moment-alerts-read">标为已读</button>
                  </div>
                </div>
              ` : ''}
            `
          })()}
          ${state.moments.length === 0 ? `<div style="color:var(--text-muted);">暂无可见动态。</div>` : state.moments.map((m) => {
            const isAuthor = m.author_account_id === acc?.account_id
            const likes = Array.isArray(m.likes) ? m.likes : []
            const likeCount = typeof m.like_count === 'number' ? m.like_count : likes.length
            const liked = typeof m.liked_by_me === 'boolean' ? m.liked_by_me : likes.some((l) => l.account_id === acc?.account_id)
            const comments = Array.isArray(m.comments) ? m.comments : []
            const scopeLabel = m.audience_scope === 'self_only' ? '仅自己' : (m.audience_scope === 'specified' ? '指定联系人' : '联系人')
            const authorName = resolveMomentActorName(m.author_account_id, m.author_display_name || '')
            const authorAvatarId = isAuthor ? (state.profile?.avatar_media_id || '') : ''
            const likerNames = likes.map((l) => resolveMomentActorName(l.account_id, l.display_name || ''))
            const commentDraft = state.momentCommentDrafts[m.moment_id] || ''
            return `
              <div class="card moment-card" data-mom-card-id="${escapeHtml(m.moment_id)}" style="margin-bottom:12px;background:var(--bg-panel);">
                <div class="item-top" style="margin-bottom:10px;">
                  <div class="row-flex">
                    ${renderAvatarHtml({ seed: m.author_account_id, label: authorName, mediaId: authorAvatarId, size: 'sm' })}
                    <div>
                      <div><strong>${escapeHtml(authorName)}</strong></div>
                      <div style="font-size:11px;color:var(--text-muted);">${formatTime(m.created_at)} · ${scopeLabel}</div>
                    </div>
                  </div>
                  <div class="row-flex">
                    ${isAuthor ? `
                      <select class="mom-audience-select" data-mom-id="${escapeHtml(m.moment_id)}" style="width:auto;padding:4px 8px;font-size:12px;">
                        <option value="all_contacts" ${m.audience_scope === 'all_contacts' ? 'selected' : ''}>全部好友可见</option>
                        <option value="self_only" ${m.audience_scope === 'self_only' ? 'selected' : ''}>仅自己可见</option>
                      </select>
                      <button class="btn btn-danger btn-sm btn-del-moment" data-mom-id="${escapeHtml(m.moment_id)}">删除</button>
                    ` : `<button class="btn btn-sm btn-report-moment" data-mom-id="${escapeHtml(m.moment_id)}">举报</button>`}
                  </div>
                </div>
                <div style="white-space:pre-wrap;line-height:1.55;">${linkifyEscapedText(escapeHtml(m.content))}</div>
                ${Array.isArray(m.media) && m.media.length > 0 ? `
                  <div class="moment-media-grid">
                    ${m.media.map((mm) => `<img class="mom-img-preview" data-media-id="${escapeHtml(mm.media_id)}" alt="动态配图" title="点击查看大图" />`).join('')}
                  </div>
                ` : ''}
                <div class="row-flex" style="margin-top:10px;">
                  <button class="btn btn-sm ${liked ? 'btn-primary' : ''} btn-toggle-like" data-mom-id="${escapeHtml(m.moment_id)}">
                    ${liked ? '❤️ 已赞' : '🤍 点赞'}${likeCount > 0 ? ` (${likeCount})` : ''}
                  </button>
                  <button class="btn btn-sm btn-moment-detail" data-mom-id="${escapeHtml(m.moment_id)}">详情</button>
                  <div style="flex:1;min-width:180px;">
                    <input type="text" class="mom-comment-input" data-mom-id="${escapeHtml(m.moment_id)}" value="${escapeHtml(commentDraft)}" placeholder="写评论…" />
                  </div>
                  <button class="btn btn-primary btn-sm btn-send-comment" data-mom-id="${escapeHtml(m.moment_id)}">评论</button>
                </div>
                ${likerNames.length > 0 ? `
                  <div class="moment-likes-bar" data-mom-likes-id="${escapeHtml(m.moment_id)}">
                    <span class="moment-likes-heart">❤️</span>
                    <span>${likerNames.map((nm) => `<strong>${escapeHtml(nm)}</strong>`).join('、')}</span>
                    <span style="color:var(--text-muted);font-size:12px;">${likerNames.length > 1 ? `等 ${likerNames.length} 人觉得很赞` : '觉得很赞'}</span>
                  </div>
                ` : ''}
                ${comments.length > 0 ? `
                  <div class="comment-list">
                    ${comments.map((cm) => `
                      <div class="row-between" style="padding:4px 0;gap:8px;">
                        <span><strong>${escapeHtml(resolveMomentActorName(cm.author_account_id, cm.author_display_name || ''))}</strong>：${escapeHtml(cm.content)} <span style="font-size:11px;color:var(--text-muted);margin-left:4px;">${formatTime(cm.created_at)}</span></span>
                        ${cm.author_account_id === acc?.account_id ? `<button class="link-btn btn-del-comment" data-mom-id="${escapeHtml(m.moment_id)}" data-cmt-id="${escapeHtml(cm.comment_id)}">删</button>` : ''}
                      </div>
                    `).join('')}
                  </div>
                ` : ''}
              </div>
            `
          }).join('')}
          ${state.momentHasMore ? `
            <div style="text-align:center;margin-top:8px;">
              <button class="btn btn-sm" id="btn-load-more-moments">加载更多动态</button>
            </div>
          ` : ''}
        </div>
      </div>
    </div>
  `
}

const SETTINGS_CATEGORIES = [
  { id: 'account', label: '账号与登录', desc: '登录身份、在线态与多账号管理' },
  { id: 'appearance', label: '外观与显示', desc: '皮肤风格、深浅主题与字号' },
  { id: 'notifications', label: '消息与通知', desc: '快捷键、提示音与推送通道' },
  { id: 'privacy', label: '隐私与安全', desc: '锁屏 PIN、屏蔽、举报与注销' },
  { id: 'agent', label: '开放接口与 Agent', desc: 'Agent 接入凭证签发与吊销' },
  { id: 'advanced', label: '数据与高级', desc: '本地存储、缓存清理与同步检查' },
]

function buildProfileHeroHtml({
  accountId,
  accountNo,
  displayName,
  origName = '',
  username = '',
  avatarMediaId = '',
  coverMediaId = '',
  online = null,
  gender = null,
  birthday = null,
  region = null,
  occupation = null,
  website = null,
  tags = null,
  signature = null,
  bio = null,
  establishedAt = null,
  localRemark = '',
  isSelf = false,
  topRightHtml = '',
}) {
  const genderLabel = formatGenderLabel(gender)
  const birthInfo = deriveAgeAndZodiac(birthday)
  const safeSite = sanitizeExternalUrl(website)
  const tagList = Array.isArray(tags) ? tags.filter(Boolean) : []
  const initial = String(displayName || username || 'O').slice(0, 1).toUpperCase()
  const onlinePill = online === true
    ? '<span class="contact-online-pill online">● 在线</span>'
    : (online === false ? '<span class="contact-online-pill offline">○ 离线</span>' : '')
  return `
    <div class="profile-hero-card">
      <div class="profile-cover-hero" style="${avatarStyleFor(accountId || displayName)}">
        ${coverMediaId ? `<img class="profile-cover-img" data-media-id="${escapeHtml(coverMediaId)}" alt="主页背景" />` : '<div class="profile-cover-pattern"></div>'}
        <div class="profile-cover-overlay"></div>
        ${topRightHtml ? `<div class="profile-cover-actions">${topRightHtml}</div>` : ''}
      </div>
      <div class="profile-hero-body">
        <div class="profile-hero-top">
          <div class="profile-hero-avatar-wrap">
            <div class="profile-hero-avatar" style="${avatarStyleFor(accountId || displayName)}">
              ${avatarMediaId ? `<img data-media-id="${escapeHtml(avatarMediaId)}" alt="${escapeHtml(displayName)}" />` : escapeHtml(initial)}
            </div>
            ${online === true ? '<span class="profile-avatar-dot online"></span>' : (online === false ? '<span class="profile-avatar-dot offline"></span>' : '')}
          </div>
          <div class="profile-hero-ident">
            <div class="row-flex" style="gap:8px;flex-wrap:wrap;align-items:center;">
              <h2 class="profile-hero-name" id="${isSelf ? 'profile-home-display-name' : 'fd-display-name'}">${escapeHtml(displayName || '未命名用户')}</h2>
              ${onlinePill}
              ${genderLabel ? `<span class="profile-badge">${escapeHtml(genderLabel)}</span>` : ''}
              ${birthInfo ? `<span class="profile-badge zodiac" id="${isSelf ? 'profile-home-zodiac' : 'fd-zodiac'}">${birthInfo.age}岁 · ${escapeHtml(birthInfo.zodiac)}</span>` : ''}
            </div>
            ${localRemark && origName && localRemark !== origName ? `<div style="font-size:12px;color:var(--text-muted);margin-top:2px;">原昵称：${escapeHtml(origName)}</div>` : ''}
            <div class="profile-hero-sub">
              <span>账号 ID：<code class="mono" id="${isSelf ? 'profile-home-account-no' : 'fd-account-no'}">${escapeHtml(accountNo || '')}</code></span>
              ${username ? `<span>登录账号：<code class="mono">@${escapeHtml(username)}</code></span>` : ''}
              ${establishedAt ? `<span>成为好友：${escapeHtml(formatDateTimeFull(establishedAt))}</span>` : ''}
            </div>
          </div>
        </div>

        <div class="profile-signature-bar" id="${isSelf ? 'profile-home-signature' : 'fd-signature'}">
          ${signature ? escapeHtml(signature) : `<span style="color:var(--text-muted);">${isSelf ? '还没有填写个性签名，点击「编辑资料」写一句话介绍自己…' : '这个人很懒，还没有填写签名'}</span>`}
        </div>

        ${(region || occupation || birthInfo || safeSite) ? `
          <div class="profile-meta-chips">
            ${region ? `<span class="profile-meta-chip" id="${isSelf ? 'profile-home-region' : 'fd-region'}">📍 ${escapeHtml(region)}</span>` : ''}
            ${occupation ? `<span class="profile-meta-chip" id="${isSelf ? 'profile-home-occupation' : 'fd-occupation'}">💼 ${escapeHtml(occupation)}</span>` : ''}
            ${birthInfo ? `<span class="profile-meta-chip" id="${isSelf ? 'profile-home-birthday' : 'fd-birthday'}">🎂 ${escapeHtml(birthday)} (${escapeHtml(birthInfo.monthDay)})</span>` : ''}
            ${safeSite ? `<a class="profile-meta-chip link" id="${isSelf ? 'profile-home-website' : 'fd-website'}" href="${escapeHtml(safeSite)}" target="_blank" rel="noopener noreferrer">🔗 ${escapeHtml(safeSite)}</a>` : ''}
          </div>
        ` : ''}

        ${tagList.length > 0 ? `
          <div class="profile-tags-row" id="${isSelf ? 'profile-home-tags' : 'fd-tags'}">
            ${tagList.map((t) => `<span class="profile-tag-chip"># ${escapeHtml(t)}</span>`).join('')}
          </div>
        ` : ''}

        ${bio ? `
          <div class="profile-bio-box" id="${isSelf ? 'profile-home-bio' : 'fd-bio'}">${escapeHtml(bio)}</div>
        ` : ''}
      </div>
    </div>
  `
}

function renderProfileHomeView() {
  const acc = currentAccount()
  const p = state.profile || {}
  const st = state.accountStatus?.status || 'online'
  const myId = acc?.account_id || ''
  const myNo = shortAccountId(myId, p.account_no)
  const myName = p.display_name || acc?.display_name || acc?.username || '我'
  const moments = state.myHomeMoments || []
  const totalLikes = moments.reduce((sum, m) => sum + Number(m.like_count ?? (Array.isArray(m.likes) ? m.likes.length : 0)), 0)
  const photoItems = moments.flatMap((m) => (Array.isArray(m.media) ? m.media : []).map((mm) => ({
    mediaId: mm.media_id,
    createdAt: m.created_at,
    content: m.content || '',
  })))

  const topActions = `
    <input type="file" id="profile-cover-file-input" accept="image/jpeg,image/png,image/webp" class="hidden" />
    <button type="button" class="btn btn-sm profile-cover-btn" id="btn-home-upload-cover">更换背景</button>
    <button type="button" class="btn btn-primary btn-sm" id="btn-home-edit-profile">${ICONS.edit} 编辑资料</button>
    <button type="button" class="btn btn-sm profile-cover-btn" id="btn-home-copy-card">${ICONS.copy} 名片</button>
  `
  return `
    <div class="page-scroll">
      <div class="page-container">
        <div class="card" style="padding:0;overflow:hidden;">
          ${buildProfileHeroHtml({
            accountId: myId,
            accountNo: myNo,
            displayName: myName,
            username: p.username || acc?.username || '',
            avatarMediaId: p.avatar_media_id || '',
            coverMediaId: p.cover_media_id || '',
            online: st === 'online',
            gender: p.gender,
            birthday: p.birthday,
            region: p.region,
            occupation: p.occupation,
            website: p.website,
            tags: p.tags,
            signature: p.signature,
            bio: p.bio,
            isSelf: true,
            topRightHtml: topActions,
          })}
          <div class="profile-stats-bar">
            <div class="profile-stat-cell">
              <strong>${state.relations.length}</strong>
              <span>好友人数</span>
            </div>
            <div class="profile-stat-cell">
              <strong>${moments.length}</strong>
              <span>我的动态</span>
            </div>
            <div class="profile-stat-cell">
              <strong>${totalLikes}</strong>
              <span>累计获赞</span>
            </div>
          </div>
        </div>

        <div class="card">
          <div class="card-title">
            <div class="row-flex">
              <button type="button" class="btn btn-sm ${state.profileTab !== 'photos' ? 'btn-primary' : ''} btn-profile-tab" data-profile-tab="moments">我的动态 (${moments.length})</button>
              <button type="button" class="btn btn-sm ${state.profileTab === 'photos' ? 'btn-primary' : ''} btn-profile-tab" data-profile-tab="photos">相册墙 (${photoItems.length})</button>
            </div>
            <div class="row-flex">
              <button type="button" class="btn btn-sm" id="btn-home-refresh">${ICONS.refresh} 刷新主页</button>
              <button type="button" class="btn btn-primary btn-sm" id="btn-home-go-moments">去发动态</button>
            </div>
          </div>

          ${state.profileTab === 'photos' ? `
            ${photoItems.length === 0 ? `<div style="color:var(--text-muted);font-size:13px;">暂未发布过带图动态。</div>` : `
              <div class="profile-photo-wall">
                ${photoItems.map((ph) => `
                  <div class="profile-photo-tile">
                    <img class="mom-img-preview" data-media-id="${escapeHtml(ph.mediaId)}" alt="相册图片" title="${escapeHtml(ph.content || formatTime(ph.createdAt))}" />
                  </div>
                `).join('')}
              </div>
            `}
          ` : `
            ${moments.length === 0 ? `<div style="color:var(--text-muted);font-size:13px;">还没有发布任何动态，点击右上角「去发动态」分享第一条近况吧。</div>` : moments.map((m) => {
              const likesList = Array.isArray(m.likes) ? m.likes : []
              const commentsList = Array.isArray(m.comments) ? m.comments : []
              return `
                <div class="profile-moment-item">
                  <div class="row-between" style="font-size:12px;color:var(--text-muted);margin-bottom:6px;">
                    <span>${escapeHtml(formatDateTimeFull(m.created_at) || formatTime(m.created_at))} · ${m.audience_scope === 'self_only' ? '仅自己可见' : '好友可见'}</span>
                    <span>❤️ ${Number(m.like_count ?? likesList.length)} · 💬 ${commentsList.length}</span>
                  </div>
                  <div style="white-space:pre-wrap;line-height:1.55;">${linkifyEscapedText(escapeHtml(m.content || ''))}</div>
                  ${Array.isArray(m.media) && m.media.length > 0 ? `
                    <div class="moment-media-grid">
                      ${m.media.map((mm) => `<img class="mom-img-preview" data-media-id="${escapeHtml(mm.media_id)}" alt="动态配图" />`).join('')}
                    </div>
                  ` : ''}
                </div>
              `
            }).join('')}
          `}
        </div>
      </div>
    </div>
  `
}

function renderSettingsView() {
  const acc = currentAccount()
  const p = state.profile || {}
  const st = state.accountStatus?.status || 'online'
  const hasPin = !!state.prefs.lockPinHash
  const fontSize = resolveEffectiveFontSize()
  const del = state.accountDeletion
  const activeTab = SETTINGS_CATEGORIES.some((c) => c.id === state.settingsTab) ? state.settingsTab : 'account'

  let panelHtml = ''
  if (activeTab === 'account') {
    panelHtml = `
      <div class="card">
        <div class="card-title">
          <span>账号身份与登录信息</span>
          <button type="button" class="btn btn-sm" id="btn-go-profile-home">${ICONS.user} 前往个人主页编辑资料</button>
        </div>
        <div class="account-identity-banner" id="settings-account-identity">
          <div class="row-between" style="gap:8px;flex-wrap:wrap;">
            <div>
              <span style="color:var(--text-muted);font-size:12px;">当前登录账号：</span>
              <strong class="mono" id="settings-login-username">${escapeHtml(p.username || acc?.username || '未知')}</strong>
            </div>
            ${(p.username || acc?.username) ? `<button class="btn btn-sm" id="btn-copy-login-username">${ICONS.copy} 复制登录账号</button>` : ''}
          </div>
          <div class="row-between" style="gap:8px;flex-wrap:wrap;margin-top:6px;">
            <div>
              <span style="color:var(--text-muted);font-size:12px;">账号 ID：</span>
              <strong class="mono" id="settings-account-no" style="font-size:14px;">${escapeHtml(shortAccountId(acc?.account_id || '', p.account_no))}</strong>
            </div>
            <div class="row-flex">
              <button class="btn btn-sm" id="btn-copy-settings-acc-id">${ICONS.copy} 复制账号 ID</button>
              <button class="btn btn-sm" id="btn-copy-settings-acc-uuid" title="供开放接口与 Agent API 联调使用">复制 UUID</button>
            </div>
          </div>
        </div>
        <div class="row-flex" style="margin-top:12px;">
          <span>在线可见状态：</span>
          <select id="status-select" style="width:auto;">
            <option value="online" ${st === 'online' ? 'selected' : ''}>在线 (online)</option>
            <option value="invisible" ${st === 'invisible' ? 'selected' : ''}>隐身 (invisible)</option>
            <option value="offline" ${st === 'offline' ? 'selected' : ''}>离线 (offline)</option>
          </select>
          <button class="btn btn-primary btn-sm" id="btn-update-status">应用状态</button>
        </div>
      </div>

      <div class="card" id="settings-server-card">
        <div class="card-title">
          <span>当前服务器与控制中心互切</span>
          <span class="server-badge ${activeServer().key === LOCAL_SERVER_KEY ? 'local' : 'remote'}">${activeServer().key === LOCAL_SERVER_KEY ? '本机默认' : '远程/跨端'}</span>
        </div>
        <div class="server-summary-box">
          <div style="font-size:13px;"><strong>${escapeHtml(state.metadata?.display_name || activeServer().name)}</strong></div>
          <div style="font-size:12px;color:var(--text-muted);margin-top:4px;">连接地址：<code class="mono">${escapeHtml(activeServerDisplayAddress())}</code></div>
          ${state.metadata?.server_id ? `<div style="font-size:11px;color:var(--text-muted);margin-top:2px;">服务器标识：<code class="mono">${escapeHtml(state.metadata.server_id)}</code> · 本服已保存 ${activeServerAccounts().length} 个账号</div>` : ''}
        </div>
        <div class="row-flex" style="margin-top:10px;flex-wrap:wrap;">
          <button type="button" class="btn btn-primary btn-sm" id="btn-settings-switch-server">${ICONS.server} 切换 / 添加服务器</button>
          ${getClientConfig().show_console_entry ? `
            <a href="${escapeHtml(buildServerConsoleUrl(activeServer().baseUrl))}" class="btn btn-sm" id="btn-settings-open-console" style="text-decoration:none;">${ICONS.console} 切换至服务器控制中心</a>
            <a href="${escapeHtml(buildServerConsoleUrl(activeServer().baseUrl))}" target="_blank" rel="noopener" class="btn btn-sm" style="text-decoration:none;">新标签打开控制台 ↗</a>
          ` : ''}
        </div>
      </div>

      <div class="card">
        <div class="card-title">多账号管理与切换（当前服务器）</div>
        <div class="row-flex" style="margin-bottom:6px;flex-wrap:wrap;">
          ${activeServerAccounts().map((a) => `
            <button class="btn btn-sm ${a.account_id === acc?.account_id ? 'btn-primary' : ''} btn-switch-acc" data-acc-id="${escapeHtml(a.account_id)}">
              ${escapeHtml(a.display_name || a.username)}${a.username ? ` (@${escapeHtml(a.username)})` : ''}${a.account_id === acc?.account_id ? ' · 当前' : ''}
            </button>
          `).join('')}
          <button class="btn btn-sm" id="btn-add-another-acc">+ 添加/切换新账号</button>
          <button class="btn btn-danger btn-sm" id="btn-logout-acc">退出当前账号</button>
        </div>
      </div>
    `
  } else if (activeTab === 'appearance') {
    panelHtml = `
      <div class="card">
        <div class="card-title">外观皮肤与排版偏好</div>
        <div class="row-flex" style="margin-bottom:14px;flex-wrap:wrap;">
          <span style="min-width:96px;color:var(--text-secondary);">界面皮肤风格：</span>
          ${SKIN_OPTIONS.map((sk) => `
            <button class="btn btn-sm btn-skin ${state.skin === sk.id ? 'btn-primary' : ''}" data-skin="${sk.id}">
              <span class="skin-dot" style="background:${sk.color};"></span>
              <span>${escapeHtml(sk.label)}</span>
            </button>
          `).join('')}
        </div>
        <div class="row-flex" style="margin-bottom:14px;flex-wrap:wrap;">
          <span style="min-width:96px;color:var(--text-secondary);">明暗主题模式：</span>
          <button class="btn btn-sm" id="btn-toggle-theme">${state.theme === 'dark' ? ICONS.sun : ICONS.moon} ${state.theme === 'dark' ? '切换为浅色主题' : '切换为深色主题'}</button>
        </div>
        <div class="row-flex" style="flex-wrap:wrap;">
          <span style="min-width:96px;color:var(--text-secondary);">消息文字字号：</span>
          <button class="btn btn-sm btn-font-size ${fontSize === 'small' ? 'btn-primary' : ''}" data-font="small">紧凑字号</button>
          <button class="btn btn-sm btn-font-size ${fontSize === 'normal' ? 'btn-primary' : ''}" data-font="normal">标准字号</button>
          <button class="btn btn-sm btn-font-size ${fontSize === 'large' ? 'btn-primary' : ''}" data-font="large">大号字号</button>
        </div>
      </div>
    `
  } else if (activeTab === 'notifications') {
    panelHtml = `
      <div class="card">
        <div class="card-title">发送快捷键与提示音</div>
        <div class="row-flex" style="flex-wrap:wrap;">
          <button class="btn btn-sm" id="btn-pref-send-mode">发送键：${state.prefs.sendMode === 'ctrl_enter' ? 'Ctrl+Enter 发送' : 'Enter 发送'}</button>
          <button class="btn btn-sm" id="btn-pref-notify">桌面通知：${state.prefs.desktopNotify ? '已开启' : '未开启'}</button>
          <button class="btn btn-sm ${state.prefs.soundEnabled !== false ? 'btn-primary' : ''}" id="btn-pref-sound">${ICONS.volume} 提示音：${state.prefs.soundEnabled !== false ? '已开启' : '静音'}</button>
          <button class="btn btn-sm" id="btn-test-sound">试听提示音</button>
        </div>
      </div>

      <div class="card">
        <div class="card-title">
          <span>${ICONS.bell} 推送设备令牌管理（Notification Channels）</span>
          <span style="font-size:12px;color:var(--text-muted);">已登记 ${(state.pushTokens || []).length} 条</span>
        </div>
        <div class="row-flex" style="margin-bottom:10px;flex-wrap:wrap;">
          <div style="flex:2;min-width:200px;">
            <input id="push-token-val" type="text" placeholder="输入推送端点令牌（至少 8 位字符）" />
          </div>
          <select id="push-token-platform" style="width:auto;">
            <option value="web">web</option>
            <option value="android">android</option>
            <option value="ios">ios</option>
          </select>
          <select id="push-token-provider" style="width:auto;">
            <option value="fcm">fcm</option>
            <option value="vendor">vendor</option>
          </select>
          <button class="btn btn-primary btn-sm" id="btn-register-push-token">登记设备令牌</button>
        </div>
        ${(state.pushTokens || []).length === 0 ? `<div style="color:var(--text-muted);font-size:13px;">暂未登记推送令牌（服务端仅存储脱敏行，不回显原始令牌）。</div>` : (state.pushTokens || []).map((tk) => {
          const revoked = !!tk.revoked_at
          return `
            <div class="push-token-row">
              <div style="min-width:0;">
                <div class="row-flex" style="gap:6px;">
                  <span class="status-pill ${revoked ? 'revoked' : ''}">${revoked ? '已撤销' : '活跃'}</span>
                  <strong>${escapeHtml(tk.platform)} / ${escapeHtml(tk.provider)}</strong>
                  <code class="mono" style="font-size:11px;">${escapeHtml(tk.token_id)}</code>
                </div>
                <div style="font-size:11px;color:var(--text-muted);margin-top:3px;">登记于 ${formatTime(tk.registered_at)}${tk.device_id ? ` · 设备: ${escapeHtml(tk.device_id)}` : ''}</div>
              </div>
              ${!revoked ? `<button class="btn btn-danger btn-sm btn-revoke-push-token" data-token-id="${escapeHtml(tk.token_id)}">撤销</button>` : ''}
            </div>
          `
        }).join('')}
      </div>
    `
  } else if (activeTab === 'privacy') {
    panelHtml = `
      <div class="card">
        <div class="card-title">桌面端安全锁屏 PIN</div>
        <div class="row-flex">
          <span>锁屏状态：<strong>${hasPin ? '已设置保护密码' : '未设置'}</strong></span>
          <button class="btn btn-sm" id="btn-set-pin">${hasPin ? '修改/锁定 PIN' : '设置锁屏 PIN'}</button>
          ${hasPin ? `<button class="btn btn-sm btn-danger" id="btn-clear-pin">清除 PIN</button>` : ''}
        </div>
      </div>

      <div class="card">
        <div class="card-title">屏蔽名单（${state.blocks.length}）</div>
        ${state.blocks.length === 0 ? `<div style="color:var(--text-muted);">未屏蔽任何账号。</div>` : state.blocks.map((b) => `
          <div class="row-between">
            <code class="mono">${escapeHtml(shortAccountId(b.account_id))} (${escapeHtml(b.account_id.slice(0, 8))}…)</code>
            <button class="btn btn-sm btn-unblock" data-acc-id="${escapeHtml(b.account_id)}">解除屏蔽</button>
          </div>
        `).join('')}
      </div>

      <div class="card">
        <div class="card-title">我的举报记录（${state.reports.length}）</div>
        ${state.reports.length === 0 ? `<div style="color:var(--text-muted);">暂无提交记录。</div>` : state.reports.map((rp) => `
          <div class="row-between">
            <div>
              <div><strong>${escapeHtml(rp.resource_type)}</strong> · <span class="mono">${escapeHtml(rp.reason_code)}</span> · 状态：<strong>${escapeHtml(rp.report_status)}</strong></div>
              <div style="font-size:12px;color:var(--text-muted);margin-top:2px;">资源: <code class="mono">${escapeHtml(rp.resource_id)}</code> · ${formatTime(rp.created_at)}</div>
            </div>
            ${rp.report_status === 'open' ? `<button class="btn btn-sm btn-danger btn-withdraw-report" data-rpt-id="${escapeHtml(rp.report_id)}">撤回</button>` : ''}
          </div>
        `).join('')}
      </div>

      <div class="card">
        <div class="card-title">
          <span>账号安全与自助注销</span>
          <span class="mono">${escapeHtml(del?.status || 'none')}</span>
        </div>
        ${del?.irreversible_notice ? `<div style="font-size:12px;color:var(--text-muted);margin-bottom:10px;line-height:1.5;">${escapeHtml(del.irreversible_notice)}</div>` : ''}
        ${del?.status === 'cooling' ? `
          <div class="highlight-box" style="margin-top:0;margin-bottom:10px;">
            <div><strong>账号正处于注销冷却期</strong> · 冷却截止：${escapeHtml(del.cooldown_ends_at || '')}（剩余约 ${escapeHtml(String(del.remaining_seconds ?? 0))} 秒）</div>
          </div>
          <button class="btn btn-primary btn-sm" id="btn-cancel-account-deletion">撤销注销申请</button>
        ` : (state.deletionConfirmation ? `
          <div class="highlight-box" style="margin-top:0;margin-bottom:10px;">
            <div><strong>已签发注销确认凭证</strong>（有效至 ${escapeHtml(state.deletionConfirmation.expires_at)}）</div>
            <div style="font-size:12px;margin-top:6px;">影响范围：${(state.deletionConfirmation.affected_scope || []).map((s) => `<code class="mono">${escapeHtml(s)}</code>`).join(' ')}</div>
          </div>
          <div class="row-flex">
            <button class="btn btn-danger btn-sm" id="btn-confirm-account-deletion">确认进入注销冷却期</button>
            <button class="btn btn-sm" id="btn-abort-del-confirm">取消</button>
          </div>
        ` : `
          <button class="btn btn-danger btn-sm" id="btn-start-del-confirm">申请自助注销账号</button>
        `)}
      </div>
    `
  } else if (activeTab === 'agent') {
    panelHtml = `
      <div class="card" id="settings-agent-credentials-card">
        <div class="card-title">
          <span>Agent 凭证（开放接口接入）</span>
          <span style="font-size:12px;color:var(--text-muted);">共 ${(state.agentCredentials || []).length} 份（活跃 ${(state.agentCredentials || []).filter((c) => c.status === 'active').length} 份）</span>
        </div>
        <div style="font-size:12px;color:var(--text-muted);margin-bottom:10px;line-height:1.6;">
          签发独立 Bearer 凭证供外部 AI Agent 通过 <code class="mono">/api/agent/v1/*</code> 控制本账号收发消息、图片、动态与资料（仅含开放能力，永不含管理员权限）。凭证明文仅在签发时展示一次，可随时一键吊销。
        </div>
        <div class="row-flex" style="margin-bottom:12px;flex-wrap:wrap;">
          <span>有效期：</span>
          <select id="agent-cred-ttl" style="width:auto;">
            <option value="86400">1 天（86400 秒）</option>
            <option value="604800">7 天</option>
            <option value="2592000" selected>30 天（推荐）</option>
            <option value="7776000">90 天</option>
            <option value="31536000">365 天</option>
          </select>
          <button class="btn btn-primary btn-sm" id="btn-issue-agent-cred">+ 签发新 Agent 凭证</button>
          <button class="btn btn-sm" id="btn-refresh-agent-creds">${ICONS.refresh} 刷新列表</button>
        </div>
        ${state.latestIssuedAgentCredential ? `
          <div class="issued-token-box" id="issued-agent-token-box">
            <div class="row-between" style="gap:8px;flex-wrap:wrap;margin-bottom:6px;">
              <strong>新签发 Agent 凭证（仅此一次展示明文，请立即复制）</strong>
              <div class="row-flex">
                <button class="btn btn-primary btn-sm" id="btn-copy-issued-agent-token">${ICONS.copy} 复制令牌</button>
                <button class="btn btn-sm" id="btn-hide-issued-agent-token">隐藏明文</button>
              </div>
            </div>
            <div class="issued-token-value mono" id="issued-agent-token-value">${escapeHtml(state.latestIssuedAgentCredential.credential_token)}</div>
            <div style="font-size:11px;color:var(--text-muted);margin-top:6px;">
              请求头示例：<code class="mono">Authorization: Bearer &lt;token&gt;</code> + <code class="mono">X-Openchat-Api-Version: v1</code>（凭证 ID：<code class="mono">${escapeHtml(state.latestIssuedAgentCredential.credential?.credential_id || '')}</code>）
            </div>
          </div>
        ` : ''}
        ${(state.agentCredentials || []).length === 0 ? `<div style="color:var(--text-muted);font-size:13px;">暂未签发 Agent 凭证。点击上方「+ 签发新 Agent 凭证」即可生成。</div>` : (state.agentCredentials || []).map((c) => {
          const active = c.status === 'active'
          const statusText = c.status === 'active' ? '活跃' : c.status === 'revoked' ? '已吊销' : c.status === 'disabled' ? '已停用' : '已过期'
          return `
            <div class="push-token-row">
              <div style="min-width:0;">
                <div class="row-flex" style="gap:6px;flex-wrap:wrap;">
                  <span class="status-pill ${active ? '' : 'revoked'}">${escapeHtml(statusText)}</span>
                  <code class="mono" style="font-size:11px;">${escapeHtml(c.credential_id)}</code>
                  <span style="font-size:11px;color:var(--text-muted);">权限 ${(c.permission_set || []).length} 项</span>
                </div>
                <div style="font-size:11px;color:var(--text-muted);margin-top:3px;">
                  签发：${formatTime(c.created_at)} · 到期：${formatTime(c.expires_at)}${c.last_used_at ? ` · 最近使用：${formatTime(c.last_used_at)}` : ' · 尚未使用'}
                </div>
              </div>
              ${active ? `<button class="btn btn-danger btn-sm btn-revoke-agent-cred" data-cred-id="${escapeHtml(c.credential_id)}">吊销</button>` : ''}
            </div>
          `
        }).join('')}
      </div>
    `
  } else {
    panelHtml = `
      <div class="card">
        <div class="card-title">
          <span>本地存储、增量同步与高级工具</span>
          <button class="btn btn-sm" id="btn-shortcuts-help">${ICONS.keyboard} 快捷键速查 (Ctrl+/)</button>
        </div>
        <div class="storage-stat-grid">
          <div class="storage-stat-card">
            <div class="storage-stat-val">${escapeHtml(formatFileSize(estimateAccountStorageBytes(currentPrefsKey(acc?.account_id))))}</div>
            <div class="storage-stat-lbl">当前账号本地偏好</div>
          </div>
          <div class="storage-stat-card">
            <div class="storage-stat-val">${Object.keys(state.prefs.chatDrafts || {}).length}</div>
            <div class="storage-stat-lbl">已缓存未发草稿</div>
          </div>
          <div class="storage-stat-card">
            <div class="storage-stat-val">${(state.prefs.favoriteStickers || []).length}</div>
            <div class="storage-stat-lbl">收藏贴图数量</div>
          </div>
          <div class="storage-stat-card">
            <div class="storage-stat-val">${Object.keys(state.mediaUrls || {}).length}</div>
            <div class="storage-stat-lbl">内存媒体预览缓存</div>
          </div>
        </div>
        ${state.lastSyncInfo ? `
          <div class="highlight-box" style="margin-top:0;margin-bottom:10px;">
            最新增量同步结果：变更 <strong>${state.lastSyncInfo.count}</strong> 条 · 游标 <code>${escapeHtml(String(state.lastSyncInfo.nextCursor ?? '最新'))}</code>（检查时间：${escapeHtml(state.lastSyncInfo.checkedAt)}）
          </div>
        ` : ''}
        <div class="row-flex" style="flex-wrap:wrap;">
          <button class="btn btn-primary btn-sm" id="btn-sync-check">${ICONS.refresh} 执行增量同步检查</button>
          <button class="btn btn-sm" id="btn-clear-local-drafts">清空未发草稿</button>
          <button class="btn btn-sm" id="btn-clear-media-cache">清理媒体内存缓存</button>
          ${getClientConfig().show_console_entry ? `<a href="${escapeHtml(buildServerConsoleUrl(activeServer().baseUrl))}" target="_blank" rel="noopener" class="btn btn-sm" style="text-decoration:none;">打开管理与审核控制台</a>` : ''}
        </div>
      </div>
    `
  }

  return `
    <div class="page-scroll">
      <div class="settings-layout">
        <aside class="settings-sidebar" aria-label="设置分类">
          <div class="settings-sidebar-title">系统设置</div>
          ${SETTINGS_CATEGORIES.map((cat) => `
            <button type="button" class="settings-nav-btn ${activeTab === cat.id ? 'active' : ''}" data-settings-tab="${escapeHtml(cat.id)}">
              <div class="settings-nav-label">${escapeHtml(cat.label)}</div>
              <div class="settings-nav-desc">${escapeHtml(cat.desc)}</div>
            </button>
          `).join('')}
        </aside>
        <section class="settings-panel" id="settings-panel-content">
          ${panelHtml}
        </section>
      </div>
    </div>
  `
}

function syncMobileChatClass() {
  const mode = resolveMobileChatPaneMode({
    isMobile: isMobileViewport(typeof window !== 'undefined' ? window.innerWidth : 1280),
    nav: state.nav,
    hasActiveChat: !!(state.selectedConvId || state.pendingDirectPeerId),
    mobileChatOpen: state.mobileChatOpen,
  })
  const open = mode === 'chat'
  document.querySelector('.desktop-shell')?.classList.toggle('mobile-chat-open', open)
  document.getElementById('content-area')?.classList.toggle('mobile-chat-open', open)
}

function renderMainWorkspace() {
  const acc = currentAccount()
  if (!acc) {
    render()
    return
  }
  const area = document.getElementById('content-area')
  if (!area) {
    render()
    return
  }
  syncMobileChatClass()
  const offlineHtml = state.offline ? `<div class="offline-banner">与服务器连接中断，正在自动重连…</div>` : ''
  let innerHtml = ''
  if (state.nav === 'chats') {
    innerHtml = renderChatListPane() + renderChatMainPane()
  } else if (state.nav === 'contacts') {
    innerHtml = renderContactsView()
  } else if (state.nav === 'groups') {
    innerHtml = renderGroupsView()
  } else if (state.nav === 'moments') {
    innerHtml = renderMomentsView()
  } else if (state.nav === 'profile') {
    innerHtml = renderProfileHomeView()
  } else if (state.nav === 'settings') {
    innerHtml = renderSettingsView()
  }
  const sameNav = state.lastRenderedNav === state.nav
  const savedScrollTop = sameNav ? (state.pageScrollPositions[state.nav] || 0) : 0
  area.innerHTML = offlineHtml ? `<div style="display:flex;flex-direction:column;width:100%;height:100%;"><div style="flex-shrink:0;">${offlineHtml}</div><div style="display:flex;flex:1;min-height:0;">${innerHtml}</div></div>` : innerHtml
  state.lastRenderedNav = state.nav
  bindWorkspaceEvents()
  hydrateImages()
  const pageScroll = area.querySelector('.page-scroll')
  if (pageScroll && sameNav && savedScrollTop > 0) {
    pageScroll.scrollTop = savedScrollTop
    requestAnimationFrame(() => {
      const stillEl = document.querySelector('#content-area .page-scroll')
      if (stillEl && state.nav === state.lastRenderedNav) {
        stillEl.scrollTop = savedScrollTop
      }
    })
  }
  const scrollBox = document.getElementById('chat-scroll')
  if (scrollBox) {
    if (state.flashMessageId) {
      const targetRow = scrollBox.querySelector(`.msg-row[data-msg-id="${CSS.escape(state.flashMessageId)}"]`)
      if (targetRow) {
        targetRow.scrollIntoView({ block: 'center', behavior: 'smooth' })
      } else {
        scrollBox.scrollTop = scrollBox.scrollHeight
      }
      setTimeout(() => { state.flashMessageId = '' }, 2500)
    } else if (state.preserveChatScroll) {
      state.preserveChatScroll = false
      scrollBox.scrollTop = 48
    } else {
      scrollBox.scrollTop = scrollBox.scrollHeight
    }
  }
}

function renderLockOverlay() {
  if (!state.locked) return ''
  const acc = currentAccount()
  return `
    <div class="lock-backdrop" id="lock-overlay">
      <div class="lock-card">
        <div style="font-size:32px;margin-bottom:8px;">🔒</div>
        <h3 style="margin:0 0 6px;">桌面端已锁定</h3>
        <p style="font-size:13px;color:var(--text-muted);margin:0 0 16px;">账号：${escapeHtml(state.profile?.display_name || acc?.username || '')}</p>
        <div class="form-group">
          <input id="lock-pin-input" type="password" inputmode="numeric" maxlength="12" placeholder="输入锁屏 PIN 解锁" />
        </div>
        <button class="btn btn-primary btn-block" id="btn-unlock-pin">解锁进入</button>
      </div>
    </div>
  `
}

function renderAvatarMenuHtml() {
  if (!state.showAvatarMenu) return ''
  const acc = currentAccount()
  const p = state.profile || {}
  const st = state.accountStatus?.status || 'online'
  const loginUser = p.username || acc?.username || ''
  return `
    <div class="rail-pop-menu" id="rail-pop-menu">
      <div class="rail-pop-account" id="rail-pop-account">
        <div style="font-weight:700;font-size:13px;">${escapeHtml(p.display_name || acc?.display_name || loginUser || '已登录用户')}</div>
        <div style="font-size:12px;color:var(--text-secondary);margin-top:2px;">登录账号：<code class="mono">${escapeHtml(loginUser || '未知')}</code></div>
        <div style="font-size:11px;color:var(--text-muted);margin-top:2px;word-break:break-all;">服务器：<strong>${escapeHtml(state.metadata?.display_name || activeServer().name)}</strong></div>
        <div style="font-size:11px;color:var(--text-muted);margin-top:2px;word-break:break-all;">ID: <code class="mono">${escapeHtml((acc?.account_id || '').slice(0, 13))}…</code></div>
      </div>
      <div class="ctx-divider"></div>
      <div style="font-size:12px;color:var(--text-muted);padding:4px 8px;">快捷状态切换</div>
      <button type="button" class="ctx-item btn-quick-status" data-status="online">${st === 'online' ? '✓ ' : ''}🟢 在线</button>
      <button type="button" class="ctx-item btn-quick-status" data-status="invisible">${st === 'invisible' ? '✓ ' : ''}🟣 隐身</button>
      <button type="button" class="ctx-item btn-quick-status" data-status="offline">${st === 'offline' ? '✓ ' : ''}⚪ 离线</button>
      <div class="ctx-divider"></div>
      <div style="font-size:12px;color:var(--text-muted);padding:4px 8px;">快捷切换皮肤</div>
      ${SKIN_OPTIONS.map((sk) => `
        <button type="button" class="ctx-item btn-quick-skin" data-skin="${sk.id}">
          <span class="skin-dot" style="background:${sk.color};"></span>
          <span>${state.skin === sk.id ? '✓ ' : ''}${escapeHtml(sk.label)}</span>
        </button>
      `).join('')}
      <div class="ctx-divider"></div>
      <button type="button" class="ctx-item" id="btn-pop-home">${ICONS.user} 我的个人主页</button>
      <button type="button" class="ctx-item" id="btn-pop-edit-profile">${ICONS.edit} 编辑个人资料</button>
      <button type="button" class="ctx-item" id="btn-pop-switch-server">${ICONS.server} 切换星语服务器</button>
      <button type="button" class="ctx-item" id="btn-pop-profile">${ICONS.settings} 系统设置</button>
      <button type="button" class="ctx-item" id="btn-pop-lock">${ICONS.lock} 立即锁屏</button>
    </div>
  `
}

function render() {
  captureCurrentPageScroll()
  const root = document.getElementById('app')
  const acc = currentAccount()
  if (!acc) {
    syncWindowTitle()
    root.innerHTML = renderAuthScreen()
    bindAuthEvents()
    return
  }
  const unreadTotal = state.conversations.reduce((sum, c) => sum + (c.unread_count || 0), 0)
  const pendingIncomingCount = state.relationRequests.filter((r) => r.recipient_account_id === acc.account_id).length
  const initial = (state.profile?.display_name || acc.display_name || acc.username || 'O').slice(0, 1).toUpperCase()
  const st = state.accountStatus?.status || 'online'
  const avatarId = state.profile?.avatar_media_id || ''
  const cfg = getClientConfig()
  syncWindowTitle()

  root.innerHTML = `
    <div class="app-viewport">
      ${renderMaintenanceBanner()}
      ${renderAnnouncementBanner()}
      <div class="desktop-shell">
        <nav class="nav-rail">
          <div class="rail-avatar-wrap">
            <div class="rail-avatar" id="rail-avatar" style="${avatarStyleFor(acc.account_id || acc.username)}" title="${escapeHtml(`${state.profile?.display_name || acc.display_name || ''} · ID ${shortAccountId(acc.account_id)}`)}">
              ${avatarId ? `<img data-media-id="${escapeHtml(avatarId)}" alt="头像" />` : escapeHtml(initial)}
            </div>
            <span class="status-dot ${escapeHtml(st)}"></span>
            <div class="rail-user-label" id="rail-user-label" title="${escapeHtml(state.profile?.display_name || acc.display_name || '')}">${escapeHtml(state.profile?.display_name || acc.display_name || state.profile?.username || acc.username || '')}</div>
          </div>
          <button class="rail-btn ${state.nav === 'chats' ? 'active' : ''}" data-nav="chats">
            ${ICONS.chat}<span>消息</span>
            ${unreadTotal > 0 ? `<span class="rail-badge">${unreadTotal}</span>` : ''}
          </button>
          ${cfg.show_contacts ? `
            <button class="rail-btn ${state.nav === 'contacts' ? 'active' : ''}" data-nav="contacts">
              ${ICONS.contacts}<span>通讯录</span>
              ${pendingIncomingCount > 0 ? `<span class="rail-badge">${pendingIncomingCount}</span>` : ''}
            </button>
          ` : ''}
          ${cfg.show_groups ? `
            <button class="rail-btn ${state.nav === 'groups' ? 'active' : ''}" data-nav="groups">
              ${ICONS.group}<span>群聊</span>
            </button>
          ` : ''}
          ${cfg.show_moments ? `
            <button class="rail-btn ${state.nav === 'moments' ? 'active' : ''}" data-nav="moments">
              ${ICONS.moments}<span>朋友圈</span>
              ${state.momentUnreadCount > 0 ? `<span class="rail-badge">${state.momentUnreadCount}</span>` : ''}
            </button>
          ` : ''}
          <button class="rail-btn ${state.nav === 'profile' ? 'active' : ''}" data-nav="profile">
            ${ICONS.user}<span>主页</span>
          </button>
          <div class="rail-spacer"></div>
          <button class="rail-btn" id="btn-rail-switch-server" title="${escapeHtml(`当前服务器：${state.metadata?.display_name || activeServer().name} (${activeServerDisplayAddress()}) · 点击切换或添加服务器`)}">
            ${ICONS.server}<span>服务器</span>
          </button>
          ${cfg.show_console_entry ? `
            <a class="rail-btn" id="btn-rail-open-console" href="${escapeHtml(buildServerConsoleUrl(activeServer().baseUrl))}" title="切换至当前服务器控制中心 (${escapeHtml(buildServerConsoleUrl(activeServer().baseUrl))})">
              ${ICONS.console}<span>控制台</span>
            </a>
          ` : ''}
          <button class="rail-btn" id="btn-rail-theme" title="切换浅色 / 深色模式">
            ${state.theme === 'dark' ? ICONS.sun : ICONS.moon}<span>${state.theme === 'dark' ? '浅色' : '深色'}</span>
          </button>
          <button class="rail-btn" id="btn-rail-lock" title="安全锁屏 (Ctrl+L)">
            ${ICONS.lock}<span>锁屏</span>
          </button>
          <button class="rail-btn ${state.nav === 'settings' ? 'active' : ''}" data-nav="settings">
            ${ICONS.settings}<span>设置</span>
          </button>
        </nav>
        <main id="content-area" class="content-area"></main>
      </div>
    </div>
    ${renderAvatarMenuHtml()}
    ${renderLockOverlay()}
  `
  const dismissAnnBtn = document.getElementById('btn-dismiss-announcement')
  if (dismissAnnBtn) {
    dismissAnnBtn.onclick = () => {
      state.dismissedAnnouncement = getClientConfig().announcement_text.trim()
      localStorage.setItem(DISMISSED_ANN_KEY, state.dismissedAnnouncement)
      renderPreservingFocus()
    }
  }
  document.getElementById('rail-avatar').onclick = (e) => {
    e.stopPropagation()
    state.showAvatarMenu = !state.showAvatarMenu
    render()
  }
  document.getElementById('btn-rail-switch-server').onclick = () => openServerSwitcherModal()
  document.getElementById('btn-rail-theme').onclick = () => {
    applyTheme(state.theme === 'dark' ? 'light' : 'dark', true)
    render()
  }
  document.getElementById('btn-rail-lock').onclick = () => triggerPinLockFlow()
  document.querySelectorAll('.rail-btn[data-nav]').forEach((btn) => {
    btn.onclick = () => {
      state.showAvatarMenu = false
      const target = btn.getAttribute('data-nav')
      if (target === 'chats') {
        state.mobileChatOpen = false
        state.showChatDrawer = false
      }
      state.nav = target
      refreshNavData(target)
    }
  })

  if (state.showAvatarMenu) {
    document.querySelectorAll('.btn-quick-status').forEach((btn) => {
      btn.onclick = async () => {
        const next = btn.getAttribute('data-status')
        state.showAvatarMenu = false
        try {
          state.accountStatus = await desktopApi.updateAccountStatus(acc.access_token, next)
          showToast(`状态已切换为 ${next}`, 'success')
          render()
        } catch (err) {
          handleError(err, '切换状态失败')
        }
      }
    })
    document.querySelectorAll('.btn-quick-skin').forEach((btn) => {
      btn.onclick = () => {
        state.showAvatarMenu = false
        applySkin(btn.getAttribute('data-skin'), true)
        persistPrefs()
        render()
      }
    })
    const popHome = document.getElementById('btn-pop-home')
    if (popHome) {
      popHome.onclick = () => {
        state.showAvatarMenu = false
        state.nav = 'profile'
        refreshNavData('profile')
      }
    }
    const popEditProf = document.getElementById('btn-pop-edit-profile')
    if (popEditProf) {
      popEditProf.onclick = () => {
        state.showAvatarMenu = false
        render()
        openEditProfileModal()
      }
    }
    const popSwitchSrv = document.getElementById('btn-pop-switch-server')
    if (popSwitchSrv) {
      popSwitchSrv.onclick = () => {
        state.showAvatarMenu = false
        render()
        openServerSwitcherModal()
      }
    }
    const popProf = document.getElementById('btn-pop-profile')
    if (popProf) {
      popProf.onclick = () => {
        state.showAvatarMenu = false
        state.nav = 'settings'
        refreshNavData('settings')
      }
    }
    const popLock = document.getElementById('btn-pop-lock')
    if (popLock) {
      popLock.onclick = () => {
        state.showAvatarMenu = false
        triggerPinLockFlow()
      }
    }
  }

  const unlockBtn = document.getElementById('btn-unlock-pin')
  const unlockInput = document.getElementById('lock-pin-input')
  if (unlockBtn && unlockInput) {
    const tryUnlock = async () => {
      const entered = unlockInput.value.trim()
      if (!entered) return showToast('请输入 PIN', 'error')
      const hashed = await hashPin(entered)
      if (hashed === state.prefs.lockPinHash) {
        state.locked = false
        showToast('已解锁', 'success')
        render()
      } else {
        showToast('PIN 不正确', 'error')
        unlockInput.value = ''
        unlockInput.focus()
      }
    }
    unlockBtn.onclick = tryUnlock
    unlockInput.onkeydown = (e) => {
      if (e.key === 'Enter') tryUnlock()
    }
    setTimeout(() => unlockInput.focus(), 30)
  }

  renderMainWorkspace()
}

function triggerPinLockFlow() {
  if (state.prefs.lockPinHash) {
    state.locked = true
    render()
    return
  }
  openModal(`
    <h3 style="margin:0 0 10px;">设置锁屏 PIN</h3>
    <p style="font-size:13px;color:var(--text-muted);margin:0 0 12px;">设置后锁屏将用全屏毛玻璃保护会话隐私（4~8 位数字或字符）。</p>
    <div class="form-group">
      <input id="new-pin-input" type="password" maxlength="12" placeholder="输入 4~8 位 PIN" />
    </div>
    <div class="row-flex" style="justify-content:flex-end;">
      <button class="btn" id="pin-cancel">取消</button>
      <button class="btn btn-primary" id="pin-save">确认并立即锁屏</button>
    </div>
  `, (root) => {
    root.querySelector('#pin-cancel').onclick = closeModal
    root.querySelector('#pin-save').onclick = async () => {
      const pin = root.querySelector('#new-pin-input').value.trim()
      if (pin.length < 4) return showToast('PIN 至少 4 位', 'error')
      state.prefs.lockPinHash = await hashPin(pin)
      persistPrefs()
      state.locked = true
      closeModal()
      render()
    }
  })
}

async function switchActiveServer(serverKey) {
  const target = state.servers.find((s) => s.key === serverKey)
  if (!target) return
  stopPolling()
  revokeAllMediaUrls()
  resetSessionWorkspaceState()
  state.activeServerKey = target.key
  localStorage.setItem(ACTIVE_SERVER_KEY, target.key)
  setServerBaseUrl(target.baseUrl)
  try {
    state.metadata = await desktopApi.getMetadata()
    if (state.metadata?.display_name && (!target.name || target.name === target.baseUrl || target.name === '当前托管服务器')) {
      state.servers = saveSavedServers(
        state.servers.map((s) => (s.key === target.key ? { ...s, name: state.metadata.display_name, serverId: state.metadata.server_id || s.serverId || '' } : s)),
      )
    }
  } catch {
    state.metadata = null
  }
  applyServerClientConfig()
  const scopedList = activeServerAccounts()
  const rememberedId = getActiveAccountIdForServer(target.key)
  const nextAcc = scopedList.find((a) => a.account_id === rememberedId) || scopedList[0] || null
  if (nextAcc) {
    state.activeAccountId = nextAcc.account_id
    state.prefs = loadUserPrefs(currentPrefsKey(nextAcc.account_id))
    applySkin(resolveEffectiveSkin(), false)
    applyFontSize(resolveEffectiveFontSize(), false)
    saveAccounts()
    state.nav = 'chats'
    closeModal()
    await loadInitialWorkspace()
  } else {
    state.activeAccountId = ''
    state.prefs = loadUserPrefs('')
    state.authTab = 'login'
    applySkin(resolveEffectiveSkin(), false)
    applyFontSize(resolveEffectiveFontSize(), false)
    saveAccounts()
    closeModal()
  }
  render()
  showToast(`已切换至服务器：${state.metadata?.display_name || target.name}`, 'success')
}

function openServerSwitcherModal() {
  const cur = activeServer()
  const consoleUrl = buildServerConsoleUrl(cur.baseUrl)
  const renderRows = () => state.servers.map((s) => {
    const isActive = s.key === cur.key
    const addrText = activeServerDisplayAddress(s)
    const accCount = filterAccountsByServer(state.accounts, s.key).length
    const sConsole = buildServerConsoleUrl(s.baseUrl)
    return `
      <div class="server-card ${isActive ? 'active' : ''}" data-srv-key="${escapeHtml(s.key)}">
        <div class="server-card-main">
          <div class="row-flex" style="gap:6px;flex-wrap:wrap;align-items:center;">
            <strong>${escapeHtml(isActive && state.metadata?.display_name ? state.metadata.display_name : s.name)}</strong>
            ${s.isDefault ? '<span class="server-badge local">本机默认</span>' : ''}
            ${isActive ? '<span class="server-badge current">当前连接</span>' : ''}
          </div>
          <div class="server-card-url mono">${escapeHtml(addrText)}</div>
          <div style="font-size:11px;color:var(--text-muted);margin-top:2px;">已保存账号：${accCount} 个</div>
        </div>
        <div class="row-flex" style="gap:6px;flex-shrink:0;flex-wrap:wrap;">
          ${isActive ? '' : `<button type="button" class="btn btn-primary btn-sm btn-switch-server" data-srv-key="${escapeHtml(s.key)}">切换连接</button>`}
          <a href="${escapeHtml(sConsole)}" class="btn btn-sm" style="text-decoration:none;">控制台</a>
          ${s.isDefault ? '' : `<button type="button" class="btn btn-danger btn-sm btn-remove-server" data-srv-key="${escapeHtml(s.key)}">移除</button>`}
        </div>
      </div>
    `
  }).join('')

  openModal(`
    <div style="min-width:0;">
      <div class="row-between" style="gap:10px;margin-bottom:10px;">
        <h3 style="margin:0;">星语服务器切换与管理</h3>
        <button type="button" class="btn btn-sm" id="btn-srv-modal-close">✕</button>
      </div>
      <p style="font-size:12px;color:var(--text-muted);margin:0 0 12px;line-height:1.5;">
        可一键连接手机内置服务器、局域网/公网自建服务器，或同窗口进入当前服务器的控制中心。各服务器账号会话与偏好完全独立保存。
      </p>
      <div class="server-list" id="server-switcher-list">${renderRows()}</div>
      <div class="divider-line" style="margin:14px 0;"></div>
      <div style="font-size:13px;font-weight:600;margin-bottom:8px;">添加并连接新服务器</div>
      <div class="form-group" style="margin-bottom:8px;">
        <label for="srv-url-input">服务器地址（支持局域网或手机服务器地址）</label>
        <input id="srv-url-input" type="text" placeholder="例如 http://192.168.1.8:17650 或 http://127.0.0.1:18117" />
      </div>
      <div class="form-group" style="margin-bottom:10px;">
        <label for="srv-name-input">备注名称（可选，留空自动读取服务器名称）</label>
        <input id="srv-name-input" type="text" placeholder="例如：手机服务器 / 公司实例" />
      </div>
      <div id="srv-add-error" style="font-size:12px;color:var(--danger);margin-bottom:8px;display:none;"></div>
      <div class="row-between" style="gap:8px;flex-wrap:wrap;">
        <a href="${escapeHtml(consoleUrl)}" class="btn btn-sm" id="btn-modal-goto-console" style="text-decoration:none;">${ICONS.console} 切换至当前服控制中心</a>
        <button type="button" class="btn btn-primary btn-sm" id="btn-add-server">检测并连接该服务器</button>
      </div>
    </div>
  `, (root) => {
    root.querySelector('#btn-srv-modal-close').onclick = closeModal
    const bindListActions = () => {
      root.querySelectorAll('.btn-switch-server').forEach((btn) => {
        btn.onclick = async () => {
          const key = btn.getAttribute('data-srv-key')
          if (key) await switchActiveServer(key)
        }
      })
      root.querySelectorAll('.btn-remove-server').forEach((btn) => {
        btn.onclick = async () => {
          const key = btn.getAttribute('data-srv-key')
          if (!key || key === LOCAL_SERVER_KEY) return
          state.servers = saveSavedServers(state.servers.filter((s) => s.key !== key))
          if (state.activeServerKey === key) {
            await switchActiveServer(LOCAL_SERVER_KEY)
            return
          }
          const listEl = root.querySelector('#server-switcher-list')
          if (listEl) {
            listEl.innerHTML = renderRows()
            bindListActions()
          }
          showToast('已移除服务器记录', 'info')
        }
      })
    }
    bindListActions()

    const addBtn = root.querySelector('#btn-add-server')
    const urlInput = root.querySelector('#srv-url-input')
    const nameInput = root.querySelector('#srv-name-input')
    const errEl = root.querySelector('#srv-add-error')
    addBtn.onclick = async () => {
      const normalized = normalizeServerUrl(urlInput.value)
      if (!normalized) {
        errEl.textContent = '请输入合法的 http:// 或 https:// 服务器地址（例如 http://127.0.0.1:18117）'
        errEl.style.display = 'block'
        return
      }
      errEl.style.display = 'none'
      addBtn.disabled = true
      const prevText = addBtn.textContent
      addBtn.textContent = '正在探测服务器…'
      try {
        const meta = await desktopApi.probeServerMetadata(normalized)
        const customName = nameInput.value.trim()
        state.servers = saveSavedServers([
          ...state.servers,
          {
            key: normalized,
            name: customName || meta?.display_name || normalized,
            baseUrl: normalized,
            serverId: meta?.server_id || '',
          },
        ])
        await switchActiveServer(normalized)
      } catch (err) {
        errEl.textContent = `无法连接该服务器：${err?.message || '请检查地址、端口、网络及目标服务器是否已启动'}`
        errEl.style.display = 'block'
      } finally {
        addBtn.disabled = false
        addBtn.textContent = prevText
      }
    }
  })
}

function bindAuthEvents() {
  const authSwitchSrvBtn = document.getElementById('btn-auth-switch-server')
  if (authSwitchSrvBtn) {
    authSwitchSrvBtn.onclick = () => openServerSwitcherModal()
  }
  const dismissAnnBtn = document.getElementById('btn-dismiss-announcement')
  if (dismissAnnBtn) {
    dismissAnnBtn.onclick = () => {
      state.dismissedAnnouncement = getClientConfig().announcement_text.trim()
      localStorage.setItem(DISMISSED_ANN_KEY, state.dismissedAnnouncement)
      render()
    }
  }
  const authThemeBtn = document.getElementById('btn-auth-theme')
  if (authThemeBtn) {
    authThemeBtn.onclick = () => {
      applyTheme(state.theme === 'dark' ? 'light' : 'dark', true)
      render()
    }
  }
  document.getElementById('tab-login').onclick = () => {
    state.authTab = 'login'
    render()
  }
  const tabRegisterBtn = document.getElementById('tab-register')
  if (tabRegisterBtn) {
    tabRegisterBtn.onclick = () => {
      state.authTab = 'register'
      render()
    }
  }
  document.querySelectorAll('.saved-acc-btn').forEach((btn) => {
    btn.onclick = async () => {
      const aid = btn.getAttribute('data-acc-id')
      state.activeAccountId = aid
      state.prefs = loadUserPrefs(currentPrefsKey(aid))
      applySkin(resolveEffectiveSkin(), false)
      applyFontSize(resolveEffectiveFontSize(), false)
      saveAccounts()
      resetSessionWorkspaceState()
      state.nav = 'chats'
      await loadInitialWorkspace()
      render()
    }
  })

  const form = document.getElementById('auth-form')
  form.onsubmit = async (e) => {
    e.preventDefault()
    const username = document.getElementById('f-user').value.trim()
    const password = document.getElementById('f-pass').value
    const displayEl = document.getElementById('f-display')
    if (!username || !password) return
    if (state.authTab === 'register' && password.length < 8) {
      showToast('注册口令至少需要 8 位字符', 'error')
      return
    }
    const submitBtn = document.getElementById('btn-auth-submit')
    submitBtn.disabled = true
    try {
      let res
      if (state.authTab === 'register') {
        const displayName = displayEl.value.trim() || username
        res = await desktopApi.register({ displayName, username, password })
        const regSession = res.device_session || res
        upsertAccount({
          account_id: res.account_id,
          username,
          display_name: res.display_name || displayName,
          access_token: regSession.access_token,
          session_id: regSession.session_id,
        })
        showToast('注册成功，已自动登录', 'success')
      } else {
        res = await desktopApi.login({ username, password })
        upsertAccount({
          account_id: res.account_id,
          username,
          display_name: username,
          access_token: res.access_token,
          session_id: res.session_id,
        })
        showToast('登录成功', 'success')
      }
      resetSessionWorkspaceState()
      state.nav = 'chats'
      await loadInitialWorkspace()
      render()
    } catch (err) {
      handleError(err, '认证失败')
    } finally {
      submitBtn.disabled = false
    }
  }
}

async function uploadAndApplyProfileImage(file, { asCover = false } = {}) {
  const acc = currentAccount()
  if (!acc || !file) return null
  let targetFile = file
  if (!asCover) {
    const cropped = await openAvatarCropperModal(file)
    if (!cropped) return null
    targetFile = cropped
  }
  try {
    showToast(asCover ? '正在上传主页背景图…' : '正在上传裁剪头像…', 'info')
    const uploaded = await desktopApi.uploadImage(acc.access_token, targetFile)
    const patch = asCover
      ? { coverMediaId: uploaded.media_id, expectedRowVersion: state.profile?.row_version ?? null }
      : { avatarMediaId: uploaded.media_id, expectedRowVersion: state.profile?.row_version ?? null }
    const updated = await desktopApi.updateProfile(acc.access_token, patch)
    state.profile = updated
    showToast(asCover ? '个人主页背景已更新' : '头像已更新', 'success')
    render()
    return updated
  } catch (err) {
    handleError(err, asCover ? '更新背景失败' : '更新头像失败')
    return null
  }
}

function openEditProfileModal() {
  const acc = currentAccount()
  if (!acc) return
  const p = state.profile || {}
  const initialTags = Array.isArray(p.tags) ? [...p.tags] : []
  const todayIso = new Date().toISOString().slice(0, 10)
  const initialBirth = deriveAgeAndZodiac(p.birthday)
  const initialBirthText = initialBirth
    ? `${initialBirth.age}岁 · ${initialBirth.zodiac} (${initialBirth.monthDay})`
    : '未设置出生日期（支持一键清空）'

  openModal(`
    <div class="edit-profile-modal" id="edit-profile-modal">
      <div class="row-between" style="margin-bottom:12px;">
        <h3 style="margin:0;">编辑个人资料</h3>
        <button type="button" class="btn btn-sm" id="ep-close">✕</button>
      </div>

      <div class="ep-media-strip">
        <div class="ep-cover-preview" id="ep-cover-preview" style="${avatarStyleFor(acc.account_id || p.display_name || 'O')}">
          ${p.cover_media_id ? `<img class="profile-cover-img" data-media-id="${escapeHtml(p.cover_media_id)}" alt="背景预览" />` : '<div class="profile-cover-pattern"></div>'}
          <div class="ep-cover-actions">
            <input type="file" id="ep-cover-input" accept="image/jpeg,image/png,image/webp" class="hidden" />
            <button type="button" class="btn btn-sm profile-cover-btn" id="ep-cover-btn">更换背景</button>
            <button type="button" class="btn btn-sm profile-cover-btn ${p.cover_media_id ? '' : 'hidden'}" id="ep-cover-clear">恢复默认</button>
          </div>
        </div>
        <div class="ep-avatar-row">
          <div class="avatar-preview-lg" id="ep-avatar-preview" style="${avatarStyleFor(acc.account_id || p.display_name)}">
            ${p.avatar_media_id ? `<img data-media-id="${escapeHtml(p.avatar_media_id)}" alt="头像预览" />` : escapeHtml(String(p.display_name || acc.username || 'O').slice(0, 1).toUpperCase())}
          </div>
          <div>
            <input type="file" id="ep-avatar-input" accept="image/jpeg,image/png,image/webp" class="hidden" />
            <button type="button" class="btn btn-sm" id="ep-avatar-btn">更换头像（裁剪）</button>
            <div style="font-size:11px;color:var(--text-muted);margin-top:4px;">支持 JPG/PNG/WebP；更换头像或背景后立即生效。</div>
          </div>
        </div>
      </div>

      <div class="ep-form-grid">
        <div class="form-group">
          <label for="prof-name">昵称（1–64 字）</label>
          <input id="prof-name" type="text" maxlength="64" value="${escapeHtml(p.display_name || '')}" placeholder="显示在对话与主页上的昵称" />
        </div>
        <div class="form-group">
          <label for="prof-gender">性别</label>
          <select id="prof-gender">
            <option value="unspecified" ${(!p.gender || p.gender === 'unspecified') ? 'selected' : ''}>保密</option>
            <option value="male" ${p.gender === 'male' ? 'selected' : ''}>男</option>
            <option value="female" ${p.gender === 'female' ? 'selected' : ''}>女</option>
            <option value="other" ${p.gender === 'other' ? 'selected' : ''}>其他</option>
          </select>
        </div>
        <div class="form-group">
          <label for="prof-birthday">出生日期</label>
          <div class="row-flex">
            <input id="prof-birthday" type="date" min="1900-01-01" max="${escapeHtml(todayIso)}" value="${escapeHtml(p.birthday || '')}" style="flex:1;" />
            <button type="button" class="btn btn-sm" id="ep-birthday-clear">清空</button>
          </div>
          <div id="ep-birthday-preview" style="font-size:11px;color:var(--text-muted);margin-top:4px;">${escapeHtml(initialBirthText)}</div>
        </div>
        <div class="form-group">
          <label for="prof-region">所在地</label>
          <input id="prof-region" type="text" maxlength="64" value="${escapeHtml(p.region || '')}" placeholder="例如：上海 · 浦东" />
        </div>
        <div class="form-group">
          <label for="prof-occupation">职业 / 头衔</label>
          <input id="prof-occupation" type="text" maxlength="64" value="${escapeHtml(p.occupation || '')}" placeholder="例如：产品设计师 / 研发工程师" />
        </div>
        <div class="form-group">
          <label for="prof-website">个人主页 / 外链</label>
          <input id="prof-website" type="url" maxlength="256" value="${escapeHtml(p.website || '')}" placeholder="https://example.com" />
        </div>
      </div>

      <div class="form-group">
        <label for="ep-tag-input">兴趣标签（最多 6 项）</label>
        <div class="profile-tags-row" id="ep-tags-list" style="margin-bottom:8px;"></div>
        <div class="row-flex">
          <input id="ep-tag-input" type="text" maxlength="20" placeholder="输入标签，例如：摄影、开源、咖啡" style="flex:1;" />
          <button type="button" class="btn btn-sm" id="ep-tag-add">+ 添加标签</button>
        </div>
      </div>

      <div class="form-group">
        <label for="prof-sig">个性签名（最多 120 字）</label>
        <input id="prof-sig" type="text" maxlength="120" value="${escapeHtml(p.signature || '')}" placeholder="一句话描述当前状态或心情" />
      </div>
      <div class="form-group">
        <label for="prof-bio">个人简介（最多 500 字）</label>
        <textarea id="prof-bio" rows="3" maxlength="500" placeholder="详细介绍你自己…">${escapeHtml(p.bio || '')}</textarea>
      </div>

      <div class="row-flex" style="justify-content:flex-end;margin-top:12px;">
        <button type="button" class="btn" id="ep-cancel">取消</button>
        <button type="button" class="btn btn-primary" id="btn-save-profile">保存个人资料</button>
      </div>
    </div>
  `, (root) => {
    hydrateImages()
    let editTags = [...initialTags]

    const renderTagChips = () => {
      const box = root.querySelector('#ep-tags-list')
      if (!box) return
      if (editTags.length === 0) {
        box.innerHTML = '<span style="font-size:12px;color:var(--text-muted);">暂未添加兴趣标签</span>'
        return
      }
      box.innerHTML = editTags.map((t, idx) => `
        <span class="profile-tag-chip ep-tag-editable">
          <span># ${escapeHtml(t)}</span>
          <button type="button" class="ep-tag-del" data-idx="${idx}" title="移除标签">×</button>
        </span>
      `).join('')
      box.querySelectorAll('.ep-tag-del').forEach((btn) => {
        btn.onclick = () => {
          const i = Number(btn.getAttribute('data-idx'))
          if (!Number.isNaN(i)) {
            editTags.splice(i, 1)
            renderTagChips()
          }
        }
      })
    }
    renderTagChips()

    const tagInput = root.querySelector('#ep-tag-input')
    const addTag = () => {
      const val = (tagInput?.value || '').trim()
      if (!val) return
      if (editTags.includes(val)) {
        showToast('该标签已存在', 'info')
        return
      }
      if (editTags.length >= 6) {
        showToast('兴趣标签最多添加 6 项', 'error')
        return
      }
      editTags.push(val)
      tagInput.value = ''
      renderTagChips()
    }
    root.querySelector('#ep-tag-add').onclick = addTag
    tagInput.onkeydown = (e) => {
      if (e.key === 'Enter') {
        e.preventDefault()
        addTag()
      }
    }

    const birthInput = root.querySelector('#prof-birthday')
    const birthPreview = root.querySelector('#ep-birthday-preview')
    const syncBirthPreview = () => {
      const val = birthInput.value.trim()
      const info = deriveAgeAndZodiac(val)
      birthPreview.textContent = info
        ? `${info.age}岁 · ${info.zodiac} (${info.monthDay})`
        : '未设置出生日期（支持一键清空）'
    }
    birthInput.onchange = syncBirthPreview
    root.querySelector('#ep-birthday-clear').onclick = () => {
      birthInput.value = ''
      syncBirthPreview()
    }

    const avatarInput = root.querySelector('#ep-avatar-input')
    root.querySelector('#ep-avatar-btn').onclick = () => avatarInput.click()
    avatarInput.onchange = async () => {
      const f = avatarInput.files?.[0]
      avatarInput.value = ''
      if (!f) return
      const updated = await uploadAndApplyProfileImage(f, { asCover: false })
      if (updated?.avatar_media_id) {
        const avBox = root.querySelector('#ep-avatar-preview')
        if (avBox) {
          avBox.innerHTML = `<img data-media-id="${escapeHtml(updated.avatar_media_id)}" alt="头像预览" />`
          hydrateImages()
        }
      }
    }

    const coverInput = root.querySelector('#ep-cover-input')
    const coverClearBtn = root.querySelector('#ep-cover-clear')
    const refreshCoverPreview = (coverMediaId) => {
      const box = root.querySelector('#ep-cover-preview')
      if (!box) return
      const existingImg = box.querySelector('.profile-cover-img, .profile-cover-pattern')
      if (existingImg) existingImg.remove()
      const el = document.createElement(coverMediaId ? 'img' : 'div')
      if (coverMediaId) {
        el.className = 'profile-cover-img'
        el.setAttribute('data-media-id', coverMediaId)
        el.alt = '背景预览'
      } else {
        el.className = 'profile-cover-pattern'
      }
      box.insertBefore(el, box.firstChild)
      if (coverClearBtn) coverClearBtn.classList.toggle('hidden', !coverMediaId)
      hydrateImages()
    }
    root.querySelector('#ep-cover-btn').onclick = () => coverInput.click()
    coverInput.onchange = async () => {
      const f = coverInput.files?.[0]
      coverInput.value = ''
      if (!f) return
      const updated = await uploadAndApplyProfileImage(f, { asCover: true })
      if (updated) refreshCoverPreview(updated.cover_media_id || '')
    }
    if (coverClearBtn) {
      coverClearBtn.onclick = async () => {
        try {
          const updated = await desktopApi.updateProfile(acc.access_token, {
            coverMediaId: null,
            expectedRowVersion: state.profile?.row_version ?? null,
          })
          state.profile = updated
          refreshCoverPreview('')
          showToast('已恢复默认背景封面', 'success')
          render()
        } catch (err) {
          handleError(err, '恢复默认背景失败')
        }
      }
    }

    root.querySelector('#ep-close').onclick = closeModal
    root.querySelector('#ep-cancel').onclick = closeModal
    root.querySelector('#btn-save-profile').onclick = async () => {
      const displayName = root.querySelector('#prof-name').value.trim()
      const gender = root.querySelector('#prof-gender').value || 'unspecified'
      const birthdayRaw = root.querySelector('#prof-birthday').value.trim()
      const regionRaw = root.querySelector('#prof-region').value.trim()
      const occupationRaw = root.querySelector('#prof-occupation').value.trim()
      const websiteRaw = root.querySelector('#prof-website').value.trim()
      const sigRaw = root.querySelector('#prof-sig').value.trim()
      const bioRaw = root.querySelector('#prof-bio').value.trim()
      if (!displayName) {
        showToast('请填写昵称', 'error')
        return
      }
      if (websiteRaw && !/^https?:\/\/\S+$/i.test(websiteRaw)) {
        showToast('外链须以 http:// 或 https:// 开头', 'error')
        return
      }
      const saveBtn = root.querySelector('#btn-save-profile')
      saveBtn.disabled = true
      try {
        const updated = await desktopApi.updateProfile(acc.access_token, {
          displayName,
          gender,
          birthday: birthdayRaw || null,
          region: regionRaw || null,
          occupation: occupationRaw || null,
          website: websiteRaw || null,
          tags: editTags,
          signature: sigRaw || null,
          bio: bioRaw || null,
          expectedRowVersion: state.profile?.row_version ?? null,
        })
        state.profile = updated
        if (updated?.display_name) {
          acc.display_name = updated.display_name
          saveAccounts()
        }
        closeModal()
        showToast('个人资料已保存', 'success')
        render()
      } catch (err) {
        handleError(err, '保存资料失败')
      } finally {
        saveBtn.disabled = false
      }
    }
  })
}

function openFriendDetailModal(peerId) {
  const acc = currentAccount()
  if (!acc || !peerId) return
  const rel = state.relations.find((r) => r.other_account_id === peerId)
  const localRemark = state.prefs?.contactRemarks?.[peerId] || ''
  const origName = rel?.other_display_name || rel?.remark || displayNameForAccount(peerId)
  const showName = localRemark || origName
  const peerNo = shortAccountId(peerId, rel?.other_account_no)
  const peerAvatarId = rel?.other_avatar_media_id || avatarMediaIdForAccount(peerId)
  openModal(`
    <div class="friend-detail-card friend-detail-home" id="friend-detail-modal">
      ${buildProfileHeroHtml({
        accountId: peerId,
        accountNo: peerNo,
        displayName: showName,
        origName,
        username: rel?.other_username || '',
        avatarMediaId: peerAvatarId,
        coverMediaId: rel?.other_cover_media_id || '',
        online: rel?.other_online ?? null,
        gender: rel?.other_gender ?? null,
        birthday: rel?.other_birthday ?? null,
        region: rel?.other_region ?? null,
        occupation: rel?.other_occupation ?? null,
        website: rel?.other_website ?? null,
        tags: rel?.other_tags ?? null,
        signature: rel?.other_signature ?? null,
        bio: rel?.other_bio ?? null,
        establishedAt: rel?.established_at ?? null,
        localRemark,
        isSelf: false,
        topRightHtml: '<button type="button" class="btn btn-sm profile-cover-btn" id="btn-fd-close">✕</button>',
      })}
      <div class="friend-detail-footer">
        <button class="btn btn-sm" id="btn-fd-copy-id">${ICONS.copy} 复制 ID (${escapeHtml(peerNo)})</button>
        <button class="btn btn-sm" id="btn-fd-remark">${ICONS.edit} 改备注</button>
        <button class="btn btn-sm" id="btn-fd-moments">查看朋友圈</button>
        <button class="btn btn-sm" id="btn-fd-report">举报</button>
        <button class="btn btn-danger btn-sm" id="btn-fd-block">屏蔽</button>
        <button class="btn btn-primary btn-sm" id="btn-fd-send-msg">${ICONS.chat} 发消息</button>
      </div>
    </div>
  `, (root) => {
    hydrateImages()
    root.querySelector('#btn-fd-close').onclick = closeModal
    root.querySelector('#btn-fd-copy-id').onclick = () => copyText(peerNo, '好友账号 ID')
    root.querySelector('#btn-fd-remark').onclick = () => {
      closeModal()
      openEditRemarkModal(peerId)
    }
    root.querySelector('#btn-fd-moments').onclick = () => {
      closeModal()
      openUserMomentsModal(peerId)
    }
    root.querySelector('#btn-fd-report').onclick = () => {
      closeModal()
      openReportModal({ resourceType: 'account', resourceId: peerId })
    }
    root.querySelector('#btn-fd-block').onclick = async () => {
      try {
        await desktopApi.blockAccount(acc.access_token, peerId)
        closeModal()
        showToast('已屏蔽该好友', 'success')
        await refreshNavData('contacts')
      } catch (err) {
        handleError(err, '屏蔽失败')
      }
    }
    root.querySelector('#btn-fd-send-msg').onclick = async () => {
      closeModal()
      await openDirectChatWithPeer(peerId)
    }
  })
}

function openStartDirectModal(presetAccountId = '') {
  const optionsHtml = state.relations.length > 0
    ? `<div class="form-group"><label>快速选择好友</label><select id="dm-pick"><option value="">-- 可选，或下方手填账号 ID --</option>${state.relations.map((r) => `<option value="${escapeHtml(r.other_account_id)}" ${r.other_account_id === presetAccountId ? 'selected' : ''}>${escapeHtml(r.other_display_name || r.other_account_id)}</option>`).join('')}</select></div>`
    : ''
  openModal(`
    <h3 style="margin:0 0 12px;">发起私聊</h3>
    ${optionsHtml}
    <div class="form-group">
      <label for="dm-peer">对方账号 ID</label>
      <input id="dm-peer" type="text" value="${escapeHtml(presetAccountId)}" placeholder="对方 UUID" />
    </div>
    <div class="form-group">
      <label for="dm-text">首条消息内容</label>
      <textarea id="dm-text" rows="3" placeholder="你好！"></textarea>
    </div>
    <div class="row-flex" style="justify-content:flex-end;">
      <button class="btn" id="dm-cancel">取消</button>
      <button class="btn btn-primary" id="dm-submit">发送消息</button>
    </div>
  `, (root) => {
    const pick = root.querySelector('#dm-pick')
    const peerInput = root.querySelector('#dm-peer')
    if (pick) {
      pick.onchange = () => {
        if (pick.value) peerInput.value = pick.value
      }
    }
    root.querySelector('#dm-cancel').onclick = closeModal
    root.querySelector('#dm-submit').onclick = async () => {
      const toId = peerInput.value.trim()
      const text = root.querySelector('#dm-text').value.trim()
      if (!toId || !text) {
        showToast('请填写对方账号 ID 与消息内容', 'error')
        return
      }
      const acc = currentAccount()
      try {
        const res = await desktopApi.sendDirectMessage(acc.access_token, { toAccountId: toId, content: text })
        closeModal()
        state.nav = 'chats'
        const convPage = await desktopApi.listConversations(acc.access_token)
        state.conversations = convPage?.items || []
        await selectConversation(res.conversation_id)
        showToast('私聊消息已发送', 'success')
      } catch (err) {
        handleError(err, '发送私聊失败')
      }
    }
  })
}

function openSearchModal() {
  const acc = currentAccount()
  if (!acc) return
  openModal(`
    <h3 style="margin:0 0 12px;">全局历史消息搜索</h3>
    <div class="row-flex" style="margin-bottom:12px;">
      <div style="flex:1;">
        <input id="global-q-input" type="text" placeholder="输入关键词搜索本人会话文字消息…" />
      </div>
      <button class="btn btn-primary btn-sm" id="btn-run-search">搜索</button>
    </div>
    <div id="search-results-box" style="max-height:52vh;overflow-y:auto;">
      <div style="color:var(--text-muted);font-size:13px;">输入关键词后点击搜索。</div>
    </div>
    <div class="row-flex" style="justify-content:flex-end;margin-top:10px;">
      <button class="btn btn-sm" id="btn-search-close">关闭</button>
    </div>
  `, (root) => {
    const qInput = root.querySelector('#global-q-input')
    const box = root.querySelector('#search-results-box')
    root.querySelector('#btn-search-close').onclick = closeModal
    const runSearch = async () => {
      const kw = qInput.value.trim()
      if (!kw) return showToast('请输入搜索关键词', 'error')
      box.innerHTML = `<div style="color:var(--text-muted);font-size:13px;">正在搜索…</div>`
      try {
        const page = await desktopApi.searchMessages(acc.access_token, { q: kw, limit: 30 })
        const items = page?.items || []
        if (items.length === 0) {
          box.innerHTML = `<div style="color:var(--text-muted);font-size:13px;">未找到包含「${escapeHtml(kw)}」的消息。</div>`
          return
        }
        box.innerHTML = items.map((m) => `
          <div class="search-hit-item" data-conv-id="${escapeHtml(m.conversation_id)}" data-msg-id="${escapeHtml(m.message_id)}">
            <div class="item-top" style="margin-bottom:4px;">
              <strong>${escapeHtml(displayNameForAccount(m.sender_account_id))}</strong>
              <span style="font-size:11px;color:var(--text-muted);">${formatTime(m.created_at)}</span>
            </div>
            <div style="font-size:13px;">${highlightKeyword(m.content, kw)}</div>
          </div>
        `).join('')
        box.querySelectorAll('.search-hit-item').forEach((row) => {
          row.onclick = async () => {
            const cid = row.getAttribute('data-conv-id')
            const mid = row.getAttribute('data-msg-id')
            closeModal()
            state.flashMessageId = mid
            state.nav = 'chats'
            await selectConversation(cid)
          }
        })
      } catch (err) {
        handleError(err, '搜索失败')
      }
    }
    root.querySelector('#btn-run-search').onclick = runSearch
    qInput.onkeydown = (e) => {
      if (e.key === 'Enter') runSearch()
    }
    setTimeout(() => qInput.focus(), 30)
  })
}

function openForwardModal(messageIds) {
  const acc = currentAccount()
  const ids = Array.isArray(messageIds) ? messageIds : [messageIds]
  if (!acc || ids.length === 0) return
  const targetOptions = [
    ...state.conversations.map((c) => ({
      kind: 'conv',
      id: c.conversation_id,
      label: `[会话] ${conversationTitle(c)}`,
    })),
    ...state.relations.map((r) => ({
      kind: 'peer',
      id: r.other_account_id,
      label: `[好友] ${r.remark || r.other_display_name || r.other_account_id.slice(0, 8)}`,
    })),
  ]
  if (targetOptions.length === 0) {
    return showToast('暂无可转发的好友或会话', 'info')
  }
  openModal(`
    <h3 style="margin:0 0 12px;">转发消息（${ids.length} 条）</h3>
    <div class="form-group">
      <label for="fwd-target-select">选择目标好友或群聊</label>
      <select id="fwd-target-select">
        ${targetOptions.map((t, idx) => `<option value="${idx}">${escapeHtml(t.label)}</option>`).join('')}
      </select>
    </div>
    <div class="row-flex" style="justify-content:flex-end;">
      <button class="btn" id="fwd-cancel">取消</button>
      <button class="btn btn-primary" id="fwd-submit">确认转发</button>
    </div>
  `, (root) => {
    root.querySelector('#fwd-cancel').onclick = closeModal
    root.querySelector('#fwd-submit').onclick = async () => {
      const idx = Number(root.querySelector('#fwd-target-select').value)
      const picked = targetOptions[idx]
      if (!picked) return
      try {
        let targetConvId = state.selectedConvId
        for (const mid of ids) {
          if (picked.kind === 'conv') {
            await desktopApi.forwardConversationMessage(acc.access_token, picked.id, mid)
            targetConvId = picked.id
          } else {
            const res = await desktopApi.forwardDirectMessage(acc.access_token, {
              toAccountId: picked.id,
              forwardFromMessageId: mid,
            })
            targetConvId = res.conversation_id
          }
        }
        closeModal()
        state.multiSelectMode = false
        state.selectedMsgIds = new Set()
        const convPage = await desktopApi.listConversations(acc.access_token)
        state.conversations = convPage?.items || []
        await selectConversation(targetConvId)
        showToast(`已转发 ${ids.length} 条消息`, 'success')
      } catch (err) {
        handleError(err, '转发失败')
      }
    }
  })
}

async function jumpToMomentCard(momentId) {
  const acc = currentAccount()
  if (!acc || !momentId) return
  if (!state.moments.some((m) => m.moment_id === momentId)) {
    const localHit = (state.myHomeMoments || []).find((m) => m.moment_id === momentId)
      || (await desktopApi.getMoment(acc.access_token, momentId).catch(() => null))
    if (localHit) {
      state.moments = mergeMomentsById(state.moments, [localHit])
    }
  }
  state.nav = 'moments'
  render()
  requestAnimationFrame(() => {
    const card = document.querySelector(`.moment-card[data-mom-card-id="${momentId}"]`)
    if (card) {
      card.scrollIntoView({ behavior: 'smooth', block: 'center' })
      card.classList.add('moment-card-flash')
      setTimeout(() => card.classList.remove('moment-card-flash'), 1800)
    }
  })
}

function openMomentInboxModal() {
  const acc = currentAccount()
  if (!acc) return
  const list = state.momentHistoryAlerts || []
  const unreadCount = (state.momentUnreadAlerts || []).length
  openModal(`
    <div class="moment-inbox-modal" id="moment-inbox-modal">
      <div class="row-between" style="margin-bottom:12px;">
        <h3 style="margin:0;">朋友圈互动消息${unreadCount > 0 ? `（${unreadCount} 条未读）` : ''}</h3>
        <div class="row-flex">
          ${unreadCount > 0 ? '<button type="button" class="btn btn-primary btn-sm" id="btn-inbox-mark-all">全部标为已读</button>' : ''}
          <button type="button" class="btn btn-sm" id="btn-inbox-close">✕</button>
        </div>
      </div>
      <div class="moment-inbox-list">
        ${list.length === 0 ? '<div style="color:var(--text-muted);font-size:13px;padding:18px 4px;text-align:center;">暂未收到好友点赞或评论。</div>' : list.slice(0, 60).map((item) => `
          <button type="button" class="moment-inbox-item ${item.unread ? 'unread' : ''}" data-mom-id="${escapeHtml(item.momentId)}">
            ${renderAvatarHtml({ seed: item.actorAccountId, label: item.actorName, size: 'sm' })}
            <div class="moment-inbox-body">
              <div class="row-between" style="gap:8px;">
                <span class="moment-inbox-title">
                  ${item.type === 'like' ? `❤️ <strong>${escapeHtml(item.actorName)}</strong> 赞了你的动态` : `💬 <strong>${escapeHtml(item.actorName)}</strong>：${escapeHtml(item.content)}`}
                </span>
                ${item.unread ? '<span class="moment-inbox-badge">新</span>' : ''}
              </div>
              <div class="moment-inbox-meta">
                <span>原动态：${escapeHtml(item.momentPreview || '')}</span>
                <span>${escapeHtml(formatTime(item.createdAt))}</span>
              </div>
            </div>
          </button>
        `).join('')}
      </div>
    </div>
  `, (root) => {
    hydrateImages()
    root.querySelector('#btn-inbox-close').onclick = closeModal
    const markAllBtn = root.querySelector('#btn-inbox-mark-all')
    if (markAllBtn) {
      markAllBtn.onclick = () => {
        markMomentsActivitySeen()
        closeModal()
        showToast('已全部标为已读', 'success')
        render()
      }
    }
    root.querySelectorAll('.moment-inbox-item').forEach((btn) => {
      btn.onclick = async () => {
        const mid = btn.getAttribute('data-mom-id')
        markMomentsActivitySeen()
        closeModal()
        await jumpToMomentCard(mid)
      }
    })
  })
}

async function openUserMomentsModal(accountId) {
  const acc = currentAccount()
  if (!acc || !accountId) return
  const titleName = displayNameForAccount(accountId)
  openModal(`
    <h3 style="margin:0 0 12px;">${escapeHtml(titleName)} 的动态空间</h3>
    <div id="user-mom-box" style="max-height:56vh;overflow-y:auto;">
      <div style="color:var(--text-muted);font-size:13px;">正在加载动态…</div>
    </div>
    <div class="row-flex" style="justify-content:flex-end;margin-top:12px;">
      <button class="btn btn-sm" id="btn-user-mom-close">关闭</button>
    </div>
  `, async (root) => {
    root.querySelector('#btn-user-mom-close').onclick = closeModal
    const box = root.querySelector('#user-mom-box')
    try {
      const page = await desktopApi.listAccountMoments(acc.access_token, accountId, { limit: 20 })
      const items = page?.data?.items || []
      if (items.length === 0) {
        box.innerHTML = `<div style="color:var(--text-muted);font-size:13px;">暂无可见动态。</div>`
        return
      }
      box.innerHTML = items.map((m) => `
        <div class="card" style="margin-bottom:10px;background:var(--bg-panel);">
          <div style="font-size:11px;color:var(--text-muted);margin-bottom:4px;">${formatTime(m.created_at)}</div>
          <div style="white-space:pre-wrap;line-height:1.5;">${linkifyEscapedText(escapeHtml(m.content))}</div>
        </div>
      `).join('')
    } catch (err) {
      box.innerHTML = `<div style="color:var(--danger);font-size:13px;">加载失败：${escapeHtml(err?.message || '无权限')}</div>`
    }
  })
}

function openReportModal({ resourceType, resourceId, conversationId = null }) {
  const acc = currentAccount()
  if (!acc || !resourceId) return
  openModal(`
    <h3 style="margin:0 0 12px;">提交违规举报</h3>
    <div class="form-group">
      <label for="rpt-reason">举报原因</label>
      <select id="rpt-reason">
        <option value="spam">垃圾营销 / 刷屏 (spam)</option>
        <option value="harassment">骚扰辱骂 (harassment)</option>
        <option value="illegal">违法违规 (illegal)</option>
        <option value="impersonation">冒充他人 (impersonation)</option>
        <option value="other">其他原因 (other)</option>
      </select>
    </div>
    <div class="form-group">
      <label for="rpt-detail">补充说明（可选）</label>
      <textarea id="rpt-detail" rows="3" placeholder="简述具体情况…"></textarea>
    </div>
    <div class="row-flex" style="justify-content:flex-end;">
      <button class="btn" id="rpt-cancel">取消</button>
      <button class="btn btn-danger" id="rpt-submit">提交举报</button>
    </div>
  `, (root) => {
    root.querySelector('#rpt-cancel').onclick = closeModal
    root.querySelector('#rpt-submit').onclick = async () => {
      const reasonCode = root.querySelector('#rpt-reason').value
      const reasonDetail = root.querySelector('#rpt-detail').value.trim()
      try {
        await desktopApi.submitReport(acc.access_token, {
          resourceType,
          resourceId,
          reasonCode,
          reasonDetail,
          conversationId,
        })
        closeModal()
        showToast('举报已提交，可在「设置」中查看或撤回', 'success')
      } catch (err) {
        handleError(err, '提交举报失败')
      }
    }
  })
}

async function sendChatImageFile(file) {
  const acc = currentAccount()
  if (!acc || !file || (!state.selectedConvId && !state.pendingDirectPeerId)) return
  try {
    showToast('正在上传图片…', 'info')
    const uploaded = await desktopApi.uploadImage(acc.access_token, file)
    await dispatchChatPayload({ mediaId: uploaded.media_id })
    showToast('图片发送成功', 'success')
  } catch (err) {
    handleError(err, '发送图片失败')
  }
}

function confirmAndSendImage(file) {
  if (!file || (!state.selectedConvId && !state.pendingDirectPeerId)) return
  const previewUrl = URL.createObjectURL(file)
  openModal(`
    <h3 style="margin:0 0 12px;">确认发送图片</h3>
    <img class="img-confirm-preview" src="${escapeHtml(previewUrl)}" alt="待发送图片" />
    <div style="font-size:12px;color:var(--text-muted);text-align:center;margin-bottom:14px;">
      ${escapeHtml(file.name || '剪贴板图片')} · ${escapeHtml(formatFileSize(file.size))}
    </div>
    <div class="row-flex" style="justify-content:flex-end;">
      <button class="btn" id="btn-cancel-img-send">取消</button>
      <button class="btn btn-primary" id="btn-confirm-img-send">确认发送</button>
    </div>
  `, (root) => {
    const cleanupAndClose = () => {
      URL.revokeObjectURL(previewUrl)
      closeModal()
    }
    root.querySelector('#btn-cancel-img-send').onclick = cleanupAndClose
    root.querySelector('#btn-confirm-img-send').onclick = async () => {
      cleanupAndClose()
      await sendChatImageFile(file)
    }
  })
}

async function sendVoiceBytes(wavBytes, durationMs) {
  const acc = currentAccount()
  if (!acc || (!state.selectedConvId && !state.pendingDirectPeerId)) return
  try {
    showToast('正在上传语音…', 'info')
    const uploaded = await desktopApi.uploadVoice(acc.access_token, wavBytes, durationMs)
    await dispatchChatPayload({ mediaId: uploaded.media_id })
    showToast('语音发送成功', 'success')
  } catch (err) {
    handleError(err, '发送语音失败')
  }
}

function openChatHistoryModal(conv) {
  const acc = currentAccount()
  if (!acc || !conv) return
  let tab = 'all'
  let kw = ''
  const renderBody = (root) => {
    const k = kw.trim().toLowerCase()
    const filtered = state.messages.filter((m) => {
      if (m.status === 'recalled') return false
      if (tab === 'image' && m.media?.media_type !== 'image') return false
      if (tab === 'voice' && m.media?.media_type !== 'voice') return false
      if (tab === 'link' && !/https?:\/\//i.test(m.content || '')) return false
      if (k) {
        const sender = displayNameForAccount(m.sender_account_id).toLowerCase()
        const content = String(m.content || '').toLowerCase()
        return sender.includes(k) || content.includes(k)
      }
      return true
    })
    root.querySelectorAll('.hist-tab-btn').forEach((b) => {
      b.classList.toggle('btn-primary', b.getAttribute('data-hist-tab') === tab)
    })
    const container = root.querySelector('#history-modal-body')
    if (!container) return
    if (filtered.length === 0) {
      container.innerHTML = `<div style="padding:24px;text-align:center;color:var(--text-muted);">当前已加载范围暂无匹配的${tab === 'image' ? '图片' : tab === 'voice' ? '语音' : tab === 'link' ? '链接' : '消息'}记录。</div>`
      return
    }
    if (tab === 'image') {
      container.innerHTML = `
        <div class="history-gallery-grid">
          ${filtered.map((m) => `
            <div class="history-gallery-item">
              <img class="hist-gallery-img" data-media-id="${escapeHtml(m.media.media_id)}" alt="聊天图片" />
              <div class="history-gallery-meta">
                <span>${formatTime(m.created_at)}</span>
                <button type="button" class="link-btn btn-hist-jump" data-msg-id="${escapeHtml(m.message_id)}">定位</button>
              </div>
            </div>
          `).join('')}
        </div>
      `
    } else {
      container.innerHTML = `
        <div class="history-list">
          ${filtered.slice().reverse().map((m) => `
            <div class="row-between" style="padding:8px 10px;background:var(--bg-panel);border:1px solid var(--border);border-radius:9px;">
              <div style="min-width:0;flex:1;">
                <div style="font-size:12px;color:var(--text-muted);">${escapeHtml(displayNameForAccount(m.sender_account_id))} · ${formatTime(m.created_at)}</div>
                <div style="margin-top:3px;word-break:break-word;">${m.content ? linkifyEscapedText(escapeHtml(m.content)) : escapeHtml(messageBrief(m))}</div>
              </div>
              <button type="button" class="btn btn-sm btn-hist-jump" data-msg-id="${escapeHtml(m.message_id)}">定位</button>
            </div>
          `).join('')}
        </div>
      `
    }
    hydrateImages()
    container.querySelectorAll('.hist-gallery-img').forEach((img) => {
      img.onclick = async () => {
        const url = img.src || (await ensureMediaUrl(img.getAttribute('data-media-id')).catch(() => null))
        if (url) openImageLightbox(url, '图片画廊预览')
      }
    })
    container.querySelectorAll('.btn-hist-jump').forEach((btn) => {
      btn.onclick = () => {
        state.flashMessageId = btn.getAttribute('data-msg-id')
        closeModal()
        render()
      }
    })
  }

  openModal(`
    <div class="row-between" style="padding:0 0 10px;">
      <h3 style="margin:0;">分类聊天记录：${escapeHtml(conversationTitle(conv))}</h3>
      ${state.msgHasMore ? `<button type="button" class="btn btn-sm" id="btn-hist-load-older">拉取更早记录</button>` : ''}
    </div>
    <div class="history-tabs">
      <button type="button" class="btn btn-sm hist-tab-btn btn-primary" data-hist-tab="all">全部消息</button>
      <button type="button" class="btn btn-sm hist-tab-btn" data-hist-tab="image">图片画廊</button>
      <button type="button" class="btn btn-sm hist-tab-btn" data-hist-tab="voice">语音</button>
      <button type="button" class="btn btn-sm hist-tab-btn" data-hist-tab="link">链接</button>
    </div>
    <div class="form-group" style="margin-bottom:10px;">
      <input id="history-kw-input" type="text" placeholder="按发言人或内容关键词筛选当前记录…" />
    </div>
    <div id="history-modal-body"></div>
    <div class="row-flex" style="justify-content:flex-end;margin-top:12px;">
      <button type="button" class="btn" id="btn-hist-close">关闭</button>
    </div>
  `, (root) => {
    renderBody(root)
    root.querySelectorAll('.hist-tab-btn').forEach((btn) => {
      btn.onclick = () => {
        tab = btn.getAttribute('data-hist-tab') || 'all'
        renderBody(root)
      }
    })
    root.querySelector('#history-kw-input').oninput = (e) => {
      kw = e.target.value
      renderBody(root)
    }
    const olderBtn = root.querySelector('#btn-hist-load-older')
    if (olderBtn) {
      olderBtn.onclick = async () => {
        olderBtn.disabled = true
        await loadOlderMessages()
        if (!state.msgHasMore) olderBtn.remove()
        else olderBtn.disabled = false
        renderBody(root)
      }
    }
    root.querySelector('#btn-hist-close').onclick = closeModal
  })
}

function openMergeForwardModal(messagesList) {
  const acc = currentAccount()
  if (!acc || !Array.isArray(messagesList) || messagesList.length === 0) return
  const sorted = [...messagesList].sort((a, b) => (a.server_seq ?? 0) - (b.server_seq ?? 0))
  const lines = sorted.map((m) => `- ${displayNameForAccount(m.sender_account_id)} (${formatTime(m.created_at)}): ${messageBrief(m)}`)
  const mergedText = (`【合并聊天记录（${sorted.length} 条）】\n` + lines.join('\n')).slice(0, 1800)
  const targetOptions = [
    ...state.conversations.map((c) => ({ kind: 'conv', id: c.conversation_id, label: `[会话] ${conversationTitle(c)}` })),
    ...state.relations.map((r) => ({ kind: 'peer', id: r.other_account_id, label: `[好友] ${displayNameForAccount(r.other_account_id)}` })),
  ]
  if (targetOptions.length === 0) return showToast('暂无可转发的好友或会话', 'info')
  openModal(`
    <h3 style="margin:0 0 12px;">合并摘要转发（${sorted.length} 条）</h3>
    <div class="form-group">
      <label for="mfwd-target-select">选择目标好友或群聊</label>
      <select id="mfwd-target-select">
        ${targetOptions.map((t, idx) => `<option value="${idx}">${escapeHtml(t.label)}</option>`).join('')}
      </select>
    </div>
    <div class="form-group">
      <label>合并摘要预览（可微调）</label>
      <textarea id="mfwd-preview" rows="5">${escapeHtml(mergedText)}</textarea>
    </div>
    <div class="row-flex" style="justify-content:flex-end;">
      <button class="btn" id="mfwd-cancel">取消</button>
      <button class="btn btn-primary" id="mfwd-submit">发送合并记录</button>
    </div>
  `, (root) => {
    root.querySelector('#mfwd-cancel').onclick = closeModal
    root.querySelector('#mfwd-submit').onclick = async () => {
      const idx = Number(root.querySelector('#mfwd-target-select').value)
      const picked = targetOptions[idx]
      const content = root.querySelector('#mfwd-preview').value.trim()
      if (!picked || !content) return
      try {
        let targetConvId = state.selectedConvId
        if (picked.kind === 'conv') {
          await desktopApi.sendConversationMessage(acc.access_token, picked.id, { content })
          targetConvId = picked.id
        } else {
          const res = await desktopApi.sendDirectMessage(acc.access_token, { toAccountId: picked.id, content })
          targetConvId = res.conversation_id
        }
        closeModal()
        state.multiSelectMode = false
        state.selectedMsgIds = new Set()
        const convPage = await desktopApi.listConversations(acc.access_token)
        state.conversations = convPage?.items || []
        await selectConversation(targetConvId)
        showToast('已发送合并聊天摘要', 'success')
      } catch (err) {
        handleError(err, '合并转发失败')
      }
    }
  })
}

function openEditRemarkModal(peerId) {
  const rel = state.relations.find((r) => r.other_account_id === peerId)
  const origName = rel?.remark || rel?.other_display_name || peerId.slice(0, 8)
  const curRemark = state.prefs?.contactRemarks?.[peerId] || ''
  openModal(`
    <h3 style="margin:0 0 12px;">设置好友本地备注</h3>
    <div style="font-size:12px;color:var(--text-muted);margin-bottom:10px;">对方原始昵称：<strong>${escapeHtml(origName)}</strong></div>
    <div class="form-group">
      <label for="remark-input">备注名称（留空恢复默认昵称）</label>
      <input id="remark-input" type="text" value="${escapeHtml(curRemark)}" placeholder="例如：项目搭档 / 老友" />
    </div>
    <div class="row-flex" style="justify-content:flex-end;">
      <button class="btn" id="remark-cancel">取消</button>
      <button class="btn btn-primary" id="remark-save">保存备注</button>
    </div>
  `, (root) => {
    const inp = root.querySelector('#remark-input')
    root.querySelector('#remark-cancel').onclick = closeModal
    root.querySelector('#remark-save').onclick = () => {
      const val = inp.value.trim()
      if (!state.prefs.contactRemarks) state.prefs.contactRemarks = {}
      if (val) state.prefs.contactRemarks[peerId] = val
      else delete state.prefs.contactRemarks[peerId]
      persistPrefs()
      closeModal()
      showToast(val ? `已设置备注「${val}」` : '已恢复默认昵称', 'success')
      render()
    }
    setTimeout(() => inp.focus(), 30)
  })
}

async function openMomentDetailModal(momentId) {
  const acc = currentAccount()
  if (!acc || !momentId) return
  openModal(`
    <h3 style="margin:0 0 12px;">动态详情</h3>
    <div id="mom-detail-box"><div style="color:var(--text-muted);">正在加载动态详情…</div></div>
    <div class="row-flex" style="justify-content:flex-end;margin-top:12px;">
      <button class="btn" id="btn-mom-detail-close">关闭</button>
    </div>
  `, async (root) => {
    root.querySelector('#btn-mom-detail-close').onclick = closeModal
    const box = root.querySelector('#mom-detail-box')
    try {
      const m = await desktopApi.getMoment(acc.access_token, momentId)
      const likes = Array.isArray(m.likes) ? m.likes : []
      const likerNames = likes.map((l) => resolveMomentActorName(l.account_id, l.display_name || ''))
      const comments = Array.isArray(m.comments) ? m.comments : []
      const authorLabel = resolveMomentActorName(m.author_account_id, m.author_display_name || '')
      box.innerHTML = `
        <div class="row-flex" style="margin-bottom:10px;">
          ${renderAvatarHtml({ seed: m.author_account_id, label: authorLabel, size: 'sm' })}
          <div>
            <div><strong>${escapeHtml(authorLabel)}</strong></div>
            <div style="font-size:11px;color:var(--text-muted);">${formatTime(m.created_at)} · ID: <code class="mono">${escapeHtml(m.moment_id)}</code></div>
          </div>
        </div>
        <div style="white-space:pre-wrap;line-height:1.6;">${linkifyEscapedText(escapeHtml(m.content || ''))}</div>
        ${Array.isArray(m.media) && m.media.length > 0 ? `
          <div class="moment-media-grid">
            ${m.media.map((mm) => `<img class="mom-detail-img" data-media-id="${escapeHtml(mm.media_id)}" alt="动态图片" />`).join('')}
          </div>
        ` : ''}
        ${likerNames.length > 0 ? `
          <div class="moment-likes-bar" style="margin-top:10px;">
            <span class="moment-likes-heart">❤️</span>
            <span>${likerNames.map((nm) => `<strong>${escapeHtml(nm)}</strong>`).join('、')}</span>
            <span style="color:var(--text-muted);font-size:12px;">（共 ${likerNames.length} 人点赞）</span>
          </div>
        ` : ''}
        <div style="margin-top:12px;font-size:12px;color:var(--text-secondary);">互动评论（${comments.length}）</div>
        ${comments.length === 0 ? `<div style="font-size:12px;color:var(--text-muted);margin-top:4px;">暂无评论</div>` : `
          <div class="comment-list">${comments.map((c) => `<div><strong>${escapeHtml(resolveMomentActorName(c.author_account_id, c.author_display_name || ''))}</strong>：${escapeHtml(c.content)}</div>`).join('')}</div>
        `}
      `
      hydrateImages()
      box.querySelectorAll('.mom-detail-img').forEach((img) => {
        img.onclick = async () => {
          const url = img.src || (await ensureMediaUrl(img.getAttribute('data-media-id')).catch(() => null))
          if (url) openImageLightbox(url, '动态大图')
        }
      })
    } catch (err) {
      box.innerHTML = `<div style="color:var(--danger);">读取详情失败：${escapeHtml(err?.message || '未知错误')}</div>`
    }
  })
}

function openShortcutsModal() {
  openModal(`
    <h3 style="margin:0 0 8px;">键盘快捷键一览</h3>
    <div style="font-size:12px;color:var(--text-muted);">支持纯键盘高效操作：</div>
    <div class="shortcut-grid">
      <span class="kbd-chip">Ctrl / Cmd + K</span><span>打开全局历史消息搜索</span>
      <span class="kbd-chip">Ctrl / Cmd + L</span><span>一键安全锁屏（支持 PIN 保护）</span>
      <span class="kbd-chip">Ctrl / Cmd + /</span><span>弹出本快捷键速查弹窗</span>
      <span class="kbd-chip">Enter / Ctrl+Enter</span><span>发送消息（可在设置或工具栏切换）</span>
      <span class="kbd-chip">Shift + Enter</span><span>在消息输入区换行</span>
      <span class="kbd-chip">空输入框按 ↑</span><span>快速回填 / 引用上一条自己发送的消息</span>
      <span class="kbd-chip">Esc</span><span>依次关闭灯箱、弹窗、表情、常用语与抽屉</span>
    </div>
    <div class="row-flex" style="justify-content:flex-end;margin-top:14px;">
      <button type="button" class="btn btn-primary" id="btn-sc-close">知道了</button>
    </div>
  `, (root) => {
    root.querySelector('#btn-sc-close').onclick = closeModal
  })
}

function toggleConvPref(listKey, convId) {
  const arr = [...(state.prefs[listKey] || [])]
  const idx = arr.indexOf(convId)
  if (idx >= 0) arr.splice(idx, 1)
  else arr.unshift(convId)
  state.prefs[listKey] = arr
  persistPrefs()
  render()
}

function bindWorkspaceEvents() {
  const acc = currentAccount()
  if (!acc) return

  if (state.nav === 'chats') {
    const mobileChatBack = document.getElementById('btn-mobile-chat-back')
    if (mobileChatBack) {
      mobileChatBack.onclick = () => {
        state.mobileChatOpen = false
        state.showChatDrawer = false
        renderMainWorkspace()
      }
    }
    const mobileSwitchSrv = document.getElementById('btn-mobile-switch-server')
    if (mobileSwitchSrv) mobileSwitchSrv.onclick = () => openServerSwitcherModal()
    const newDm = document.getElementById('btn-new-dm')
    if (newDm) newDm.onclick = () => openStartDirectModal()
    const welcomeDm = document.getElementById('btn-welcome-dm')
    if (welcomeDm) welcomeDm.onclick = () => openStartDirectModal()
    const quickPlus = document.getElementById('btn-quick-plus')
    if (quickPlus) {
      quickPlus.onclick = (e) => {
        e.stopPropagation()
        const rect = quickPlus.getBoundingClientRect()
        showContextMenu(rect.left, rect.bottom + 6, [
          { label: '发起私聊', onClick: () => openStartDirectModal() },
          {
            label: '创建群聊',
            onClick: () => {
              state.nav = 'groups'
              refreshNavData('groups')
            },
          },
          {
            label: '添加好友 / 审核申请',
            onClick: () => {
              state.nav = 'contacts'
              refreshNavData('contacts')
            },
          },
          { divider: true },
          { label: '全局搜索历史消息 (Ctrl+K)', onClick: openSearchModal },
        ])
      }
    }
    const gSearch = document.getElementById('btn-global-search')
    if (gSearch) gSearch.onclick = openSearchModal

    const resizeHandle = document.getElementById('list-resize-handle')
    const listPaneEl = document.getElementById('chat-list-pane')
    if (resizeHandle && listPaneEl) {
      resizeHandle.onmousedown = (e) => {
        e.preventDefault()
        const startX = e.clientX
        const startW = listPaneEl.getBoundingClientRect().width
        resizeHandle.classList.add('dragging')
        const onMove = (ev) => {
          const nextW = Math.max(236, Math.min(420, Math.round(startW + ev.clientX - startX)))
          listPaneEl.style.width = `${nextW}px`
        }
        const onUp = (ev) => {
          document.removeEventListener('mousemove', onMove)
          document.removeEventListener('mouseup', onUp)
          resizeHandle.classList.remove('dragging')
          const finalW = Math.max(236, Math.min(420, Math.round(startW + ev.clientX - startX)))
          state.prefs.listWidth = finalW
          persistPrefs()
        }
        document.addEventListener('mousemove', onMove)
        document.addEventListener('mouseup', onUp)
      }
    }

    const convSearchInput = document.getElementById('conv-search-input')
    if (convSearchInput) {
      convSearchInput.oninput = () => {
        state.convFilter = convSearchInput.value
        renderPreservingFocus()
      }
    }

    document.querySelectorAll('.conv-item').forEach((el) => {
      const cid = el.getAttribute('data-conv-id')
      el.onclick = () => selectConversation(cid)
      el.oncontextmenu = (e) => {
        e.preventDefault()
        const isPinned = (state.prefs.pinnedConvs || []).includes(cid)
        const isMuted = (state.prefs.mutedConvs || []).includes(cid)
        showContextMenu(e.clientX, e.clientY, [
          { label: isPinned ? '取消置顶' : '📌 置顶会话', onClick: () => toggleConvPref('pinnedConvs', cid) },
          { label: isMuted ? '取消免打扰' : '🔕 消息免打扰', onClick: () => toggleConvPref('mutedConvs', cid) },
          { divider: true },
          { label: '复制会话 ID', onClick: () => copyText(cid, '会话 ID') },
        ])
      }
    })

    const multiBtn = document.getElementById('btn-toggle-multiselect')
    if (multiBtn) {
      multiBtn.onclick = () => {
        state.multiSelectMode = !state.multiSelectMode
        state.selectedMsgIds = new Set()
        render()
      }
    }
    const drawerBtn = document.getElementById('btn-toggle-drawer')
    if (drawerBtn) {
      drawerBtn.onclick = () => {
        state.showChatDrawer = !state.showChatDrawer
        if (state.showChatDrawer) {
          const conv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
          if (conv?.type === 'group') {
            desktopApi.getGroup(acc.access_token, conv.conversation_id)
              .then((gDetail) => {
                if (gDetail) {
                  const idx = state.groups.findIndex((x) => x.conversation_id === gDetail.conversation_id)
                  if (idx >= 0) state.groups[idx] = { ...state.groups[idx], ...gDetail }
                  else state.groups.push(gDetail)
                  renderPreservingFocus()
                }
              })
              .catch(() => {})
          }
        }
        render()
      }
    }
    const historyBtn = document.getElementById('btn-chat-history')
    if (historyBtn) {
      historyBtn.onclick = () => {
        const conv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
        if (conv) openChatHistoryModal(conv)
      }
    }
    const drawerHistory = document.getElementById('btn-drawer-history')
    if (drawerHistory) {
      drawerHistory.onclick = () => {
        const conv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
        if (conv) openChatHistoryModal(conv)
      }
    }
    const drawerExport = document.getElementById('btn-drawer-export')
    if (drawerExport) {
      drawerExport.onclick = () => {
        const conv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
        if (!conv) return
        const title = conversationTitle(conv)
        const lines = [
          `# 星语 openchat 聊天记录导出：${title}`,
          `- 会话 ID：\`${conv.conversation_id}\``,
          `- 导出时间：${new Date().toLocaleString()}`,
          `- 消息条数：${state.messages.length}`,
          '',
          ...state.messages.map((m) => `### ${displayNameForAccount(m.sender_account_id)} (${formatTime(m.created_at)})\n${m.status === 'recalled' ? '_[消息已撤回]_' : (m.content || messageBrief(m))}\n`),
        ]
        downloadTextFile(`openchat-${conv.conversation_id.slice(0, 8)}.md`, lines.join('\n'))
        showToast('聊天记录已导出为 Markdown 文件', 'success')
      }
    }
    const drawerCopyGrpInvite = document.getElementById('btn-drawer-copy-grp-invite')
    if (drawerCopyGrpInvite) {
      drawerCopyGrpInvite.onclick = () => {
        const conv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
        if (!conv) return
        copyText(`邀请你加入星语群聊「${conversationTitle(conv)}」，群会话 ID：${conv.conversation_id}`, '群邀请信息')
      }
    }
    const drawerClose = document.getElementById('btn-drawer-close')
    if (drawerClose) {
      drawerClose.onclick = () => {
        state.showChatDrawer = false
        render()
      }
    }
    const drawerPin = document.getElementById('btn-drawer-pin')
    if (drawerPin) drawerPin.onclick = () => toggleConvPref('pinnedConvs', state.selectedConvId)
    const drawerMute = document.getElementById('btn-drawer-mute')
    if (drawerMute) drawerMute.onclick = () => toggleConvPref('mutedConvs', state.selectedConvId)
    const drawerFriendDetail = document.getElementById('btn-drawer-friend-detail')
    if (drawerFriendDetail) {
      drawerFriendDetail.onclick = () => openFriendDetailModal(drawerFriendDetail.getAttribute('data-acc-id'))
    }
    const drawerUserMoments = document.getElementById('btn-drawer-user-moments')
    if (drawerUserMoments) {
      drawerUserMoments.onclick = () => openUserMomentsModal(drawerUserMoments.getAttribute('data-acc-id'))
    }
    const drawerCopyPeer = document.getElementById('btn-drawer-copy-peer')
    if (drawerCopyPeer) {
      drawerCopyPeer.onclick = () => copyText(shortAccountId(drawerCopyPeer.getAttribute('data-acc-id')), '对方账号 ID')
    }
    const pendingFriendDetail = document.getElementById('btn-pending-friend-detail')
    if (pendingFriendDetail) {
      pendingFriendDetail.onclick = () => openFriendDetailModal(pendingFriendDetail.getAttribute('data-peer-id'))
    }
    const pendingUserMoments = document.getElementById('btn-pending-user-moments')
    if (pendingUserMoments) {
      pendingUserMoments.onclick = () => openUserMomentsModal(pendingUserMoments.getAttribute('data-peer-id'))
    }
    const drawerGrpMgr = document.getElementById('btn-drawer-open-grp-mgr')
    if (drawerGrpMgr) {
      drawerGrpMgr.onclick = () => {
        state.selectedGroupId = state.selectedConvId
        state.nav = 'groups'
        refreshNavData('groups')
      }
    }

    const pinBtn = document.getElementById('btn-conv-pin')
    if (pinBtn) pinBtn.onclick = () => toggleConvPref('pinnedConvs', state.selectedConvId)
    const muteBtn = document.getElementById('btn-conv-mute')
    if (muteBtn) muteBtn.onclick = () => toggleConvPref('mutedConvs', state.selectedConvId)
    const grpMgrBtn = document.getElementById('btn-chat-group-manage')
    if (grpMgrBtn) {
      grpMgrBtn.onclick = () => {
        state.selectedGroupId = state.selectedConvId
        state.nav = 'groups'
        refreshNavData('groups')
      }
    }
    const refreshBtn = document.getElementById('btn-refresh-chat')
    if (refreshBtn) refreshBtn.onclick = () => refreshNavData('chats')

    const loadMoreBtn = document.getElementById('btn-load-more-msgs')
    if (loadMoreBtn) loadMoreBtn.onclick = loadOlderMessages

    const scrollBox = document.getElementById('chat-scroll')
    const scrollBottomBtn = document.getElementById('btn-scroll-bottom')
    if (scrollBox && scrollBottomBtn) {
      scrollBox.onscroll = () => {
        const dist = scrollBox.scrollHeight - scrollBox.scrollTop - scrollBox.clientHeight
        const shouldShow = dist > 160
        state.showScrollBottom = shouldShow
        scrollBottomBtn.classList.toggle('hidden', !shouldShow)
      }
      scrollBottomBtn.onclick = () => {
        scrollBox.scrollTo({ top: scrollBox.scrollHeight, behavior: 'smooth' })
        state.showScrollBottom = false
        scrollBottomBtn.classList.add('hidden')
      }
    }

    if (state.multiSelectMode) {
      document.querySelectorAll('.msg-select-chk').forEach((chk) => {
        chk.onchange = () => {
          const mid = chk.getAttribute('data-msg-id')
          if (chk.checked) state.selectedMsgIds.add(mid)
          else state.selectedMsgIds.delete(mid)
          const countEl = document.querySelector('.multi-select-bar strong')
          if (countEl) countEl.textContent = String(state.selectedMsgIds.size)
        }
      })
      const mfwd = document.getElementById('btn-multi-forward')
      if (mfwd) {
        mfwd.onclick = () => {
          const list = Array.from(state.selectedMsgIds)
          if (list.length === 0) return showToast('请先勾选至少一条消息', 'info')
          openForwardModal(list)
        }
      }
      const mMergeFwd = document.getElementById('btn-multi-merge-forward')
      if (mMergeFwd) {
        mMergeFwd.onclick = () => {
          const idsSet = state.selectedMsgIds
          const picked = state.messages.filter((m) => idsSet.has(m.message_id) && m.status !== 'recalled')
          if (picked.length === 0) return showToast('请先勾选至少一条未撤回消息', 'info')
          openMergeForwardModal(picked)
        }
      }
      const mdel = document.getElementById('btn-multi-delete')
      if (mdel) {
        mdel.onclick = async () => {
          const list = Array.from(state.selectedMsgIds)
          if (list.length === 0) return showToast('请先勾选至少一条消息', 'info')
          try {
            for (const mid of list) {
              await desktopApi.deleteMessageForSelf(acc.access_token, mid)
            }
            state.multiSelectMode = false
            state.selectedMsgIds = new Set()
            await selectConversation(state.selectedConvId)
            showToast(`已从我的视图删除 ${list.length} 条消息`, 'success')
          } catch (err) {
            handleError(err, '批量删除失败')
          }
        }
      }
      const mexit = document.getElementById('btn-multi-exit')
      if (mexit) {
        mexit.onclick = () => {
          state.multiSelectMode = false
          state.selectedMsgIds = new Set()
          render()
        }
      }
    }

    const cancelQuote = document.getElementById('btn-cancel-quote')
    if (cancelQuote) {
      cancelQuote.onclick = () => {
        state.quotingMessage = null
        render()
      }
    }

    const sendBtn = document.getElementById('btn-send-msg')
    const inputEl = document.getElementById('chat-input')
    const activeDraftKey = state.selectedConvId || (state.pendingDirectPeerId ? `peer:${state.pendingDirectPeerId}` : '')
    const doSendText = async () => {
      if (!inputEl) return
      const text = inputEl.value.trim()
      if (!text || (!state.selectedConvId && !state.pendingDirectPeerId)) return
      sendBtn.disabled = true
      try {
        const quotedId = state.selectedConvId ? (state.quotingMessage?.message_id || null) : null
        inputEl.value = ''
        if (state.prefs.chatDrafts && activeDraftKey) {
          delete state.prefs.chatDrafts[activeDraftKey]
          persistPrefs()
        }
        state.quotingMessage = null
        state.showEmojiPicker = false
        state.mentionQuery = null
        await dispatchChatPayload({ content: text, quotedMessageId: quotedId })
      } catch (err) {
        handleError(err, '发送失败')
      } finally {
        sendBtn.disabled = false
      }
    }
    if (sendBtn) sendBtn.onclick = doSendText

    if (inputEl) {
      inputEl.oninput = () => {
        const val = inputEl.value
        if (!state.prefs.chatDrafts) state.prefs.chatDrafts = {}
        if (activeDraftKey) {
          if (val) state.prefs.chatDrafts[activeDraftKey] = val
          else delete state.prefs.chatDrafts[activeDraftKey]
          persistPrefs()
        }

        const conv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
        if (conv && conv.type === 'group') {
          const beforeCursor = val.slice(0, inputEl.selectionStart || val.length)
          const match = beforeCursor.match(/@([^\s@]{0,20})$/)
          const nextMention = match ? match[1] : null
          if ((nextMention === null) !== (state.mentionQuery === null) || nextMention !== state.mentionQuery) {
            state.mentionQuery = nextMention
            renderPreservingFocus()
          }
        }
      }
      inputEl.onkeydown = (e) => {
        if (e.key === 'ArrowUp' && !inputEl.value.trim()) {
          const lastMine = [...state.messages].reverse().find((m) => m.sender_account_id === acc.account_id && m.status !== 'recalled' && m.content)
          if (lastMine) {
            e.preventDefault()
            inputEl.value = lastMine.content
            if (!state.prefs.chatDrafts) state.prefs.chatDrafts = {}
            state.prefs.chatDrafts[state.selectedConvId] = lastMine.content
            persistPrefs()
            return
          }
        }
        if (state.prefs.sendMode === 'ctrl_enter') {
          if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
            e.preventDefault()
            doSendText()
          }
        } else if (e.key === 'Enter' && !e.shiftKey) {
          e.preventDefault()
          doSendText()
        }
      }
      inputEl.onpaste = (e) => {
        const files = Array.from(e.clipboardData?.files || [])
        const imgFile = files.find((f) => (f.type || '').startsWith('image/'))
        if (imgFile) {
          e.preventDefault()
          confirmAndSendImage(imgFile)
        }
      }
    }

    const dropZone = document.getElementById('composer-drop-zone')
    if (dropZone) {
      dropZone.ondragover = (e) => {
        e.preventDefault()
        dropZone.classList.add('drop-active')
      }
      dropZone.ondragleave = () => dropZone.classList.remove('drop-active')
      dropZone.ondrop = (e) => {
        e.preventDefault()
        dropZone.classList.remove('drop-active')
        const file = Array.from(e.dataTransfer?.files || []).find((f) => (f.type || '').startsWith('image/'))
        if (file) confirmAndSendImage(file)
      }
    }

    const emojiBtn = document.getElementById('btn-emoji')
    if (emojiBtn) {
      emojiBtn.onclick = () => {
        state.showEmojiPicker = !state.showEmojiPicker
        if (state.showEmojiPicker) state.showQuickReply = false
        renderPreservingFocus()
      }
    }
    const quickReplyBtn = document.getElementById('btn-quick-reply')
    if (quickReplyBtn) {
      quickReplyBtn.onclick = () => {
        state.showQuickReply = !state.showQuickReply
        if (state.showQuickReply) state.showEmojiPicker = false
        renderPreservingFocus()
      }
    }
    document.querySelectorAll('.btn-pick-quick-reply').forEach((btn) => {
      btn.onclick = () => {
        const txt = btn.getAttribute('data-qr-text') || ''
        if (!inputEl) return
        const nextVal = inputEl.value ? `${inputEl.value} ${txt}` : txt
        inputEl.value = nextVal
        if (!state.prefs.chatDrafts) state.prefs.chatDrafts = {}
        if (activeDraftKey) state.prefs.chatDrafts[activeDraftKey] = nextVal
        persistPrefs()
        state.showQuickReply = false
        render()
        document.getElementById('chat-input')?.focus()
      }
    })
    document.querySelectorAll('.btn-send-quick-reply').forEach((btn) => {
      btn.onclick = async () => {
        const txt = btn.getAttribute('data-qr-text') || ''
        if (!txt || (!state.selectedConvId && !state.pendingDirectPeerId)) return
        try {
          state.showQuickReply = false
          await dispatchChatPayload({ content: txt })
        } catch (err) {
          handleError(err, '发送常用语失败')
        }
      }
    })
    document.querySelectorAll('.btn-del-quick-reply').forEach((btn) => {
      btn.onclick = () => {
        const idx = Number(btn.getAttribute('data-qr-idx'))
        if (!Array.isArray(state.prefs.quickReplies)) return
        state.prefs.quickReplies.splice(idx, 1)
        persistPrefs()
        renderPreservingFocus()
      }
    })
    const addQrBtn = document.getElementById('btn-add-quick-reply')
    const addQrInput = document.getElementById('quick-reply-new-input')
    if (addQrBtn && addQrInput) {
      const addQr = () => {
        const val = addQrInput.value.trim()
        if (!val) return showToast('请输入常用语内容', 'error')
        if (!Array.isArray(state.prefs.quickReplies)) state.prefs.quickReplies = []
        if (!state.prefs.quickReplies.includes(val)) {
          state.prefs.quickReplies.unshift(val)
          if (state.prefs.quickReplies.length > 20) state.prefs.quickReplies.length = 20
          persistPrefs()
        }
        addQrInput.value = ''
        renderPreservingFocus()
      }
      addQrBtn.onclick = addQr
      addQrInput.onkeydown = (e) => {
        if (e.key === 'Enter') {
          e.preventDefault()
          addQr()
        }
      }
    }

    document.querySelectorAll('.emoji-tab').forEach((btn) => {
      btn.onclick = () => {
        const rawTab = btn.getAttribute('data-emoji-tab')
        state.emojiTab = rawTab === 'recent' || rawTab === 'stickers' ? rawTab : Number(rawTab || 0)
        renderPreservingFocus()
      }
    })
    document.querySelectorAll('.emoji-cell').forEach((btn) => {
      btn.onclick = () => {
        const em = btn.getAttribute('data-emoji') || ''
        if (!inputEl) return
        const start = inputEl.selectionStart ?? inputEl.value.length
        const end = inputEl.selectionEnd ?? inputEl.value.length
        const nextVal = inputEl.value.slice(0, start) + em + inputEl.value.slice(end)
        inputEl.value = nextVal
        if (!state.prefs.chatDrafts) state.prefs.chatDrafts = {}
        if (activeDraftKey) state.prefs.chatDrafts[activeDraftKey] = nextVal
        const recents = (state.prefs.recentEmojis || []).filter((x) => x !== em)
        recents.unshift(em)
        state.prefs.recentEmojis = recents.slice(0, 16)
        persistPrefs()
        state.showEmojiPicker = false
        render()
        const restored = document.getElementById('chat-input')
        if (restored) {
          restored.focus()
          try { restored.setSelectionRange(start + em.length, start + em.length) } catch {}
        }
      }
    })
    document.querySelectorAll('.sticker-tile').forEach((tile) => {
      tile.onclick = async () => {
        const mid = tile.getAttribute('data-sticker-media-id')
        if (!mid || !state.selectedConvId) return
        try {
          await desktopApi.sendConversationMessage(acc.access_token, state.selectedConvId, { mediaId: mid })
          state.showEmojiPicker = false
          await selectConversation(state.selectedConvId)
          showToast('贴图已发送', 'success')
        } catch (err) {
          handleError(err, '发送贴图失败')
        }
      }
    })
    document.querySelectorAll('.sticker-remove').forEach((btn) => {
      btn.onclick = (e) => {
        e.stopPropagation()
        const idx = Number(btn.getAttribute('data-sticker-idx'))
        if (Array.isArray(state.prefs.favoriteStickers)) {
          state.prefs.favoriteStickers.splice(idx, 1)
          persistPrefs()
          renderPreservingFocus()
        }
      }
    })

    document.querySelectorAll('.mention-item').forEach((btn) => {
      btn.onclick = () => {
        const name = btn.getAttribute('data-mention-name') || ''
        if (!inputEl) return
        const pos = inputEl.selectionStart ?? inputEl.value.length
        const before = inputEl.value.slice(0, pos).replace(/@([^\s@]{0,20})$/, `@${name} `)
        const after = inputEl.value.slice(pos)
        const nextVal = before + after
        inputEl.value = nextVal
        if (!state.prefs.chatDrafts) state.prefs.chatDrafts = {}
        state.prefs.chatDrafts[state.selectedConvId] = nextVal
        persistPrefs()
        state.mentionQuery = null
        render()
        const restored = document.getElementById('chat-input')
        if (restored) {
          restored.focus()
          try { restored.setSelectionRange(before.length, before.length) } catch {}
        }
      }
    })

    const sendModeBtn = document.getElementById('btn-toggle-send-mode')
    if (sendModeBtn) {
      sendModeBtn.onclick = () => {
        state.prefs.sendMode = state.prefs.sendMode === 'ctrl_enter' ? 'enter' : 'ctrl_enter'
        persistPrefs()
        renderPreservingFocus()
      }
    }

    const imgBtn = document.getElementById('btn-send-image')
    const imgInput = document.getElementById('chat-image-input')
    if (imgBtn && imgInput) {
      imgBtn.onclick = () => imgInput.click()
      imgInput.onchange = () => {
        const file = imgInput.files?.[0]
        imgInput.value = ''
        if (file) confirmAndSendImage(file)
      }
    }

    const voiceRecBtn = document.getElementById('btn-voice-rec')
    if (voiceRecBtn) {
      voiceRecBtn.onclick = async () => {
        if (state.voiceRecorder) {
          const rec = state.voiceRecorder
          if (state.voiceRecTimer) {
            clearInterval(state.voiceRecTimer)
            state.voiceRecTimer = null
          }
          state.voiceRecorder = null
          state.voiceRecSeconds = 0
          const { wavBytes, durationMs } = rec.stop()
          await sendVoiceBytes(wavBytes, durationMs)
        } else {
          try {
            const rec = await createVoiceRecorder()
            state.voiceRecorder = rec
            state.voiceRecSeconds = 0
            state.voiceRecTimer = setInterval(() => {
              state.voiceRecSeconds += 1
              const btn = document.getElementById('btn-voice-rec')
              if (btn) btn.textContent = `⏹️ 停止并发送 (${state.voiceRecSeconds}s)`
            }, 1000)
            renderPreservingFocus()
          } catch (err) {
            showToast(err?.message || '无法开启录音', 'error')
          }
        }
      }
    }

    const voiceFileBtn = document.getElementById('btn-voice-file')
    const voiceFileInput = document.getElementById('chat-voice-input')
    if (voiceFileBtn && voiceFileInput) {
      voiceFileBtn.onclick = () => voiceFileInput.click()
      voiceFileInput.onchange = async () => {
        const file = voiceFileInput.files?.[0]
        voiceFileInput.value = ''
        if (!file) return
        const bytes = new Uint8Array(await file.arrayBuffer())
        const dur = parseWavDurationMs(bytes)
        if (!dur) {
          return showToast('仅支持标准 RIFF/WAVE (.wav) 语音文件', 'error')
        }
        await sendVoiceBytes(bytes, dur)
      }
    }

    document.querySelectorAll('.chat-img').forEach((img) => {
      img.onclick = async () => {
        const mid = img.getAttribute('data-media-id')
        const url = img.src || (await ensureMediaUrl(mid).catch(() => null))
        if (url) openImageLightbox(url, '聊天图片预览')
      }
    })

    document.querySelectorAll('.btn-voice-transcribe').forEach((btn) => {
      btn.onclick = async () => {
        const mid = btn.getAttribute('data-media-id')
        try {
          const meta = await desktopApi.getMediaMeta(acc.access_token, mid)
          const tr = meta?.transcription
          if (!tr) {
            state.voiceTranscriptions[mid] = '服务端未启用语音转写适配器'
          } else if (tr.status === 'succeeded' && tr.text) {
            state.voiceTranscriptions[mid] = `转写：${tr.text}`
          } else if (tr.reason) {
            state.voiceTranscriptions[mid] = `转写状态 (${tr.status})：${tr.reason}`
          } else {
            state.voiceTranscriptions[mid] = `转写处理中 (${tr.status})，稍后再点查看`
          }
          renderPreservingFocus()
        } catch (err) {
          handleError(err, '读取语音转写失败')
        }
      }
    })

    document.querySelectorAll('.msg-quote').forEach((qEl) => {
      qEl.onclick = () => {
        const targetId = qEl.getAttribute('data-jump-msg')
        if (!targetId) return
        state.flashMessageId = targetId
        render()
      }
    })

    document.querySelectorAll('.btn-quote-msg').forEach((btn) => {
      btn.onclick = () => {
        const mid = btn.getAttribute('data-msg-id')
        const msgObj = state.messages.find((x) => x.message_id === mid)
        if (!msgObj) return
        state.quotingMessage = msgObj
        render()
        document.getElementById('chat-input')?.focus()
      }
    })
    document.querySelectorAll('.btn-fwd-msg').forEach((btn) => {
      btn.onclick = () => openForwardModal(btn.getAttribute('data-msg-id'))
    })
    document.querySelectorAll('.btn-report-msg').forEach((btn) => {
      btn.onclick = () => openReportModal({
        resourceType: 'message',
        resourceId: btn.getAttribute('data-msg-id'),
        conversationId: state.selectedConvId,
      })
    })
    document.querySelectorAll('.btn-copy-msg').forEach((btn) => {
      btn.onclick = () => {
        const mid = btn.getAttribute('data-msg-id')
        const m = state.messages.find((x) => x.message_id === mid)
        if (m?.content) copyText(m.content, '消息内容')
      }
    })
    document.querySelectorAll('.btn-fav-sticker').forEach((btn) => {
      btn.onclick = () => {
        const mediaId = btn.getAttribute('data-media-id')
        if (!mediaId) return
        if (!Array.isArray(state.prefs.favoriteStickers)) state.prefs.favoriteStickers = []
        const existsIdx = state.prefs.favoriteStickers.findIndex((s) => s.media_id === mediaId)
        if (existsIdx >= 0) {
          state.prefs.favoriteStickers.splice(existsIdx, 1)
          persistPrefs()
          showToast('已移出收藏贴图', 'info')
        } else {
          state.prefs.favoriteStickers.unshift({ media_id: mediaId, savedAt: Date.now() })
          if (state.prefs.favoriteStickers.length > 24) state.prefs.favoriteStickers.length = 24
          persistPrefs()
          showToast('已收藏为表情贴图', 'success')
        }
        renderPreservingFocus()
      }
    })
    document.querySelectorAll('.btn-reedit-recalled').forEach((btn) => {
      btn.onclick = () => {
        const mid = btn.getAttribute('data-msg-id')
        const txt = state.recalledDrafts[mid]
        if (!txt) return
        if (!state.prefs.chatDrafts) state.prefs.chatDrafts = {}
        state.prefs.chatDrafts[state.selectedConvId] = txt
        persistPrefs()
        render()
        const restored = document.getElementById('chat-input')
        if (restored) {
          restored.focus()
          try { restored.setSelectionRange(txt.length, txt.length) } catch {}
        }
      }
    })
    document.querySelectorAll('.btn-recall').forEach((btn) => {
      btn.onclick = async () => {
        const mid = btn.getAttribute('data-msg-id')
        const targetMsg = state.messages.find((x) => x.message_id === mid)
        try {
          await desktopApi.recallMessage(acc.access_token, mid)
          if (targetMsg && !targetMsg.media && targetMsg.content) {
            state.recalledDrafts[mid] = targetMsg.content
          }
          await selectConversation(state.selectedConvId)
          showToast('消息已撤回（可点击重新编辑）', 'success')
        } catch (err) {
          handleError(err, '撤回失败')
        }
      }
    })
    document.querySelectorAll('.btn-del-self').forEach((btn) => {
      btn.onclick = async () => {
        try {
          await desktopApi.deleteMessageForSelf(acc.access_token, btn.getAttribute('data-msg-id'))
          await selectConversation(state.selectedConvId)
          showToast('已从我的视图删除', 'success')
        } catch (err) {
          handleError(err, '删除失败')
        }
      }
    })

    document.querySelectorAll('.msg-row').forEach((row) => {
      row.oncontextmenu = (e) => {
        e.preventDefault()
        const mid = row.getAttribute('data-msg-id')
        const m = state.messages.find((x) => x.message_id === mid)
        if (!m) return
        const mine = m.sender_account_id === acc.account_id
        const recalled = m.status === 'recalled'
        const menuItems = []
        if (m.content && !recalled) {
          menuItems.push({ label: '复制正文', onClick: () => copyText(m.content, '消息内容') })
        }
        if (m.media?.media_type === 'image' && !recalled) {
          menuItems.push({ label: '收藏为贴图', onClick: () => row.querySelector('.btn-fav-sticker')?.click() })
        }
        if (!recalled) {
          menuItems.push({ label: '引用回复', onClick: () => { state.quotingMessage = m; render(); document.getElementById('chat-input')?.focus() } })
          menuItems.push({ label: '转发消息', onClick: () => openForwardModal(m.message_id) })
        }
        menuItems.push({
          label: '多选消息',
          onClick: () => {
            state.multiSelectMode = true
            state.selectedMsgIds = new Set([m.message_id])
            render()
          },
        })
        if (mine && !recalled) {
          menuItems.push({ label: '撤回消息', onClick: () => row.querySelector('.btn-recall')?.click() })
        }
        menuItems.push({ label: '仅自己删除', onClick: () => row.querySelector('.btn-del-self')?.click() })
        if (!mine && !recalled) {
          menuItems.push({ divider: true })
          menuItems.push({
            label: '举报该消息',
            danger: true,
            onClick: () => openReportModal({ resourceType: 'message', resourceId: m.message_id, conversationId: state.selectedConvId }),
          })
        }
        showContextMenu(e.clientX, e.clientY, menuItems)
      }
    })
  }

  if (state.nav === 'contacts') {
    const myNo = shortAccountId(acc.account_id)
    document.getElementById('btn-copy-my-id').onclick = () => copyText(myNo, '我的账号 ID')
    const copyInviteBtn = document.getElementById('btn-copy-invite-card')
    if (copyInviteBtn) {
      copyInviteBtn.onclick = () => {
        const myName = state.profile?.display_name || acc.display_name || acc.username
        copyText(`【星语 openchat 加好友名片】\n服务器：${window.location.origin}\n昵称：${myName}\n账号 ID：${myNo}`, '加好友名片')
      }
    }
    const contactSearchEl = document.getElementById('contact-search-input')
    if (contactSearchEl) {
      contactSearchEl.oninput = () => {
        state.contactSearch = contactSearchEl.value
        renderPreservingFocus()
      }
    }
    document.querySelectorAll('.btn-edit-remark').forEach((btn) => {
      btn.onclick = () => openEditRemarkModal(btn.getAttribute('data-peer-id'))
    })
    const copyReq = document.getElementById('btn-copy-req-id')
    if (copyReq) copyReq.onclick = () => copyText(state.lastSentRequest.request_id, '好友申请 ID')
    document.getElementById('btn-refresh-contacts').onclick = () => refreshNavData('contacts')
    document.getElementById('btn-refresh-requests').onclick = () => refreshNavData('contacts')

    document.querySelectorAll('.btn-quick-accept-req').forEach((btn) => {
      btn.onclick = async () => {
        const reqId = btn.getAttribute('data-req-id')
        if (!reqId) return
        btn.disabled = true
        try {
          await desktopApi.acceptRelationRequest(acc.access_token, reqId)
          showToast('已同意好友申请', 'success')
          await refreshNavData('contacts')
        } catch (err) {
          handleError(err, '接受好友申请失败')
        } finally {
          btn.disabled = false
        }
      }
    })

    document.getElementById('btn-send-rel-req').onclick = async () => {
      const targetId = document.getElementById('rel-target-id').value.trim()
      const msg = document.getElementById('rel-message').value.trim()
      if (!targetId) return showToast('请填写对方账号 ID', 'error')
      try {
        const res = await desktopApi.sendRelationRequest(acc.access_token, { recipientAccountId: targetId, message: msg })
        state.lastSentRequest = res
        showToast('好友申请已发送', 'success')
        await refreshNavData('contacts')
      } catch (err) {
        handleError(err, '发送好友申请失败')
      }
    }

    document.getElementById('btn-accept-rel-req').onclick = async () => {
      const reqId = document.getElementById('rel-accept-id').value.trim()
      if (!reqId) return showToast('请填写好友申请 ID', 'error')
      try {
        await desktopApi.acceptRelationRequest(acc.access_token, reqId)
        document.getElementById('rel-accept-id').value = ''
        showToast('已同意好友申请', 'success')
        await refreshNavData('contacts')
      } catch (err) {
        handleError(err, '接受好友申请失败')
      }
    }

    document.querySelectorAll('.btn-dm-friend').forEach((btn) => {
      btn.onclick = () => openDirectChatWithPeer(btn.getAttribute('data-peer-id'))
    })
    document.querySelectorAll('.btn-friend-detail').forEach((el) => {
      el.onclick = () => openFriendDetailModal(el.getAttribute('data-peer-id'))
    })
    document.querySelectorAll('.btn-view-user-moments').forEach((btn) => {
      btn.onclick = () => openUserMomentsModal(btn.getAttribute('data-peer-id'))
    })
    document.querySelectorAll('.btn-report-account').forEach((btn) => {
      btn.onclick = () => openReportModal({ resourceType: 'account', resourceId: btn.getAttribute('data-peer-id') })
    })
    document.querySelectorAll('.btn-block-peer').forEach((btn) => {
      btn.onclick = async () => {
        try {
          await desktopApi.blockAccount(acc.access_token, btn.getAttribute('data-peer-id'))
          showToast('已屏蔽该账号', 'success')
          await refreshNavData('contacts')
        } catch (err) {
          handleError(err, '屏蔽失败')
        }
      }
    })
  }

  if (state.nav === 'groups') {
    document.getElementById('btn-refresh-groups').onclick = () => refreshNavData('groups')
    document.getElementById('btn-create-group').onclick = async () => {
      const name = document.getElementById('grp-name').value.trim()
      const membersRaw = document.getElementById('grp-members').value.trim()
      if (!name) return showToast('请输入群名称', 'error')
      const checkedIds = Array.from(document.querySelectorAll('.grp-friend-check:checked')).map((c) => c.value)
      const manualIds = membersRaw ? membersRaw.split(',').map((s) => s.trim()).filter(Boolean) : []
      const memberIds = Array.from(new Set([...checkedIds, ...manualIds]))
      try {
        const grp = await desktopApi.createGroup(acc.access_token, { name, memberAccountIds: memberIds })
        state.selectedGroupId = grp.conversation_id
        document.getElementById('grp-name').value = ''
        document.getElementById('grp-members').value = ''
        showToast(`群聊「${grp.name}」创建成功`, 'success')
        await refreshNavData('groups')
      } catch (err) {
        handleError(err, '创建群聊失败')
      }
    }

    document.getElementById('btn-accept-group').onclick = async () => {
      const convId = document.getElementById('grp-accept-id').value.trim()
      if (!convId) return showToast('请输入群会话 ID', 'error')
      try {
        await desktopApi.acceptGroupInvite(acc.access_token, convId, acc.account_id)
        document.getElementById('grp-accept-id').value = ''
        showToast('已加入群聊', 'success')
        await refreshNavData('groups')
      } catch (err) {
        handleError(err, '接受群邀请失败')
      }
    }

    document.querySelectorAll('.btn-open-group-chat').forEach((btn) => {
      btn.onclick = async () => {
        const gid = btn.getAttribute('data-grp-id')
        state.nav = 'chats'
        await refreshNavData('chats')
        await selectConversation(gid)
      }
    })
    document.querySelectorAll('.btn-inspect-group').forEach((btn) => {
      btn.onclick = async () => {
        state.selectedGroupId = btn.getAttribute('data-grp-id')
        await refreshNavData('groups')
      }
    })
    const invitePick = document.getElementById('grp-invite-pick')
    const inviteAcc = document.getElementById('grp-invite-acc')
    if (invitePick && inviteAcc) {
      invitePick.onchange = () => {
        if (invitePick.value) inviteAcc.value = invitePick.value
      }
    }
    const renameBtn = document.getElementById('btn-rename-group')
    if (renameBtn) {
      renameBtn.onclick = async () => {
        const newName = document.getElementById('grp-rename-input')?.value?.trim() || ''
        if (!newName) return showToast('请输入新的群名称', 'error')
        try {
          await desktopApi.renameGroup(acc.access_token, state.selectedGroupId, newName)
          showToast('群名称已更新', 'success')
          await refreshNavData('groups')
        } catch (err) {
          handleError(err, '修改群名称失败')
        }
      }
    }
    const inviteBtn = document.getElementById('btn-invite-group')
    if (inviteBtn) {
      inviteBtn.onclick = async () => {
        const peerId = document.getElementById('grp-invite-acc').value.trim()
        if (!peerId) return showToast('请输入受邀账号 ID', 'error')
        try {
          await desktopApi.inviteGroupMember(acc.access_token, state.selectedGroupId, peerId)
          document.getElementById('grp-invite-acc').value = ''
          showToast('群邀请已发送', 'success')
          await refreshNavData('groups')
        } catch (err) {
          handleError(err, '邀请成员失败')
        }
      }
    }
    document.querySelectorAll('.btn-toggle-admin').forEach((btn) => {
      btn.onclick = async () => {
        const uid = btn.getAttribute('data-acc-id')
        const nextRole = btn.getAttribute('data-next-role')
        try {
          await desktopApi.changeGroupMemberRole(acc.access_token, state.selectedGroupId, uid, nextRole)
          showToast(nextRole === 'admin' ? '已设为管理员' : '已撤销管理员', 'success')
          await refreshNavData('groups')
        } catch (err) {
          handleError(err, '变更角色失败')
        }
      }
    })
    document.querySelectorAll('.btn-remove-member').forEach((btn) => {
      btn.onclick = async () => {
        const uid = btn.getAttribute('data-acc-id')
        try {
          await desktopApi.removeGroupMember(acc.access_token, state.selectedGroupId, uid)
          showToast('已移出该成员', 'success')
          await refreshNavData('groups')
        } catch (err) {
          handleError(err, '移出成员失败')
        }
      }
    })
    const dissolveBtn = document.getElementById('btn-dissolve-group')
    if (dissolveBtn) {
      dissolveBtn.onclick = async () => {
        try {
          await desktopApi.dissolveGroup(acc.access_token, state.selectedGroupId)
          state.selectedGroupId = ''
          state.groupMembers = []
          showToast('群聊已解散', 'success')
          await refreshNavData('groups')
        } catch (err) {
          handleError(err, '解散群聊失败')
        }
      }
    }
    const leaveBtn = document.getElementById('btn-leave-group')
    if (leaveBtn) {
      leaveBtn.onclick = async () => {
        try {
          await desktopApi.leaveGroup(acc.access_token, state.selectedGroupId)
          state.selectedGroupId = ''
          state.groupMembers = []
          showToast('已退出群聊', 'success')
          await refreshNavData('groups')
        } catch (err) {
          handleError(err, '退群失败')
        }
      }
    }
  }

  if (state.nav === 'moments') {
    document.getElementById('btn-refresh-moments').onclick = () => refreshNavData('moments')
    const inboxBtn = document.getElementById('btn-open-moment-inbox')
    if (inboxBtn) inboxBtn.onclick = openMomentInboxModal
    const viewAlertsBtn = document.getElementById('btn-view-moment-alerts')
    if (viewAlertsBtn) viewAlertsBtn.onclick = openMomentInboxModal
    const markAlertsReadBtn = document.getElementById('btn-mark-moment-alerts-read')
    if (markAlertsReadBtn) {
      markAlertsReadBtn.onclick = () => {
        markMomentsActivitySeen()
        showToast('已标为已读', 'success')
        render()
      }
    }
    const momInput = document.getElementById('mom-content')
    if (momInput) {
      momInput.oninput = () => {
        state.momentComposeText = momInput.value
      }
    }
    const momScope = document.getElementById('mom-scope')
    if (momScope) {
      momScope.onchange = () => {
        state.momentScope = momScope.value
        render()
      }
    }
    document.querySelectorAll('.mom-spec-friend').forEach((chk) => {
      chk.onchange = () => {
        state.momentSpecIds = Array.from(document.querySelectorAll('.mom-spec-friend:checked')).map((c) => c.value)
      }
    })
    document.querySelectorAll('.btn-remove-mom-img').forEach((btn) => {
      btn.onclick = () => {
        const idx = Number(btn.getAttribute('data-idx'))
        const removed = state.momentUploadIds.splice(idx, 1)
        const removedId = removed?.[0]
        if (removedId) {
          desktopApi.deleteMedia(acc.access_token, removedId).catch(() => {})
        }
        render()
      }
    })
    document.querySelectorAll('.btn-moment-detail').forEach((btn) => {
      btn.onclick = () => openMomentDetailModal(btn.getAttribute('data-mom-id'))
    })

    const saveDraftBtn = document.getElementById('btn-save-mom-draft')
    if (saveDraftBtn) {
      saveDraftBtn.onclick = async () => {
        const content = (state.momentComposeText || document.getElementById('mom-content').value).trim()
        if (!content && state.momentUploadIds.length === 0) {
          return showToast('请先输入草稿内容或添加配图', 'error')
        }
        try {
          state.momentDraft = await desktopApi.saveMomentDraft(acc.access_token, {
            content,
            mediaIds: [...state.momentUploadIds],
          })
          showToast('草稿已保存到服务端', 'success')
          render()
        } catch (err) {
          handleError(err, '保存草稿失败')
        }
      }
    }
    const loadDraftBtn = document.getElementById('btn-load-mom-draft')
    if (loadDraftBtn && state.momentDraft) {
      loadDraftBtn.onclick = () => {
        state.momentComposeText = state.momentDraft.content || ''
        if (Array.isArray(state.momentDraft.media_ids) && state.momentDraft.media_ids.length > 0) {
          state.momentUploadIds = [...state.momentDraft.media_ids]
        }
        render()
        showToast('已恢复草稿内容', 'info')
      }
    }
    const clearDraftBtn = document.getElementById('btn-clear-mom-draft')
    if (clearDraftBtn) {
      clearDraftBtn.onclick = async () => {
        try {
          await desktopApi.deleteMomentDraft(acc.access_token)
          state.momentDraft = null
          showToast('已清除服务端草稿', 'success')
          render()
        } catch (err) {
          handleError(err, '清除草稿失败')
        }
      }
    }

    const imgBtn = document.getElementById('btn-mom-add-img')
    const imgInput = document.getElementById('mom-image-input')
    imgBtn.onclick = () => imgInput.click()
    imgInput.onchange = async () => {
      const file = imgInput.files?.[0]
      imgInput.value = ''
      if (!file) return
      try {
        showToast('正在上传配图…', 'info')
        const uploaded = await desktopApi.uploadImage(acc.access_token, file)
        state.momentUploadIds.push(uploaded.media_id)
        showToast('配图上传成功', 'success')
        render()
      } catch (err) {
        handleError(err, '配图上传失败')
      }
    }
    document.getElementById('btn-publish-moment').onclick = async () => {
      const content = (document.getElementById('mom-content').value || state.momentComposeText).trim()
      const scope = document.getElementById('mom-scope').value
      const targetIds = scope === 'specified' ? [...state.momentSpecIds] : []
      if (!content && state.momentUploadIds.length === 0) {
        return showToast('请输入动态文字或添加图片', 'error')
      }
      if (scope === 'specified' && targetIds.length === 0) {
        return showToast('指定好友可见时请至少勾选 1 位好友', 'error')
      }
      try {
        await desktopApi.publishMoment(acc.access_token, {
          content: content || '[图片动态]',
          mediaIds: [...state.momentUploadIds],
          scope,
          targetAccountIds: targetIds,
        })
        state.momentUploadIds = []
        state.momentComposeText = ''
        state.momentSpecIds = []
        state.momentScope = 'all_contacts'
        if (state.momentDraft) {
          await desktopApi.deleteMomentDraft(acc.access_token).catch(() => {})
          state.momentDraft = null
        }
        showToast('动态发布成功', 'success')
        await refreshNavData('moments')
      } catch (err) {
        handleError(err, '发布动态失败')
      }
    }
    const moreMomBtn = document.getElementById('btn-load-more-moments')
    if (moreMomBtn) {
      moreMomBtn.onclick = async () => {
        if (!state.momentNextCursor) return
        try {
          const page = await desktopApi.listMomentsPage(acc.access_token, {
            limit: 20,
            cursor: state.momentNextCursor,
          })
          const extra = page?.data?.items || []
          const seen = new Set(state.moments.map((m) => m.moment_id))
          state.moments = [...state.moments, ...extra.filter((m) => !seen.has(m.moment_id))]
          state.momentHasMore = !!page?.meta?.has_more
          state.momentNextCursor = page?.meta?.next_cursor || null
          render()
        } catch (err) {
          handleError(err, '加载更多动态失败')
        }
      }
    }

    document.querySelectorAll('.mom-img-preview').forEach((img) => {
      img.onclick = async () => {
        const mid = img.getAttribute('data-media-id')
        const url = img.src || (await ensureMediaUrl(mid).catch(() => null))
        if (url) openImageLightbox(url, '朋友圈配图预览')
      }
    })
    document.querySelectorAll('.mom-audience-select').forEach((sel) => {
      sel.onchange = async () => {
        const mid = sel.getAttribute('data-mom-id')
        const scope = sel.value
        try {
          await desktopApi.updateMomentAudience(acc.access_token, mid, scope)
          showToast('可见范围已更新', 'success')
          await refreshNavData('moments')
        } catch (err) {
          handleError(err, '修改可见范围失败')
        }
      }
    })
    document.querySelectorAll('.btn-report-moment').forEach((btn) => {
      btn.onclick = () => openReportModal({ resourceType: 'moment', resourceId: btn.getAttribute('data-mom-id') })
    })
    document.querySelectorAll('.btn-del-moment').forEach((btn) => {
      btn.onclick = async () => {
        try {
          await desktopApi.deleteMoment(acc.access_token, btn.getAttribute('data-mom-id'))
          showToast('动态已删除', 'success')
          await refreshNavData('moments')
        } catch (err) {
          handleError(err, '删除动态失败')
        }
      }
    })
    document.querySelectorAll('.btn-toggle-like').forEach((btn) => {
      btn.onclick = async () => {
        const mid = btn.getAttribute('data-mom-id')
        const target = state.moments.find((x) => x.moment_id === mid)
        if (!target) return
        const likesArr = Array.isArray(target.likes) ? target.likes : []
        const currentlyLiked = typeof target.liked_by_me === 'boolean'
          ? target.liked_by_me
          : likesArr.some((l) => l.account_id === acc.account_id)
        try {
          if (currentlyLiked) {
            await desktopApi.unlikeMoment(acc.access_token, mid)
            showToast('已取消点赞', 'info')
          } else {
            try {
              await desktopApi.likeMoment(acc.access_token, mid)
              showToast('点赞成功', 'success')
            } catch (err) {
              if (err?.code === 'OCH-4001') {
                showToast('你已赞过该动态', 'info')
              } else {
                throw err
              }
            }
          }
          // 从服务端拉取该条动态最新持久化快照并原地替换，绝不跳回顶部，也绝不悄悄清掉他人未读提醒
          const fresh = await desktopApi.getMoment(acc.access_token, mid).catch(() => null)
          if (fresh) {
            const idx = state.moments.findIndex((x) => x.moment_id === mid)
            if (idx >= 0) state.moments[idx] = fresh
            const hIdx = (state.myHomeMoments || []).findIndex((x) => x.moment_id === mid)
            if (hIdx >= 0) state.myHomeMoments[hIdx] = fresh
            processMomentNotifications(mergeMomentsById(state.moments, state.myHomeMoments), { allowNotify: false })
          }
          render()
        } catch (err) {
          handleError(err, '点赞操作失败')
        }
      }
    })
    document.querySelectorAll('.btn-send-comment').forEach((btn) => {
      btn.onclick = async () => {
        const mid = btn.getAttribute('data-mom-id')
        const input = document.querySelector(`.mom-comment-input[data-mom-id="${mid}"]`)
        const text = input?.value?.trim() || ''
        if (!text) return showToast('请输入评论内容', 'error')
        try {
          await desktopApi.commentMoment(acc.access_token, { momentId: mid, content: text })
          input.value = ''
          delete state.momentCommentDrafts[mid]
          const fresh = await desktopApi.getMoment(acc.access_token, mid).catch(() => null)
          if (fresh) {
            const idx = state.moments.findIndex((x) => x.moment_id === mid)
            if (idx >= 0) state.moments[idx] = fresh
            const hIdx = (state.myHomeMoments || []).findIndex((x) => x.moment_id === mid)
            if (hIdx >= 0) state.myHomeMoments[hIdx] = fresh
            processMomentNotifications(mergeMomentsById(state.moments, state.myHomeMoments), { allowNotify: false })
          }
          showToast('评论已发表', 'success')
          render()
        } catch (err) {
          handleError(err, '评论失败')
        }
      }
    })
    document.querySelectorAll('.btn-del-comment').forEach((btn) => {
      btn.onclick = async () => {
        const mid = btn.getAttribute('data-mom-id')
        const cid = btn.getAttribute('data-cmt-id')
        try {
          await desktopApi.deleteComment(acc.access_token, cid)
          const fresh = await desktopApi.getMoment(acc.access_token, mid).catch(() => null)
          if (fresh) {
            const idx = state.moments.findIndex((x) => x.moment_id === mid)
            if (idx >= 0) state.moments[idx] = fresh
            const hIdx = (state.myHomeMoments || []).findIndex((x) => x.moment_id === mid)
            if (hIdx >= 0) state.myHomeMoments[hIdx] = fresh
            processMomentNotifications(mergeMomentsById(state.moments, state.myHomeMoments), { allowNotify: false })
          }
          showToast('评论已删除', 'success')
          render()
        } catch (err) {
          handleError(err, '删除评论失败')
        }
      }
    })
  }

  if (state.nav === 'profile') {
    document.querySelectorAll('.btn-profile-tab').forEach((btn) => {
      btn.onclick = () => {
        state.profileTab = btn.getAttribute('data-profile-tab') || 'moments'
        render()
      }
    })
    const editProfBtn = document.getElementById('btn-home-edit-profile')
    if (editProfBtn) editProfBtn.onclick = openEditProfileModal
    const uploadCoverBtn = document.getElementById('btn-home-upload-cover')
    const coverInput = document.getElementById('profile-cover-file-input')
    if (uploadCoverBtn && coverInput) {
      uploadCoverBtn.onclick = () => coverInput.click()
      coverInput.onchange = async () => {
        const file = coverInput.files?.[0]
        coverInput.value = ''
        if (file) await uploadAndApplyProfileImage(file, { asCover: true })
      }
    }
    const copyCardBtn = document.getElementById('btn-home-copy-card')
    if (copyCardBtn) {
      copyCardBtn.onclick = () => {
        const p = state.profile || {}
        const lines = [
          `昵称：${p.display_name || acc.display_name || ''}`,
          `账号 ID：${shortAccountId(acc.account_id || '', p.account_no)}`,
          p.region ? `所在地：${p.region}` : '',
          p.occupation ? `职业：${p.occupation}` : '',
          p.signature ? `签名：${p.signature}` : '',
          p.website ? `主页：${p.website}` : '',
        ].filter(Boolean)
        copyText(lines.join('\n'), '个人名片')
      }
    }
    const homeRefreshBtn = document.getElementById('btn-home-refresh')
    if (homeRefreshBtn) {
      homeRefreshBtn.onclick = async () => {
        await refreshNavData('profile')
        showToast('个人主页已刷新', 'info')
      }
    }
    const goMomentsBtn = document.getElementById('btn-home-go-moments')
    if (goMomentsBtn) {
      goMomentsBtn.onclick = () => {
        state.nav = 'moments'
        refreshNavData('moments')
      }
    }
    document.querySelectorAll('.mom-img-preview').forEach((img) => {
      img.onclick = async () => {
        const mid = img.getAttribute('data-media-id')
        const url = img.src || (await ensureMediaUrl(mid).catch(() => null))
        if (url) openImageLightbox(url, '相册大图预览')
      }
    })
  }

  if (state.nav === 'settings') {
    document.querySelectorAll('.settings-nav-btn').forEach((btn) => {
      btn.onclick = () => {
        const tabId = btn.getAttribute('data-settings-tab')
        if (tabId && tabId !== state.settingsTab) {
          state.settingsTab = tabId
          render()
        }
      }
    })
    const settingsSwitchSrvBtn = document.getElementById('btn-settings-switch-server')
    if (settingsSwitchSrvBtn) {
      settingsSwitchSrvBtn.onclick = () => openServerSwitcherModal()
    }
    const goProfileHomeBtn = document.getElementById('btn-go-profile-home')
    if (goProfileHomeBtn) {
      goProfileHomeBtn.onclick = () => {
        state.nav = 'profile'
        refreshNavData('profile')
      }
    }
    const copyLoginUserBtn = document.getElementById('btn-copy-login-username')
    if (copyLoginUserBtn) {
      copyLoginUserBtn.onclick = () => copyText(state.profile?.username || acc.username || '', '登录账号')
    }
    const copySettingsAccIdBtn = document.getElementById('btn-copy-settings-acc-id')
    if (copySettingsAccIdBtn) {
      copySettingsAccIdBtn.onclick = () => copyText(shortAccountId(acc.account_id || ''), '账号 ID')
    }
    const copySettingsAccUuidBtn = document.getElementById('btn-copy-settings-acc-uuid')
    if (copySettingsAccUuidBtn) {
      copySettingsAccUuidBtn.onclick = () => copyText(acc.account_id || '', '技术标识 UUID')
    }
    const issueCredBtn = document.getElementById('btn-issue-agent-cred')
    if (issueCredBtn) {
      issueCredBtn.onclick = async () => {
        const ttlEl = document.getElementById('agent-cred-ttl')
        const ttlSeconds = Number(ttlEl?.value || 2592000)
        issueCredBtn.disabled = true
        try {
          const issued = await desktopApi.issueAgentCredential(acc.access_token, { ttlSeconds })
          state.latestIssuedAgentCredential = issued
          showToast('Agent 凭证已签发，请立即复制明文令牌', 'success')
          const credPage = await desktopApi.listAgentCredentials(acc.access_token).catch(() => null)
          if (credPage?.items) state.agentCredentials = credPage.items
          render()
        } catch (err) {
          handleError(err, '签发 Agent 凭证失败')
        } finally {
          issueCredBtn.disabled = false
        }
      }
    }
    const refreshCredsBtn = document.getElementById('btn-refresh-agent-creds')
    if (refreshCredsBtn) {
      refreshCredsBtn.onclick = async () => {
        await refreshNavData('settings')
        showToast('Agent 凭证列表已刷新', 'info')
      }
    }
    const copyIssuedBtn = document.getElementById('btn-copy-issued-agent-token')
    if (copyIssuedBtn && state.latestIssuedAgentCredential?.credential_token) {
      copyIssuedBtn.onclick = () => copyText(state.latestIssuedAgentCredential.credential_token, 'Agent 凭证令牌')
    }
    const hideIssuedBtn = document.getElementById('btn-hide-issued-agent-token')
    if (hideIssuedBtn) {
      hideIssuedBtn.onclick = () => {
        state.latestIssuedAgentCredential = null
        render()
      }
    }
    document.querySelectorAll('.btn-revoke-agent-cred').forEach((btn) => {
      btn.onclick = async () => {
        const credId = btn.getAttribute('data-cred-id')
        if (!credId) return
        try {
          await desktopApi.revokeAgentCredential(acc.access_token, credId)
          if (state.latestIssuedAgentCredential?.credential?.credential_id === credId) {
            state.latestIssuedAgentCredential = null
          }
          showToast('Agent 凭证已吊销并立即失效', 'success')
          await refreshNavData('settings')
        } catch (err) {
          handleError(err, '吊销 Agent 凭证失败')
        }
      }
    })

    const updateStatusBtn = document.getElementById('btn-update-status')
    if (updateStatusBtn) {
      updateStatusBtn.onclick = async () => {
        const next = document.getElementById('status-select')?.value
        if (!next) return
        try {
          state.accountStatus = await desktopApi.updateAccountStatus(acc.access_token, next)
          showToast(`在线状态已切换为 ${next}`, 'success')
          render()
        } catch (err) {
          handleError(err, '切换状态失败')
        }
      }
    }
    document.querySelectorAll('.btn-skin').forEach((btn) => {
      btn.onclick = () => {
        applySkin(btn.getAttribute('data-skin'), true)
        persistPrefs()
        render()
      }
    })
    const toggleThemeBtn = document.getElementById('btn-toggle-theme')
    if (toggleThemeBtn) {
      toggleThemeBtn.onclick = () => {
        applyTheme(state.theme === 'dark' ? 'light' : 'dark', true)
        render()
      }
    }
    document.querySelectorAll('.btn-font-size').forEach((btn) => {
      btn.onclick = () => {
        applyFontSize(btn.getAttribute('data-font'), true)
        persistPrefs()
        render()
      }
    })
    const sendModeBtn = document.getElementById('btn-pref-send-mode')
    if (sendModeBtn) {
      sendModeBtn.onclick = () => {
        state.prefs.sendMode = state.prefs.sendMode === 'ctrl_enter' ? 'enter' : 'ctrl_enter'
        persistPrefs()
        render()
      }
    }
    const notifyBtn = document.getElementById('btn-pref-notify')
    if (notifyBtn) {
      notifyBtn.onclick = async () => {
        if (!state.prefs.desktopNotify && typeof Notification !== 'undefined' && Notification.permission === 'default') {
          await Notification.requestPermission().catch(() => {})
        }
        state.prefs.desktopNotify = !state.prefs.desktopNotify
        persistPrefs()
        render()
      }
    }
    const soundBtn = document.getElementById('btn-pref-sound')
    if (soundBtn) {
      soundBtn.onclick = () => {
        state.prefs.soundEnabled = state.prefs.soundEnabled === false
        persistPrefs()
        if (state.prefs.soundEnabled) playNotificationChime()
        render()
      }
    }
    const testSoundBtn = document.getElementById('btn-test-sound')
    if (testSoundBtn) {
      testSoundBtn.onclick = () => {
        playNotificationChime()
        showToast('已播放消息提示音', 'info')
      }
    }

    const regPushBtn = document.getElementById('btn-register-push-token')
    if (regPushBtn) {
      regPushBtn.onclick = async () => {
        const rawTok = document.getElementById('push-token-val')?.value?.trim() || ''
        const platform = document.getElementById('push-token-platform')?.value || 'web'
        const provider = document.getElementById('push-token-provider')?.value || 'fcm'
        if (rawTok.length < 8) return showToast('推送令牌长度至少需要 8 位字符', 'error')
        try {
          await desktopApi.registerPushToken(acc.access_token, {
            pushToken: rawTok,
            platform,
            provider,
          })
          showToast('推送令牌已登记', 'success')
          await refreshNavData('settings')
        } catch (err) {
          handleError(err, '登记推送令牌失败')
        }
      }
    }
    document.querySelectorAll('.btn-revoke-push-token').forEach((btn) => {
      btn.onclick = async () => {
        try {
          await desktopApi.revokePushToken(acc.access_token, btn.getAttribute('data-token-id'))
          showToast('推送令牌已撤销', 'success')
          await refreshNavData('settings')
        } catch (err) {
          handleError(err, '撤销推送令牌失败')
        }
      }
    })

    const scBtn = document.getElementById('btn-shortcuts-help')
    if (scBtn) scBtn.onclick = openShortcutsModal
    const syncBtn = document.getElementById('btn-sync-check')
    if (syncBtn) {
      syncBtn.onclick = async () => {
        try {
          const res = await desktopApi.syncChanges(acc.access_token, { limit: 50 })
          const items = res?.data?.items || []
          state.lastSyncInfo = {
            count: items.length,
            nextCursor: res?.meta?.next_cursor ?? null,
            checkedAt: new Date().toLocaleTimeString(),
          }
          showToast(`增量同步检查完成：${items.length} 条变更`, 'success')
          render()
        } catch (err) {
          handleError(err, '增量同步失败')
        }
      }
    }
    const clearDraftsBtn = document.getElementById('btn-clear-local-drafts')
    if (clearDraftsBtn) {
      clearDraftsBtn.onclick = () => {
        state.prefs.chatDrafts = {}
        persistPrefs()
        showToast('已清空本账号全部未发草稿', 'info')
        render()
      }
    }
    const clearMediaCacheBtn = document.getElementById('btn-clear-media-cache')
    if (clearMediaCacheBtn) {
      clearMediaCacheBtn.onclick = () => {
        Object.values(state.mediaUrls || {}).forEach((u) => {
          try { URL.revokeObjectURL(u) } catch {}
        })
        state.mediaUrls = {}
        showToast('已清理本账号媒体预览缓存', 'info')
        render()
      }
    }
    const setPinBtn = document.getElementById('btn-set-pin')
    if (setPinBtn) setPinBtn.onclick = () => triggerPinLockFlow()
    const clearPinBtn = document.getElementById('btn-clear-pin')
    if (clearPinBtn) {
      clearPinBtn.onclick = () => {
        state.prefs.lockPinHash = null
        state.locked = false
        persistPrefs()
        showToast('已清除锁屏 PIN', 'info')
        render()
      }
    }

    const startDelBtn = document.getElementById('btn-start-del-confirm')
    if (startDelBtn) {
      startDelBtn.onclick = async () => {
        try {
          state.deletionConfirmation = await desktopApi.issueDeletionConfirmation(acc.access_token)
          showToast('已签发一次性注销确认凭证', 'info')
          render()
        } catch (err) {
          handleError(err, '签发注销确认失败')
        }
      }
    }
    const abortDelBtn = document.getElementById('btn-abort-del-confirm')
    if (abortDelBtn) {
      abortDelBtn.onclick = () => {
        state.deletionConfirmation = null
        render()
      }
    }
    const confirmDelBtn = document.getElementById('btn-confirm-account-deletion')
    if (confirmDelBtn && state.deletionConfirmation) {
      confirmDelBtn.onclick = async () => {
        try {
          state.accountDeletion = await desktopApi.requestAccountDeletion(
            acc.access_token,
            state.deletionConfirmation.confirmation_token,
          )
          state.deletionConfirmation = null
          showToast('已进入账号注销冷却期（冷却期内可随时撤销）', 'info')
          render()
        } catch (err) {
          handleError(err, '申请注销失败')
        }
      }
    }
    const cancelDelBtn = document.getElementById('btn-cancel-account-deletion')
    if (cancelDelBtn) {
      cancelDelBtn.onclick = async () => {
        try {
          state.accountDeletion = await desktopApi.cancelAccountDeletion(acc.access_token)
          showToast('已撤销账号注销申请', 'success')
          render()
        } catch (err) {
          handleError(err, '撤销注销失败')
        }
      }
    }

    document.querySelectorAll('.btn-withdraw-report').forEach((btn) => {
      btn.onclick = async () => {
        try {
          await desktopApi.withdrawReport(acc.access_token, btn.getAttribute('data-rpt-id'))
          showToast('举报已撤回', 'success')
          await refreshNavData('settings')
        } catch (err) {
          handleError(err, '撤回举报失败')
        }
      }
    })

    document.querySelectorAll('.btn-switch-acc').forEach((btn) => {
      btn.onclick = async () => {
        const nextId = btn.getAttribute('data-acc-id')
        if (nextId === state.activeAccountId) return
        state.activeAccountId = nextId
        state.prefs = loadUserPrefs(currentPrefsKey(nextId))
        applySkin(resolveEffectiveSkin(), false)
        applyFontSize(resolveEffectiveFontSize(), false)
        saveAccounts()
        resetSessionWorkspaceState()
        state.nav = 'chats'
        await loadInitialWorkspace()
        render()
      }
    })
    const addAccBtn = document.getElementById('btn-add-another-acc')
    if (addAccBtn) {
      addAccBtn.onclick = () => {
        stopPolling()
        resetSessionWorkspaceState()
        state.authTab = 'login'
        state.activeAccountId = ''
        render()
      }
    }
    const logoutAccBtn = document.getElementById('btn-logout-acc')
    if (logoutAccBtn) {
      logoutAccBtn.onclick = () => {
        stopPolling()
        resetSessionWorkspaceState()
        state.authTab = 'login'
        const srvKey = activeServer().key
        state.accounts = state.accounts.filter(
          (a) => !((a.server_key || LOCAL_SERVER_KEY) === srvKey && a.account_id === acc.account_id),
        )
        state.activeAccountId = activeServerAccounts()[0]?.account_id || ''
        state.prefs = loadUserPrefs(currentPrefsKey(state.activeAccountId))
        applySkin(resolveEffectiveSkin(), false)
        applyFontSize(resolveEffectiveFontSize(), false)
        saveAccounts()
        render()
      }
    }
    document.querySelectorAll('.btn-unblock').forEach((btn) => {
      btn.onclick = async () => {
        try {
          await desktopApi.unblockAccount(acc.access_token, btn.getAttribute('data-acc-id'))
          showToast('已解除屏蔽', 'success')
          await refreshNavData('settings')
        } catch (err) {
          handleError(err, '解除屏蔽失败')
        }
      }
    })
  }
}

document.addEventListener('click', (e) => {
  if (state.showAvatarMenu && !e.target?.closest?.('#rail-pop-menu') && !e.target?.closest?.('#rail-avatar')) {
    state.showAvatarMenu = false
    render()
  }
})

document.addEventListener('keydown', (e) => {
  if (!currentAccount() || state.locked) return
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    openSearchModal()
    return
  }
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'l') {
    e.preventDefault()
    triggerPinLockFlow()
    return
  }
  if ((e.ctrlKey || e.metaKey) && e.key === '/') {
    e.preventDefault()
    openShortcutsModal()
    return
  }
  if (e.key === 'Escape') {
    const lb = document.getElementById('och-lightbox')
    if (lb) return
    const modal = document.getElementById('modal-root')
    if (modal && !modal.classList.contains('hidden')) {
      closeModal()
      return
    }
    let changed = false
    if (state.showEmojiPicker) { state.showEmojiPicker = false; changed = true }
    if (state.showQuickReply) { state.showQuickReply = false; changed = true }
    if (state.mentionQuery !== null) { state.mentionQuery = null; changed = true }
    if (state.quotingMessage) { state.quotingMessage = null; changed = true }
    if (state.showAvatarMenu) { state.showAvatarMenu = false; changed = true }
    if (state.showChatDrawer) { state.showChatDrawer = false; changed = true }
    if (changed) renderPreservingFocus()
  }
})

window.addEventListener('resize', () => {
  syncMobileChatClass()
})

async function bootstrap() {
  try {
    state.metadata = await desktopApi.getMetadata()
  } catch {
    state.metadata = null
  }
  applyServerClientConfig()
  if (currentAccount()) {
    await loadInitialWorkspace()
  }
  render()
}

bootstrap()
