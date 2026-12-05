import { desktopApi } from '/console/app/api.js'

const ACCOUNTS_KEY = 'openchat.desktop.accounts.v1'
const ACTIVE_KEY = 'openchat.desktop.active_id'
const THEME_KEY = 'openchat.desktop.theme'

const state = {
  metadata: null,
  accounts: loadAccounts(),
  activeAccountId: localStorage.getItem(ACTIVE_KEY) || '',
  theme: localStorage.getItem(THEME_KEY) || 'light',
  authTab: 'login',
  nav: 'chats',
  conversations: [],
  selectedConvId: '',
  messages: [],
  relations: [],
  relationRequests: [],
  groups: [],
  selectedGroupId: '',
  groupMembers: [],
  moments: [],
  likedMoments: {},
  momentComments: {},
  blocks: [],
  profile: null,
  accountStatus: null,
  lastSentRequest: null,
  momentUploadIds: [],
  mediaUrls: {},
  pollTimer: null,
  busy: false,
}

applyTheme(state.theme)

function loadAccounts() {
  try {
    const raw = localStorage.getItem(ACCOUNTS_KEY)
    const list = raw ? JSON.parse(raw) : []
    return Array.isArray(list) ? list : []
  } catch {
    return []
  }
}

function saveAccounts() {
  localStorage.setItem(ACCOUNTS_KEY, JSON.stringify(state.accounts))
  if (state.activeAccountId) {
    localStorage.setItem(ACTIVE_KEY, state.activeAccountId)
  } else {
    localStorage.removeItem(ACTIVE_KEY)
  }
}

function currentAccount() {
  return state.accounts.find((a) => a.account_id === state.activeAccountId) || null
}

function upsertAccount(entry) {
  const idx = state.accounts.findIndex((a) => a.account_id === entry.account_id)
  if (idx >= 0) {
    state.accounts[idx] = { ...state.accounts[idx], ...entry }
  } else {
    state.accounts.unshift(entry)
  }
  state.activeAccountId = entry.account_id
  saveAccounts()
}

function applyTheme(theme) {
  state.theme = theme === 'dark' ? 'dark' : 'light'
  localStorage.setItem(THEME_KEY, state.theme)
  if (state.theme === 'dark') {
    document.documentElement.dataset.theme = 'dark'
  } else {
    delete document.documentElement.dataset.theme
  }
}

function escapeHtml(value) {
  return String(value ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function showToast(msg, kind = 'info') {
  const el = document.getElementById('toast')
  if (!el) return
  el.textContent = msg
  el.className = `toast ${kind}`
  clearTimeout(el._timer)
  el._timer = setTimeout(() => {
    el.className = 'toast hidden'
  }, 3200)
}

function resetSessionWorkspaceState() {
  state.conversations = []
  state.selectedConvId = ''
  state.messages = []
  state.relations = []
  state.relationRequests = []
  state.groups = []
  state.selectedGroupId = ''
  state.groupMembers = []
  state.moments = []
  state.likedMoments = {}
  state.momentComments = {}
  state.blocks = []
  state.profile = null
  state.accountStatus = null
  state.lastSentRequest = null
  state.momentUploadIds = []
}

function handleError(err, fallback = '操作失败') {
  const msg = err?.message || fallback
  showToast(err?.code ? `[${err.code}] ${msg}` : msg, 'error')
  if (err && (err.code === 'OCH-2001' || err.code === 'OCH-2002' || err.code === 'OCH-2003' || err.code === 'OCH-2004')) {
    const acc = currentAccount()
    if (acc) {
      state.accounts = state.accounts.filter((a) => a.account_id !== acc.account_id)
      state.activeAccountId = state.accounts[0]?.account_id || ''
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
    return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
  } catch {
    return iso.slice(11, 16)
  }
}

function displayNameForAccount(accountId) {
  if (!accountId) return '未知'
  const acc = currentAccount()
  if (acc && acc.account_id === accountId) return state.profile?.display_name || acc.display_name || '我'
  const rel = state.relations.find((r) => r.other_account_id === accountId)
  if (rel) return rel.remark || rel.other_display_name || accountId.slice(0, 8)
  return accountId.slice(0, 8)
}

function conversationTitle(conv) {
  if (!conv) return '会话'
  if (conv.type === 'group') {
    const grp = state.groups.find((g) => g.conversation_id === conv.conversation_id)
    return grp ? `群聊 · ${grp.name}` : `群聊 (${conv.conversation_id.slice(0, 8)})`
  }
  return displayNameForAccount(conv.counterpart_account_id)
}

function closeModal() {
  const root = document.getElementById('modal-root')
  if (root) {
    root.className = 'modal-backdrop hidden'
    root.innerHTML = ''
  }
}

function openModal(html, bindFn) {
  const root = document.getElementById('modal-root')
  if (!root) return
  root.innerHTML = `<div class="modal-card">${html}</div>`
  root.className = 'modal-backdrop'
  root.onclick = (e) => {
    if (e.target === root) closeModal()
  }
  if (bindFn) bindFn(root)
}

async function ensureMediaUrl(mediaId) {
  if (!mediaId) return null
  if (state.mediaUrls[mediaId]) return state.mediaUrls[mediaId]
  const acc = currentAccount()
  if (!acc) return null
  try {
    const url = await desktopApi.fetchMediaBlobUrl(acc.access_token, mediaId)
    state.mediaUrls[mediaId] = url
    return url
  } catch {
    return null
  }
}

function hydrateImages() {
  document.querySelectorAll('img[data-media-id]').forEach(async (img) => {
    const id = img.getAttribute('data-media-id')
    if (!id || img.getAttribute('src')) return
    const url = await ensureMediaUrl(id)
    if (url) {
      img.setAttribute('src', url)
      img.onclick = () => {
        openModal(`<img class="preview-full" src="${url}" alt="图片预览" /><div style="text-align:right;margin-top:12px;"><button class="btn" id="m-close">关闭</button></div>`, (root) => {
          root.querySelector('#m-close').onclick = closeModal
        })
      }
    }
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
    if (!acc) return
    try {
      const [convPage, reqPage] = await Promise.all([
        desktopApi.listConversations(acc.access_token),
        desktopApi.listRelationRequests(acc.access_token),
      ])
      const prevReqs = state.relationRequests
      const nextReqs = reqPage?.items || []
      const reqSig = (list) => list.map((r) => `${r.request_id}:${r.status}`).join('|')
      const reqChanged = reqSig(nextReqs) !== reqSig(prevReqs)
      state.relationRequests = nextReqs

      const prevUnread = state.conversations.reduce((sum, c) => sum + (c.unread_count || 0), 0)
      state.conversations = convPage?.items || []
      const nextUnread = state.conversations.reduce((sum, c) => sum + (c.unread_count || 0), 0)

      if (state.nav === 'chats' && state.selectedConvId) {
        const msgPage = await desktopApi.getConversationMessages(acc.access_token, state.selectedConvId)
        const nextMsgs = [...(msgPage?.items || [])].sort((a, b) => (a.server_seq ?? 0) - (b.server_seq ?? 0))
        const sig = (list) => list.map((x) => `${x.message_id}:${x.status}`).join('|')
        if (sig(nextMsgs) !== sig(state.messages)) {
          state.messages = nextMsgs
          const activeConv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
          if (activeConv && activeConv.last_seq > activeConv.read_position) {
            desktopApi.markRead(acc.access_token, activeConv.conversation_id, activeConv.last_seq).catch(() => {})
          }
          render()
          return
        }
      }

      if (reqChanged) {
        if (state.nav === 'contacts') {
          const relList = await desktopApi.listRelations(acc.access_token)
          state.relations = relList?.items || []
        }
        render()
      } else if (nextUnread !== prevUnread) {
        render()
      }
    } catch {
      // ignore transient background poll errors
    }
  }, 3500)
}

async function loadInitialWorkspace() {
  const acc = currentAccount()
  if (!acc) return
  try {
    const [profile, status, relList, reqPage, convPage, groupPage] = await Promise.all([
      desktopApi.getProfile(acc.access_token),
      desktopApi.getAccountStatus(acc.access_token),
      desktopApi.listRelations(acc.access_token),
      desktopApi.listRelationRequests(acc.access_token),
      desktopApi.listConversations(acc.access_token),
      desktopApi.listGroups(acc.access_token),
    ])
    state.profile = profile
    state.accountStatus = status
    state.relations = relList?.items || []
    state.relationRequests = reqPage?.items || []
    state.conversations = convPage?.items || []
    state.groups = groupPage?.items || []
    if (profile?.display_name) {
      acc.display_name = profile.display_name
      saveAccounts()
    }
    if (!state.selectedConvId && state.conversations.length > 0) {
      await selectConversation(state.conversations[0].conversation_id, false)
    }
    startPolling()
  } catch (err) {
    handleError(err, '加载账号数据失败')
  }
}

async function selectConversation(conversationId, doRender = true) {
  const acc = currentAccount()
  if (!acc) return
  state.selectedConvId = conversationId
  try {
    const page = await desktopApi.getConversationMessages(acc.access_token, conversationId)
    state.messages = [...(page?.items || [])].sort((a, b) => (a.server_seq ?? 0) - (b.server_seq ?? 0))
    const conv = state.conversations.find((c) => c.conversation_id === conversationId)
    if (conv && conv.last_seq > conv.read_position) {
      await desktopApi.markRead(acc.access_token, conversationId, conv.last_seq).catch(() => {})
      conv.unread_count = 0
      conv.read_position = conv.last_seq
    }
  } catch (err) {
    handleError(err, '读取消息历史失败')
  }
  if (doRender) render()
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
    } else if (nav === 'contacts') {
      const [relList, reqPage] = await Promise.all([
        desktopApi.listRelations(acc.access_token),
        desktopApi.listRelationRequests(acc.access_token),
      ])
      state.relations = relList?.items || []
      state.relationRequests = reqPage?.items || []
    } else if (nav === 'groups') {
      const groupPage = await desktopApi.listGroups(acc.access_token)
      state.groups = groupPage?.items || []
      if (state.selectedGroupId) {
        const memPage = await desktopApi.getGroupMembers(acc.access_token, state.selectedGroupId)
        state.groupMembers = memPage?.items || []
      }
    } else if (nav === 'moments') {
      const momPage = await desktopApi.listMoments(acc.access_token)
      state.moments = momPage?.items || []
    } else if (nav === 'settings') {
      const [profile, status, blkPage] = await Promise.all([
        desktopApi.getProfile(acc.access_token),
        desktopApi.getAccountStatus(acc.access_token),
        desktopApi.listBlocks(acc.access_token),
      ])
      state.profile = profile
      state.accountStatus = status
      state.blocks = blkPage?.items || []
    }
  } catch (err) {
    handleError(err, '刷新数据失败')
  }
  render()
}

function renderAuthScreen() {
  const meta = state.metadata
  const savedHtml = state.accounts.length > 0 ? `
    <div style="margin-bottom:16px;">
      <div style="font-size:12px;color:var(--text-secondary);margin-bottom:6px;font-weight:600;">已保存的本机账号（点击直接进入）：</div>
      <div class="row-flex">
        ${state.accounts.map((a) => `
          <button class="btn btn-sm saved-acc-btn" data-acc-id="${escapeHtml(a.account_id)}">
            ${escapeHtml(a.display_name || a.username)} (@${escapeHtml(a.username)})
          </button>
        `).join('')}
      </div>
    </div>
  ` : ''

  return `
    <div class="auth-shell">
      <div class="auth-card">
        <div class="brand-head">
          <img src="/console/app/icon.svg" alt="openchat" />
          <div>
            <h1 class="brand-title">星语 openchat 桌面端</h1>
            <p class="brand-sub">本地自托管 · 真人 / Agent 协同社交工作台</p>
          </div>
        </div>

        <div class="server-pill">
          <span>服务器：<strong>${escapeHtml(meta?.display_name || '本机服务端')}</strong></span>
          <a href="/console/" target="_blank" rel="noopener" style="color:var(--accent);text-decoration:none;font-weight:600;">管理审核台 →</a>
        </div>

        ${savedHtml}

        <div class="tabs">
          <button class="tab-btn ${state.authTab === 'login' ? 'active' : ''}" id="tab-login">账号登录</button>
          <button class="tab-btn ${state.authTab === 'register' ? 'active' : ''}" id="tab-register">注册新账号</button>
        </div>

        <form id="auth-form">
          ${state.authTab === 'register' ? `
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
            <label for="f-pass">登录口令${state.authTab === 'register' ? '（至少 8 位）' : ''}</label>
            <input id="f-pass" type="password" placeholder="请输入密码" required />
          </div>
          <button id="btn-auth-submit" type="submit" class="btn btn-primary btn-block">
            ${state.authTab === 'register' ? '注册并进入桌面端' : '立即登录'}
          </button>
        </form>
      </div>
    </div>
  `
}

function renderChatListPane() {
  const items = state.conversations
  return `
    <div class="list-pane">
      <div class="pane-header">
        <h2 class="pane-title">消息会话</h2>
        <button class="btn btn-primary btn-sm" id="btn-new-dm">+ 私聊</button>
      </div>
      <div class="scroll-list">
        ${items.length === 0 ? `<div class="empty-state" style="padding:24px;">暂无会话<br/><span style="font-size:12px;">点击右上角「+ 私聊」或在通讯录中选择好友开始聊天</span></div>` : items.map((c) => `
          <div class="list-item conv-item ${c.conversation_id === state.selectedConvId ? 'active' : ''}" data-conv-id="${escapeHtml(c.conversation_id)}">
            <div class="item-top">
              <span class="item-name">${escapeHtml(conversationTitle(c))}</span>
              ${c.unread_count > 0 ? `<span class="badge">${c.unread_count}</span>` : `<span style="font-size:11px;color:var(--text-muted);">${formatTime(c.last_message_at)}</span>`}
            </div>
            <div class="item-sub">${escapeHtml(c.last_message_content || '暂无消息')}</div>
          </div>
        `).join('')}
      </div>
    </div>
  `
}

function renderChatMainPane() {
  const acc = currentAccount()
  const conv = state.conversations.find((c) => c.conversation_id === state.selectedConvId)
  if (!conv) {
    return `<div class="main-pane"><div class="empty-state"><h3>选择一个会话开始聊天</h3><p>或先前往「通讯录」添加好友，再点击「发起私聊」。</p></div></div>`
  }

  return `
    <div class="main-pane">
      <div class="pane-header">
        <div>
          <div class="pane-title">${escapeHtml(conversationTitle(conv))}</div>
          <div style="font-size:11px;color:var(--text-muted);">会话 ID: ${escapeHtml(conv.conversation_id)}</div>
        </div>
        <button class="btn btn-sm" id="btn-refresh-chat">刷新</button>
      </div>
      <div class="chat-messages" id="chat-scroll">
        ${state.messages.map((m) => {
          const mine = m.sender_account_id === acc?.account_id
          const recalled = m.status === 'recalled'
          const mediaHtml = m.media && !recalled && m.media.media_type === 'image'
            ? `<img class="chat-img" data-media-id="${escapeHtml(m.media.media_id)}" alt="图片消息" />`
            : (m.media && !recalled ? `<div style="font-size:12px;opacity:0.85;">[媒体消息 ${escapeHtml(m.media.media_type)}]</div>` : '')
          return `
            <div class="msg-row ${mine ? 'mine' : 'theirs'}">
              <div class="msg-meta">${escapeHtml(displayNameForAccount(m.sender_account_id))} · ${formatTime(m.created_at)}</div>
              <div class="msg-bubble ${recalled ? 'recalled' : ''}">
                ${escapeHtml(m.content || (recalled ? '已撤回' : ''))}
                ${mediaHtml}
              </div>
              <div class="msg-actions">
                ${mine && !recalled ? `<button class="link-btn btn-recall" data-msg-id="${escapeHtml(m.message_id)}">撤回</button>` : ''}
                <button class="link-btn btn-del-self" data-msg-id="${escapeHtml(m.message_id)}">删记录</button>
              </div>
            </div>
          `
        }).join('')}
      </div>
      <div class="composer-box">
        <div class="composer-toolbar">
          <input type="file" id="chat-image-input" accept="image/jpeg,image/png,image/webp" class="hidden" />
          <button class="btn btn-sm" id="btn-send-image">发送图片</button>
          <span style="font-size:12px;color:var(--text-muted);">Enter 发送 · Shift+Enter 换行</span>
        </div>
        <div class="composer-input-row">
          <textarea id="chat-input" placeholder="输入消息内容…"></textarea>
          <button class="btn btn-primary" id="btn-send-msg">发送</button>
        </div>
      </div>
    </div>
  `
}

function renderContactsView() {
  const acc = currentAccount()
  const myId = acc?.account_id || ''
  const incoming = state.relationRequests.filter((r) => r.recipient_account_id === myId)
  const outgoing = state.relationRequests.filter((r) => r.requester_account_id === myId)
  return `
    <div class="page-scroll">
      <div class="page-container">
        <div class="card">
          <div class="card-title">
            <span>我的身份名片</span>
            <button class="btn btn-sm" id="btn-copy-my-id">复制账号 ID</button>
          </div>
          <div class="row-flex">
            <span>昵称：<strong>${escapeHtml(state.profile?.display_name || acc?.display_name || '')}</strong></span>
            <span>账号 ID：<code class="mono">${escapeHtml(myId)}</code></span>
          </div>
        </div>

        <div class="card">
          <div class="card-title">
            <span>收到的好友申请（${incoming.length}）</span>
            <button class="btn btn-sm" id="btn-refresh-requests">刷新申请</button>
          </div>
          ${incoming.length === 0 ? `<div style="color:var(--text-muted);">暂无待处理的他人好友申请。</div>` : incoming.map((r) => `
            <div class="row-between">
              <div>
                <div>
                  <strong>${escapeHtml(r.requester_display_name || r.requester_account_id.slice(0, 8))}</strong>
                  <span style="font-size:12px;color:var(--text-muted);margin-left:8px;">${formatTime(r.created_at)}</span>
                </div>
                ${r.message ? `<div style="font-size:13px;color:var(--text-secondary);margin-top:3px;">附言：${escapeHtml(r.message)}</div>` : ''}
                <div style="font-size:11px;color:var(--text-muted);margin-top:2px;">对方 ID: <code class="mono">${escapeHtml(r.requester_account_id)}</code></div>
              </div>
              <button class="btn btn-primary btn-sm btn-quick-accept-req" data-req-id="${escapeHtml(r.request_id)}">同意</button>
            </div>
          `).join('')}
        </div>

        <div class="card">
          <div class="card-title">添加好友</div>
          <div class="row-flex">
            <div style="flex:2;min-width:220px;">
              <input id="rel-target-id" type="text" placeholder="输入对方账号 ID (UUID)" />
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
              ${outgoing.map((r) => `
                <div class="row-between" style="padding:6px 0;">
                  <span>发送给：<strong>${escapeHtml(r.recipient_display_name || r.recipient_account_id.slice(0, 8))}</strong> <code class="mono">${escapeHtml(r.recipient_account_id)}</code></span>
                  <span style="font-size:12px;color:var(--text-muted);">${formatTime(r.created_at)} · 等待对方同意</span>
                </div>
              `).join('')}
            </div>
          ` : ''}
        </div>

        <div class="card">
          <div class="card-title">
            <span>我的好友（${state.relations.length}）</span>
            <button class="btn btn-sm" id="btn-refresh-contacts">刷新列表</button>
          </div>
          ${state.relations.length === 0 ? `<div style="color:var(--text-muted);">暂无已建立的好友关系。</div>` : state.relations.map((r) => `
            <div class="row-between">
              <div>
                <div><strong>${escapeHtml(r.remark || r.other_display_name || '联系人')}</strong></div>
                <div style="font-size:12px;color:var(--text-muted);margin-top:2px;">ID: <code class="mono">${escapeHtml(r.other_account_id)}</code></div>
              </div>
              <div class="row-flex">
                <button class="btn btn-primary btn-sm btn-dm-friend" data-peer-id="${escapeHtml(r.other_account_id)}">发消息</button>
                <button class="btn btn-danger btn-sm btn-block-peer" data-peer-id="${escapeHtml(r.other_account_id)}">屏蔽</button>
              </div>
            </div>
          `).join('')}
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
  const selectedGroup = state.groups.find((g) => g.conversation_id === state.selectedGroupId)
  return `
    <div class="page-scroll">
      <div class="page-container">
        <div class="card">
          <div class="card-title">创建新群聊</div>
          <div class="row-flex">
            <div style="flex:2;min-width:200px;">
              <input id="grp-name" type="text" placeholder="群名称，例如：项目协作群" />
            </div>
            <div style="flex:2;min-width:220px;">
              <input id="grp-members" type="text" placeholder="初始成员 ID（多个用逗号分隔，可留空）" />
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
              <div>
                <div><strong>${escapeHtml(g.name)}</strong> <span style="font-size:12px;color:var(--text-muted);">(${g.active_member_count} 人)</span></div>
                <div style="font-size:12px;color:var(--text-muted);margin-top:2px;">群 ID: <code class="mono">${escapeHtml(g.conversation_id)}</code></div>
              </div>
              <div class="row-flex">
                <button class="btn btn-primary btn-sm btn-open-group-chat" data-grp-id="${escapeHtml(g.conversation_id)}">进入群聊</button>
                <button class="btn btn-sm btn-inspect-group" data-grp-id="${escapeHtml(g.conversation_id)}">成员与邀请</button>
              </div>
            </div>
          `).join('')}
        </div>

        ${selectedGroup ? `
          <div class="card">
            <div class="card-title">
              <span>群管理：${escapeHtml(selectedGroup.name)}</span>
              <button class="btn btn-danger btn-sm" id="btn-leave-group">退出该群</button>
            </div>
            <div class="row-flex" style="margin-bottom:12px;">
              <div style="flex:1;min-width:220px;">
                <input id="grp-invite-acc" type="text" placeholder="邀请入群的账号 ID" />
              </div>
              <button class="btn btn-primary btn-sm" id="btn-invite-group">发送群邀请</button>
            </div>
            <div>
              ${state.groupMembers.map((m) => `
                <div class="row-between">
                  <span>${escapeHtml(displayNameForAccount(m.account_id))} (<code class="mono">${escapeHtml(m.account_id)}</code>)</span>
                  <span style="font-size:12px;color:var(--text-muted);">${escapeHtml(m.role)} · ${escapeHtml(m.status)}</span>
                </div>
              `).join('')}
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
          <div class="card-title">发布朋友圈动态</div>
          <div class="form-group">
            <textarea id="mom-content" rows="3" placeholder="分享新鲜事…"></textarea>
          </div>
          <div class="row-flex" style="justify-content:space-between;">
            <div class="row-flex">
              <input type="file" id="mom-image-input" accept="image/jpeg,image/png,image/webp" class="hidden" />
              <button class="btn btn-sm" id="btn-mom-add-img">添加配图（已选 ${state.momentUploadIds.length} 张）</button>
              <select id="mom-scope" style="width:auto;">
                <option value="all_contacts">全部好友可见</option>
                <option value="self_only">仅自己可见</option>
              </select>
            </div>
            <button class="btn btn-primary" id="btn-publish-moment">发布动态</button>
          </div>
        </div>

        <div class="card">
          <div class="card-title">
            <span>动态广场（${state.moments.length}）</span>
            <button class="btn btn-sm" id="btn-refresh-moments">刷新</button>
          </div>
          ${state.moments.length === 0 ? `<div style="color:var(--text-muted);">暂无可见动态。</div>` : state.moments.map((m) => {
            const isAuthor = m.author_account_id === acc?.account_id
            const liked = !!state.likedMoments[m.moment_id]
            const comments = state.momentComments[m.moment_id] || []
            return `
              <div class="card" style="margin-bottom:12px;background:var(--bg-panel);">
                <div class="item-top" style="margin-bottom:8px;">
                  <div>
                    <strong>${escapeHtml(displayNameForAccount(m.author_account_id))}</strong>
                    <span style="font-size:12px;color:var(--text-muted);margin-left:8px;">${formatTime(m.created_at)} · ${m.audience_scope === 'self_only' ? '仅自己' : '联系人'}</span>
                  </div>
                  ${isAuthor ? `<button class="btn btn-danger btn-sm btn-del-moment" data-mom-id="${escapeHtml(m.moment_id)}">删除</button>` : ''}
                </div>
                <div style="white-space:pre-wrap;line-height:1.55;">${escapeHtml(m.content)}</div>
                ${Array.isArray(m.media) && m.media.length > 0 ? `
                  <div class="moment-media-grid">
                    ${m.media.map((mm) => `<img data-media-id="${escapeHtml(mm.media_id)}" alt="动态配图" />`).join('')}
                  </div>
                ` : ''}
                <div class="row-flex" style="margin-top:10px;">
                  <button class="btn btn-sm btn-toggle-like" data-mom-id="${escapeHtml(m.moment_id)}">
                    ${liked ? '已赞（取消）' : '点赞'}
                  </button>
                  <div style="flex:1;min-width:180px;">
                    <input type="text" class="mom-comment-input" data-mom-id="${escapeHtml(m.moment_id)}" placeholder="写评论…" />
                  </div>
                  <button class="btn btn-primary btn-sm btn-send-comment" data-mom-id="${escapeHtml(m.moment_id)}">评论</button>
                </div>
                ${comments.length > 0 ? `
                  <div class="comment-list">
                    ${comments.map((cm) => `
                      <div class="row-between" style="padding:4px 0;">
                        <span><strong>${escapeHtml(displayNameForAccount(cm.author_account_id))}</strong>：${escapeHtml(cm.content)}</span>
                        ${cm.author_account_id === acc?.account_id ? `<button class="link-btn btn-del-comment" data-mom-id="${escapeHtml(m.moment_id)}" data-cmt-id="${escapeHtml(cm.comment_id)}">删</button>` : ''}
                      </div>
                    `).join('')}
                  </div>
                ` : ''}
              </div>
            `
          }).join('')}
        </div>
      </div>
    </div>
  `
}

function renderSettingsView() {
  const acc = currentAccount()
  const p = state.profile || {}
  const st = state.accountStatus?.status || 'online'
  return `
    <div class="page-scroll">
      <div class="page-container">
        <div class="card">
          <div class="card-title">个人资料</div>
          <div class="form-group">
            <label for="prof-name">昵称</label>
            <input id="prof-name" type="text" value="${escapeHtml(p.display_name || acc?.display_name || '')}" />
          </div>
          <div class="form-group">
            <label for="prof-sig">个性签名</label>
            <input id="prof-sig" type="text" value="${escapeHtml(p.signature || '')}" placeholder="一句话介绍自己" />
          </div>
          <div class="form-group">
            <label for="prof-bio">个人简介</label>
            <textarea id="prof-bio" rows="2" placeholder="更多说明…">${escapeHtml(p.bio || '')}</textarea>
          </div>
          <button class="btn btn-primary" id="btn-save-profile">保存资料</button>
        </div>

        <div class="card">
          <div class="card-title">在线状态与外观</div>
          <div class="row-flex" style="margin-bottom:12px;">
            <span>当前状态：</span>
            <select id="status-select" style="width:auto;">
              <option value="online" ${st === 'online' ? 'selected' : ''}>在线 (online)</option>
              <option value="invisible" ${st === 'invisible' ? 'selected' : ''}>隐身 (invisible)</option>
              <option value="offline" ${st === 'offline' ? 'selected' : ''}>离线 (offline)</option>
            </select>
            <button class="btn btn-sm" id="btn-update-status">应用状态</button>
          </div>
          <div class="row-flex">
            <span>界面主题：</span>
            <button class="btn btn-sm" id="btn-toggle-theme">${state.theme === 'dark' ? '切换为浅色主题' : '切换为深色主题'}</button>
            <a href="/console/" target="_blank" rel="noopener" class="btn btn-sm" style="text-decoration:none;">打开管理与审核控制台</a>
          </div>
        </div>

        <div class="card">
          <div class="card-title">账号管理与切换</div>
          <div class="row-flex" style="margin-bottom:12px;">
            ${state.accounts.map((a) => `
              <button class="btn btn-sm ${a.account_id === acc?.account_id ? 'btn-primary' : ''} btn-switch-acc" data-acc-id="${escapeHtml(a.account_id)}">
                ${escapeHtml(a.display_name || a.username)}
              </button>
            `).join('')}
            <button class="btn btn-sm" id="btn-add-another-acc">+ 添加/切换新账号</button>
            <button class="btn btn-danger btn-sm" id="btn-logout-acc">退出当前账号</button>
          </div>
        </div>

        <div class="card">
          <div class="card-title">屏蔽名单（${state.blocks.length}）</div>
          ${state.blocks.length === 0 ? `<div style="color:var(--text-muted);">未屏蔽任何账号。</div>` : state.blocks.map((b) => `
            <div class="row-between">
              <code class="mono">${escapeHtml(b.account_id)}</code>
              <button class="btn btn-sm btn-unblock" data-acc-id="${escapeHtml(b.account_id)}">解除屏蔽</button>
            </div>
          `).join('')}
        </div>
      </div>
    </div>
  `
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
  if (state.nav === 'chats') {
    area.innerHTML = renderChatListPane() + renderChatMainPane()
  } else if (state.nav === 'contacts') {
    area.innerHTML = renderContactsView()
  } else if (state.nav === 'groups') {
    area.innerHTML = renderGroupsView()
  } else if (state.nav === 'moments') {
    area.innerHTML = renderMomentsView()
  } else if (state.nav === 'settings') {
    area.innerHTML = renderSettingsView()
  }
  bindWorkspaceEvents()
  hydrateImages()
  const scrollBox = document.getElementById('chat-scroll')
  if (scrollBox) scrollBox.scrollTop = scrollBox.scrollHeight
}

function render() {
  const root = document.getElementById('app')
  const acc = currentAccount()
  if (!acc) {
    root.innerHTML = renderAuthScreen()
    bindAuthEvents()
    return
  }
  const unreadTotal = state.conversations.reduce((sum, c) => sum + (c.unread_count || 0), 0)
  const pendingIncomingCount = state.relationRequests.filter((r) => r.recipient_account_id === acc.account_id).length
  const initial = (state.profile?.display_name || acc.display_name || acc.username || 'O').slice(0, 1).toUpperCase()
  root.innerHTML = `
    <div class="desktop-shell">
      <nav class="nav-rail">
        <div class="rail-avatar" id="rail-avatar" title="${escapeHtml(acc.username)}">${escapeHtml(initial)}</div>
        <button class="rail-btn ${state.nav === 'chats' ? 'active' : ''}" data-nav="chats">
          <span>💬</span><span>消息</span>
          ${unreadTotal > 0 ? `<span class="rail-badge">${unreadTotal}</span>` : ''}
        </button>
        <button class="rail-btn ${state.nav === 'contacts' ? 'active' : ''}" data-nav="contacts">
          <span>👥</span><span>通讯录</span>
          ${pendingIncomingCount > 0 ? `<span class="rail-badge">${pendingIncomingCount}</span>` : ''}
        </button>
        <button class="rail-btn ${state.nav === 'groups' ? 'active' : ''}" data-nav="groups">
          <span>🏘️</span><span>群聊</span>
        </button>
        <button class="rail-btn ${state.nav === 'moments' ? 'active' : ''}" data-nav="moments">
          <span>✨</span><span>朋友圈</span>
        </button>
        <div class="rail-spacer"></div>
        <button class="rail-btn ${state.nav === 'settings' ? 'active' : ''}" data-nav="settings">
          <span>⚙️</span><span>设置</span>
        </button>
      </nav>
      <main id="content-area" class="content-area"></main>
    </div>
  `
  document.getElementById('rail-avatar').onclick = () => {
    state.nav = 'settings'
    refreshNavData('settings')
  }
  document.querySelectorAll('.rail-btn').forEach((btn) => {
    btn.onclick = () => {
      const target = btn.getAttribute('data-nav')
      state.nav = target
      refreshNavData(target)
    }
  })
  renderMainWorkspace()
}

function bindAuthEvents() {
  document.getElementById('tab-login').onclick = () => {
    state.authTab = 'login'
    render()
  }
  document.getElementById('tab-register').onclick = () => {
    state.authTab = 'register'
    render()
  }
  document.querySelectorAll('.saved-acc-btn').forEach((btn) => {
    btn.onclick = async () => {
      state.activeAccountId = btn.getAttribute('data-acc-id')
      saveAccounts()
      state.selectedConvId = ''
      state.messages = []
      await loadInitialWorkspace()
      render()
    }
  })
  document.getElementById('auth-form').onsubmit = async (e) => {
    e.preventDefault()
    const submitBtn = document.getElementById('btn-auth-submit')
    const username = document.getElementById('f-user').value.trim()
    const password = document.getElementById('f-pass').value
    const displayName = state.authTab === 'register' ? document.getElementById('f-display').value.trim() : ''
    if (!username || !password) return
    if (state.authTab === 'register' && password.length < 8) {
      showToast('注册口令至少需要 8 位字符', 'error')
      return
    }
    submitBtn.disabled = true
    try {
      if (state.authTab === 'register') {
        const reg = await desktopApi.register({ displayName, username, password })
        let sess = reg.device_session
        if (!sess) {
          sess = await desktopApi.login({ username, password })
        }
        upsertAccount({
          account_id: reg.account_id,
          username,
          display_name: reg.display_name || displayName,
          access_token: sess.access_token,
          refresh_token: sess.refresh_token,
        })
        showToast('注册成功，欢迎使用！', 'success')
      } else {
        const sess = await desktopApi.login({ username, password })
        upsertAccount({
          account_id: sess.account_id,
          username,
          display_name: username,
          access_token: sess.access_token,
          refresh_token: sess.refresh_token,
        })
        showToast('登录成功', 'success')
      }
      state.selectedConvId = ''
      state.messages = []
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

function bindWorkspaceEvents() {
  const acc = currentAccount()
  if (!acc) return

  if (state.nav === 'chats') {
    const newDm = document.getElementById('btn-new-dm')
    if (newDm) newDm.onclick = () => openStartDirectModal()
    document.querySelectorAll('.conv-item').forEach((el) => {
      el.onclick = () => selectConversation(el.getAttribute('data-conv-id'))
    })
    const refreshBtn = document.getElementById('btn-refresh-chat')
    if (refreshBtn) refreshBtn.onclick = () => refreshNavData('chats')

    const sendBtn = document.getElementById('btn-send-msg')
    const inputEl = document.getElementById('chat-input')
    const doSendText = async () => {
      const text = inputEl.value.trim()
      if (!text || !state.selectedConvId) return
      sendBtn.disabled = true
      try {
        await desktopApi.sendConversationMessage(acc.access_token, state.selectedConvId, { content: text })
        inputEl.value = ''
        await selectConversation(state.selectedConvId)
      } catch (err) {
        handleError(err, '发送失败')
      } finally {
        sendBtn.disabled = false
      }
    }
    if (sendBtn) sendBtn.onclick = doSendText
    if (inputEl) {
      inputEl.onkeydown = (e) => {
        if (e.key === 'Enter' && !e.shiftKey) {
          e.preventDefault()
          doSendText()
        }
      }
    }

    const imgBtn = document.getElementById('btn-send-image')
    const imgInput = document.getElementById('chat-image-input')
    if (imgBtn && imgInput) {
      imgBtn.onclick = () => imgInput.click()
      imgInput.onchange = async () => {
        const file = imgInput.files?.[0]
        imgInput.value = ''
        if (!file || !state.selectedConvId) return
        try {
          showToast('正在上传图片…', 'info')
          const uploaded = await desktopApi.uploadImage(acc.access_token, file)
          await desktopApi.sendConversationMessage(acc.access_token, state.selectedConvId, { mediaId: uploaded.media_id })
          await selectConversation(state.selectedConvId)
          showToast('图片发送成功', 'success')
        } catch (err) {
          handleError(err, '发送图片失败')
        }
      }
    }

    document.querySelectorAll('.btn-recall').forEach((btn) => {
      btn.onclick = async () => {
        try {
          await desktopApi.recallMessage(acc.access_token, btn.getAttribute('data-msg-id'))
          await selectConversation(state.selectedConvId)
          showToast('消息已撤回', 'success')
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
  }

  if (state.nav === 'contacts') {
    document.getElementById('btn-copy-my-id').onclick = () => copyText(acc.account_id, '我的账号 ID')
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
      btn.onclick = () => openStartDirectModal(btn.getAttribute('data-peer-id'))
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
      const memberIds = membersRaw ? membersRaw.split(',').map((s) => s.trim()).filter(Boolean) : []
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
    const inviteBtn = document.getElementById('btn-invite-group')
    if (inviteBtn) {
      inviteBtn.onclick = async () => {
        const peerId = document.getElementById('grp-invite-acc').value.trim()
        if (!peerId) return showToast('请输入受邀账号 ID', 'error')
        try {
          await desktopApi.inviteGroupMember(acc.access_token, state.selectedGroupId, peerId)
          document.getElementById('grp-invite-acc').value = ''
          showToast('群邀请已发送', 'success')
        } catch (err) {
          handleError(err, '邀请成员失败')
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
      const content = document.getElementById('mom-content').value.trim()
      const scope = document.getElementById('mom-scope').value
      if (!content && state.momentUploadIds.length === 0) {
        return showToast('请输入动态文字或添加图片', 'error')
      }
      try {
        await desktopApi.publishMoment(acc.access_token, {
          content: content || '[图片动态]',
          mediaIds: [...state.momentUploadIds],
          scope,
        })
        state.momentUploadIds = []
        document.getElementById('mom-content').value = ''
        showToast('动态发布成功', 'success')
        await refreshNavData('moments')
      } catch (err) {
        handleError(err, '发布动态失败')
      }
    }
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
        const currentlyLiked = !!state.likedMoments[mid]
        try {
          if (currentlyLiked) {
            await desktopApi.unlikeMoment(acc.access_token, mid)
            state.likedMoments[mid] = false
            showToast('已取消点赞', 'info')
          } else {
            try {
              await desktopApi.likeMoment(acc.access_token, mid)
              state.likedMoments[mid] = true
              showToast('点赞成功', 'success')
            } catch (err) {
              if (err?.code === 'OCH-4001') {
                state.likedMoments[mid] = true
                showToast('你已赞过该动态', 'info')
              } else {
                throw err
              }
            }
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
          const cm = await desktopApi.commentMoment(acc.access_token, { momentId: mid, content: text })
          if (!state.momentComments[mid]) state.momentComments[mid] = []
          state.momentComments[mid].push(cm)
          input.value = ''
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
          state.momentComments[mid] = (state.momentComments[mid] || []).filter((c) => c.comment_id !== cid)
          showToast('评论已删除', 'success')
          render()
        } catch (err) {
          handleError(err, '删除评论失败')
        }
      }
    })
  }

  if (state.nav === 'settings') {
    document.getElementById('btn-save-profile').onclick = async () => {
      const displayName = document.getElementById('prof-name').value.trim()
      const signature = document.getElementById('prof-sig').value.trim()
      const bio = document.getElementById('prof-bio').value.trim()
      try {
        const updated = await desktopApi.updateProfile(acc.access_token, {
          displayName,
          signature,
          bio,
          expectedRowVersion: state.profile?.row_version ?? null,
        })
        state.profile = updated
        if (updated?.display_name) {
          acc.display_name = updated.display_name
          saveAccounts()
        }
        showToast('资料已保存', 'success')
        render()
      } catch (err) {
        handleError(err, '保存资料失败')
      }
    }
    document.getElementById('btn-update-status').onclick = async () => {
      const next = document.getElementById('status-select').value
      try {
        state.accountStatus = await desktopApi.updateAccountStatus(acc.access_token, next)
        showToast(`在线状态已切换为 ${next}`, 'success')
        render()
      } catch (err) {
        handleError(err, '切换状态失败')
      }
    }
    document.getElementById('btn-toggle-theme').onclick = () => {
      applyTheme(state.theme === 'dark' ? 'light' : 'dark')
      render()
    }
    document.querySelectorAll('.btn-switch-acc').forEach((btn) => {
      btn.onclick = async () => {
        const nextId = btn.getAttribute('data-acc-id')
        if (nextId === state.activeAccountId) return
        state.activeAccountId = nextId
        saveAccounts()
        resetSessionWorkspaceState()
        state.nav = 'chats'
        await loadInitialWorkspace()
        render()
      }
    })
    document.getElementById('btn-add-another-acc').onclick = () => {
      stopPolling()
      resetSessionWorkspaceState()
      state.authTab = 'login'
      state.activeAccountId = ''
      render()
    }
    document.getElementById('btn-logout-acc').onclick = () => {
      stopPolling()
      resetSessionWorkspaceState()
      state.authTab = 'login'
      state.accounts = state.accounts.filter((a) => a.account_id !== acc.account_id)
      state.activeAccountId = state.accounts[0]?.account_id || ''
      saveAccounts()
      render()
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

async function bootstrap() {
  try {
    state.metadata = await desktopApi.getMetadata()
  } catch {
    state.metadata = null
  }
  if (currentAccount()) {
    await loadInitialWorkspace()
  }
  render()
}

bootstrap()
