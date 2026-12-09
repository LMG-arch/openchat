// 星语桌面端体验辅助模块（借鉴桌面 IM 交互设计独立实现，零外链、全离线可用）

export const EMOJI_GROUPS = [
  {
    name: '常用',
    items: ['😀', '😄', '😁', '😂', '🤣', '😊', '😇', '🙂', '😉', '😍', '🥰', '😘', '😋', '😜', '🤗', '🤔'],
  },
  {
    name: '心情',
    items: ['😐', '😑', '🙄', '😏', '😴', '🥳', '😎', '🤩', '😳', '🥺', '😭', '😤', '😮', '😱', '🤯', '🤒'],
  },
  {
    name: '手势',
    items: ['👍', '👎', '👏', '🙌', '🤝', '🙏', '✌️', '👌', '💪', '❤️', '🧡', '💛', '💚', '💙', '💜', '✨'],
  },
  {
    name: '办公',
    items: ['🔥', '🎉', '🎊', '✅', '❌', '⚠️', '📌', '📝', '📎', '🔍', '💬', '📢', '⏰', '☕', '🚀', '💡'],
  },
]

const PREFS_PREFIX = 'openchat.desktop.prefs.v1.'

const DEFAULT_QUICK_REPLIES = [
  '好的，收到！',
  '稍等一下，我马上处理。',
  '已核对确认，没问题。',
  '辛苦了，谢谢！',
]

const DEFAULT_PREFS = {
  pinnedConvs: [],
  mutedConvs: [],
  chatDrafts: {},
  sendMode: 'enter',
  desktopNotify: false,
  soundEnabled: true,
  lockPinHash: null,
  fontSize: '',
  skin: '',
  listWidth: 292,
  recentEmojis: [],
  favoriteStickers: [],
  quickReplies: [...DEFAULT_QUICK_REPLIES],
  contactRemarks: {},
  seenMomentActivity: null,
}

export function loadUserPrefs(accountId) {
  const mkDefault = () => ({
    ...DEFAULT_PREFS,
    pinnedConvs: [],
    mutedConvs: [],
    chatDrafts: {},
    recentEmojis: [],
    favoriteStickers: [],
    quickReplies: [...DEFAULT_QUICK_REPLIES],
    contactRemarks: {},
    seenMomentActivity: null,
  })
  if (!accountId) return mkDefault()
  try {
    const raw = localStorage.getItem(PREFS_PREFIX + accountId)
    if (!raw) return mkDefault()
    const parsed = JSON.parse(raw)
    const lw = Number(parsed.listWidth)
    return {
      pinnedConvs: Array.isArray(parsed.pinnedConvs) ? parsed.pinnedConvs : [],
      mutedConvs: Array.isArray(parsed.mutedConvs) ? parsed.mutedConvs : [],
      chatDrafts: parsed.chatDrafts && typeof parsed.chatDrafts === 'object' ? parsed.chatDrafts : {},
      sendMode: parsed.sendMode === 'ctrl_enter' ? 'ctrl_enter' : 'enter',
      desktopNotify: !!parsed.desktopNotify,
      soundEnabled: parsed.soundEnabled !== false,
      lockPinHash: typeof parsed.lockPinHash === 'string' ? parsed.lockPinHash : null,
      fontSize: parsed.fontSize === 'small' || parsed.fontSize === 'normal' || parsed.fontSize === 'large' ? parsed.fontSize : '',
      skin: parsed.skin === 'emerald' || parsed.skin === 'simple' || parsed.skin === 'indigo' ? parsed.skin : '',
      listWidth: Number.isFinite(lw) && lw >= 236 && lw <= 420 ? lw : 292,
      recentEmojis: Array.isArray(parsed.recentEmojis) ? parsed.recentEmojis.slice(0, 16) : [],
      favoriteStickers: Array.isArray(parsed.favoriteStickers)
        ? parsed.favoriteStickers.filter((s) => s && typeof s.media_id === 'string').slice(0, 24)
        : [],
      quickReplies: Array.isArray(parsed.quickReplies)
        ? parsed.quickReplies.map((q) => String(q)).filter(Boolean).slice(0, 20)
        : [...DEFAULT_QUICK_REPLIES],
      contactRemarks: parsed.contactRemarks && typeof parsed.contactRemarks === 'object' ? parsed.contactRemarks : {},
      seenMomentActivity: parsed.seenMomentActivity && typeof parsed.seenMomentActivity === 'object'
        ? {
            initialized: !!parsed.seenMomentActivity.initialized,
            version: Number(parsed.seenMomentActivity.version || 0) || 0,
            likeKeys: Array.isArray(parsed.seenMomentActivity.likeKeys)
              ? [...new Set(parsed.seenMomentActivity.likeKeys.filter((k) => typeof k === 'string' && k))].slice(-400)
              : [],
            commentIds: Array.isArray(parsed.seenMomentActivity.commentIds)
              ? [...new Set(parsed.seenMomentActivity.commentIds.filter((c) => typeof c === 'string' && c))].slice(-400)
              : [],
          }
        : null,
    }
  } catch {
    return mkDefault()
  }
}

export function saveUserPrefs(accountId, prefs) {
  if (!accountId) return
  try {
    localStorage.setItem(PREFS_PREFIX + accountId, JSON.stringify(prefs))
  } catch {
    // 忽略容量受限异常
  }
}

export async function hashPin(pin) {
  const clean = String(pin || '')
  if (typeof crypto !== 'undefined' && crypto.subtle && typeof TextEncoder !== 'undefined') {
    try {
      const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(`och-pin:${clean}`))
      return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, '0')).join('')
    } catch {
      // 非 HTTPS 非 localhost 环境回退确定性哈希
    }
  }
  let h1 = 0x811c9dc5
  let h2 = 0x9e3779b9
  const text = `och-pin:${clean}`
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i)
    h1 = Math.imul(h1 ^ code, 0x01000193) >>> 0
    h2 = Math.imul(h2 ^ (code + i), 0x85ebca6b) >>> 0
  }
  return `${h1.toString(16).padStart(8, '0')}${h2.toString(16).padStart(8, '0')}`
}

export function encodePcmToWav(float32Samples, sampleRate = 16000) {
  const sr = Math.max(8000, Math.round(sampleRate || 16000))
  const count = float32Samples.length
  const dataLen = count * 2
  const buffer = new ArrayBuffer(44 + dataLen)
  const view = new DataView(buffer)

  const writeStr = (offset, str) => {
    for (let i = 0; i < str.length; i++) view.setUint8(offset + i, str.charCodeAt(i))
  }
  writeStr(0, 'RIFF')
  view.setUint32(4, 36 + dataLen, true)
  writeStr(8, 'WAVE')
  writeStr(12, 'fmt ')
  view.setUint32(16, 16, true) // PCM fmt chunk length
  view.setUint16(20, 1, true) // PCM format = 1
  view.setUint16(22, 1, true) // mono
  view.setUint32(24, sr, true)
  view.setUint32(28, sr * 2, true) // byteRate
  view.setUint16(32, 2, true) // blockAlign
  view.setUint16(34, 16, true) // bitsPerSample
  writeStr(36, 'data')
  view.setUint32(40, dataLen, true)

  let offset = 44
  for (let i = 0; i < count; i++) {
    const clamped = Math.max(-1, Math.min(1, float32Samples[i]))
    view.setInt16(offset, clamped < 0 ? clamped * 0x8000 : clamped * 0x7fff, true)
    offset += 2
  }
  return new Uint8Array(buffer)
}

export function parseWavDurationMs(bytes) {
  const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes)
  if (arr.length < 44) return null
  const ascii = (start, len) => String.fromCharCode(...arr.slice(start, start + len))
  if (ascii(0, 4) !== 'RIFF' || ascii(8, 4) !== 'WAVE') return null
  const dv = new DataView(arr.buffer, arr.byteOffset, arr.byteLength)
  let offset = 12
  let byteRate = 0
  let dataLen = -1
  while (offset + 8 <= arr.length) {
    const id = ascii(offset, 4)
    const len = dv.getUint32(offset + 4, true)
    if (id === 'fmt ' && offset + 24 <= arr.length) {
      byteRate = dv.getUint32(offset + 16, true)
    } else if (id === 'data') {
      dataLen = len
    }
    offset += 8 + len + (len % 2)
    if (byteRate > 0 && dataLen >= 0) break
  }
  if (byteRate <= 0 || dataLen < 0) return null
  return Math.max(100, Math.round((dataLen * 1000) / byteRate))
}

export async function createVoiceRecorder() {
  if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
    throw new Error('当前浏览器或访问地址不支持麦克风录音（可用“选择 WAV 文件”直接发送语音）')
  }
  const stream = await navigator.mediaDevices.getUserMedia({ audio: true })
  const AudioCtx = window.AudioContext || window.webkitAudioContext
  const ctx = new AudioCtx()
  const source = ctx.createMediaStreamSource(stream)
  const processor = ctx.createScriptProcessor(4096, 1, 1)
  const chunks = []
  const startedAt = Date.now()

  processor.onaudioprocess = (ev) => {
    const input = ev.inputBuffer.getChannelData(0)
    chunks.push(new Float32Array(input))
  }
  source.connect(processor)
  processor.connect(ctx.destination)

  const cleanup = () => {
    try { processor.disconnect() } catch {}
    try { source.disconnect() } catch {}
    try { stream.getTracks().forEach((t) => t.stop()) } catch {}
    try { ctx.close() } catch {}
  }

  return {
    stop() {
      const durationMs = Math.max(200, Date.now() - startedAt)
      const sampleRate = ctx.sampleRate || 16000
      cleanup()
      const total = chunks.reduce((s, c) => s + c.length, 0)
      const merged = new Float32Array(total)
      let pos = 0
      for (const c of chunks) {
        merged.set(c, pos)
        pos += c.length
      }
      const wavBytes = encodePcmToWav(merged, sampleRate)
      return { wavBytes, durationMs }
    },
    cancel() {
      cleanup()
    },
  }
}

let activeContextMenuCleanup = null

export function hideContextMenu() {
  if (activeContextMenuCleanup) {
    const cleanup = activeContextMenuCleanup
    activeContextMenuCleanup = null
    cleanup()
  }
  const prev = document.getElementById('och-ctx-menu')
  if (prev) prev.remove()
}

export function showContextMenu(x, y, items) {
  hideContextMenu()
  if (!Array.isArray(items) || items.length === 0) return
  const menu = document.createElement('div')
  menu.id = 'och-ctx-menu'
  menu.className = 'ctx-menu'
  items.forEach((item) => {
    if (item.divider) {
      const sep = document.createElement('div')
      sep.className = 'ctx-divider'
      menu.appendChild(sep)
      return
    }
    const btn = document.createElement('button')
    btn.type = 'button'
    btn.className = `ctx-item ${item.danger ? 'danger' : ''}`
    btn.textContent = item.label
    btn.onclick = (e) => {
      e.stopPropagation()
      hideContextMenu()
      item.onClick?.()
    }
    menu.appendChild(btn)
  })
  document.body.appendChild(menu)
  const rect = menu.getBoundingClientRect()
  const left = Math.max(8, Math.min(x, window.innerWidth - rect.width - 10))
  const top = Math.max(8, Math.min(y, window.innerHeight - rect.height - 10))
  menu.style.left = `${left}px`
  menu.style.top = `${top}px`

  const onClose = () => {
    hideContextMenu()
  }
  const onEsc = (ev) => {
    if (ev.key === 'Escape') onClose()
  }
  const timerId = setTimeout(() => {
    document.addEventListener('click', onClose)
    document.addEventListener('keydown', onEsc)
  }, 0)
  activeContextMenuCleanup = () => {
    clearTimeout(timerId)
    document.removeEventListener('click', onClose)
    document.removeEventListener('keydown', onEsc)
  }
}

let activeLightboxClose = null

export function openImageLightbox(imgUrl, title = '图片预览') {
  if (activeLightboxClose) {
    activeLightboxClose()
  } else {
    const prev = document.getElementById('och-lightbox')
    if (prev) prev.remove()
  }
  if (!imgUrl) return

  let scale = 1
  let rotate = 0
  const box = document.createElement('div')
  box.id = 'och-lightbox'
  box.className = 'lightbox-backdrop'
  box.innerHTML = `
    <div class="lightbox-toolbar">
      <span class="lightbox-title"></span>
      <div class="lightbox-actions">
        <button type="button" class="lb-btn" data-act="zoom-in">放大</button>
        <button type="button" class="lb-btn" data-act="zoom-out">缩小</button>
        <button type="button" class="lb-btn" data-act="rotate-left">左转</button>
        <button type="button" class="lb-btn" data-act="rotate-right">右转</button>
        <button type="button" class="lb-btn" data-act="reset">复位</button>
        <a class="lb-btn" data-act="download" download="openchat-image.png" style="text-decoration:none;">下载</a>
        <button type="button" class="lb-btn lb-close" data-act="close">关闭</button>
      </div>
    </div>
    <div class="lightbox-stage">
      <img class="lightbox-img" alt="预览图片" />
    </div>
  `
  box.querySelector('.lightbox-title').textContent = title
  const img = box.querySelector('.lightbox-img')
  img.src = imgUrl
  const dl = box.querySelector('[data-act="download"]')
  dl.href = imgUrl

  const applyTransform = () => {
    img.style.transform = `scale(${scale.toFixed(2)}) rotate(${rotate}deg)`
  }
  const close = () => {
    document.removeEventListener('keydown', onEsc)
    if (activeLightboxClose === close) activeLightboxClose = null
    box.remove()
  }
  activeLightboxClose = close
  const onEsc = (e) => {
    if (e.key === 'Escape') close()
  }
  document.addEventListener('keydown', onEsc)

  box.addEventListener('click', (e) => {
    const act = e.target?.getAttribute?.('data-act')
    if (act === 'zoom-in') { scale = Math.min(4, scale + 0.25); applyTransform() }
    else if (act === 'zoom-out') { scale = Math.max(0.25, scale - 0.25); applyTransform() }
    else if (act === 'rotate-left') { rotate -= 90; applyTransform() }
    else if (act === 'rotate-right') { rotate += 90; applyTransform() }
    else if (act === 'reset') { scale = 1; rotate = 0; applyTransform() }
    else if (act === 'close' || e.target === box || e.target.classList.contains('lightbox-stage')) { close() }
  })
  box.addEventListener('wheel', (e) => {
    e.preventDefault()
    scale = e.deltaY < 0 ? Math.min(4, scale + 0.15) : Math.max(0.25, scale - 0.15)
    applyTransform()
  }, { passive: false })

  document.body.appendChild(box)
}

export function notifyDesktop(title, body) {
  if (typeof Notification === 'undefined') return
  if (Notification.permission !== 'granted') return
  if (!document.hidden) return
  try {
    new Notification(title, { body })
  } catch {
    // 忽略通知沙盒受限
  }
}

export function escapeHtml(value) {
  return String(value ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

export function formatDateDivider(iso) {
  if (!iso) return ''
  try {
    const d = new Date(iso)
    if (Number.isNaN(d.getTime())) return ''
    const now = new Date()
    const key = (dt) => `${dt.getFullYear()}-${String(dt.getMonth() + 1).padStart(2, '0')}-${String(dt.getDate()).padStart(2, '0')}`
    const k = key(d)
    if (k === key(now)) return '今天'
    const yesterday = new Date(now.getTime() - 86400000)
    if (k === key(yesterday)) return '昨天'
    return k
  } catch {
    return ''
  }
}

export function linkifyEscapedText(escapedHtml) {
  // 纵深防御：即使调用方遗漏 escapeHtml，也先兜底转义裸露的危险字符，绝不产生可执行节点。
  const safeInput = String(escapedHtml || '')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
  // 仅识别 http/https URL，并在遇到 &quot;/&lt;/&gt;/&#39;/&#x27; 实体前立即终止，允许合法 &amp; 查询参数。
  const urlPattern = /https?:\/\/(?:&amp;|(?!&(?:quot|lt|gt|#39|#x27);)[A-Za-z0-9\-._~:/?#[\]@!$&()*+,;=%])+/gi
  return safeInput.replace(
    urlPattern,
    (url) => `<a class="msg-link" href="${url}" target="_blank" rel="noopener noreferrer">${url}</a>`,
  )
}

export function renderSafeRichText(rawText) {
  return linkifyEscapedText(escapeHtml(rawText))
}

export function formatFileSize(bytes) {
  const n = Number(bytes || 0)
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / (1024 * 1024)).toFixed(2)} MB`
}

const AVATAR_GRADIENTS = [
  'linear-gradient(135deg, #13987f 0%, #0d7a65 100%)',
  'linear-gradient(135deg, #2563eb 0%, #1d4ed8 100%)',
  'linear-gradient(135deg, #0ea5e9 0%, #0284c7 100%)',
  'linear-gradient(135deg, #f59e0b 0%, #d97706 100%)',
  'linear-gradient(135deg, #ec4899 0%, #db2777 100%)',
  'linear-gradient(135deg, #8b5cf6 0%, #6d28d9 100%)',
  'linear-gradient(135deg, #14b8a6 0%, #0f766e 100%)',
  'linear-gradient(135deg, #ef4444 0%, #dc2626 100%)',
]

export function avatarStyleFor(seed) {
  const s = String(seed || 'openchat')
  let h = 0
  for (let i = 0; i < s.length; i++) {
    h = ((h << 5) - h + s.charCodeAt(i)) | 0
  }
  const idx = Math.abs(h) % AVATAR_GRADIENTS.length
  return `background:${AVATAR_GRADIENTS[idx]};`
}

const svg = (inner, size = 20) =>
  `<svg class="och-icon" width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${inner}</svg>`

export const ICONS = {
  chat: svg('<path d="M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z"/>', 21),
  contacts: svg('<path d="M17 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M23 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>', 21),
  group: svg('<circle cx="12" cy="7" r="3.2"/><path d="M7.5 20v-1.5a4.5 4.5 0 0 1 9 0V20"/><circle cx="5" cy="9.5" r="2.2"/><path d="M2 20v-1a3 3 0 0 1 3-3h.8"/><circle cx="19" cy="9.5" r="2.2"/><path d="M22 20v-1a3 3 0 0 0-3-3h-.8"/>', 21),
  moments: svg('<circle cx="12" cy="12" r="9"/><path d="m14.8 9.2-5.6 5.6"/><path d="M9.5 9.2h5.3v5.3"/>', 21),
  lock: svg('<rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/>', 20),
  settings: svg('<circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.79 1 1.51 1H21a2 2 0 0 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/>', 20),
  sun: svg('<circle cx="12" cy="12" r="4"/><path d="M12 2v2"/><path d="M12 20v2"/><path d="m4.93 4.93 1.41 1.41"/><path d="m17.66 17.66 1.41 1.41"/><path d="M2 12h2"/><path d="M20 12h2"/><path d="m6.34 17.66-1.41 1.41"/><path d="m19.07 4.93-1.41 1.41"/>', 19),
  moon: svg('<path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/>', 19),
  search: svg('<circle cx="11" cy="11" r="7"/><path d="m21 21-4.35-4.35"/>', 15),
  plus: svg('<path d="M12 5v14"/><path d="M5 12h14"/>', 16),
  emoji: svg('<circle cx="12" cy="12" r="10"/><path d="M8 14s1.5 2 4 2 4-2 4-2"/><line x1="9" y1="9" x2="9.01" y2="9"/><line x1="15" y1="9" x2="15.01" y2="9"/>', 16),
  image: svg('<rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="8.5" cy="8.5" r="1.5"/><path d="m21 15-5-5L5 21"/>', 16),
  mic: svg('<path d="M12 1a3 3 0 0 0-3 3v8a3 3 0 0 0 6 0V4a3 3 0 0 0-3-3z"/><path d="M19 10v2a7 7 0 0 1-14 0v-2"/><line x1="12" y1="19" x2="12" y2="23"/><line x1="8" y1="23" x2="16" y2="23"/>', 16),
  audioFile: svg('<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/><path d="M10 15.5V12l4-1v4.5"/>', 16),
  pin: svg('<path d="M12 17v5"/><path d="M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z"/>', 15),
  mute: svg('<path d="M11 5 6 9H2v6h4l5 4V5z"/><line x1="23" y1="9" x2="17" y2="15"/><line x1="17" y1="9" x2="23" y2="15"/>', 15),
  info: svg('<circle cx="12" cy="12" r="10"/><line x1="12" y1="16" x2="12" y2="12"/><line x1="12" y1="8" x2="12.01" y2="8"/>', 15),
  refresh: svg('<path d="M23 4v6h-6"/><path d="M1 20v-6h6"/><path d="M3.51 9a9 9 0 0 1 14.85-3.36L23 10M1 14l4.64 4.36A9 9 0 0 0 20.49 15"/>', 15),
  checkSquare: svg('<polyline points="9 11 12 14 22 4"/><path d="M21 12v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11"/>', 15),
  send: svg('<line x1="22" y1="2" x2="11" y2="13"/><polygon points="22 2 15 22 11 13 2 9 22 2"/>', 15),
  copy: svg('<rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/>', 14),
  close: svg('<line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/>', 15),
  history: svg('<circle cx="12" cy="12" r="9"/><polyline points="12 7 12 12 15 15"/>', 15),
  zap: svg('<polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/>', 15),
  volume: svg('<polygon points="11 5 6 9 2 9 2 15 6 15 11 19 11 5"/><path d="M15.54 8.46a5 5 0 0 1 0 7.07"/><path d="M19.07 4.93a10 10 0 0 1 0 14.14"/>', 15),
  download: svg('<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/>', 15),
  keyboard: svg('<rect x="2" y="6" width="20" height="12" rx="2"/><line x1="6" y1="10" x2="6.01" y2="10"/><line x1="10" y1="10" x2="10.01" y2="10"/><line x1="14" y1="10" x2="14.01" y2="10"/><line x1="18" y1="10" x2="18.01" y2="10"/><line x1="8" y1="14" x2="16" y2="14"/>', 15),
  star: svg('<polygon points="12 2 15.09 8.26 22 9.27 17 14.14 18.18 21.02 12 17.77 5.82 21.02 7 14.14 2 9.27 8.91 8.26 12 2"/>', 14),
  bell: svg('<path d="M18 8A6 6 0 0 0 6 8c0 7-3 9-3 9h18s-3-2-3-9"/><path d="M13.73 21a2 2 0 0 1-3.46 0"/>', 15),
  edit: svg('<path d="M11 4H4a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7"/><path d="M18.5 2.5a2.121 2.121 0 0 1 3 3L12 15l-4 1 1-4 9.5-9.5z"/>', 14),
  user: svg('<path d="M20 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/>', 21),
  back: svg('<polyline points="15 18 9 12 15 6"/>', 19),
  server: svg('<rect x="2" y="3" width="20" height="7" rx="2"/><rect x="2" y="14" width="20" height="7" rx="2"/><line x1="6" y1="6.5" x2="6.01" y2="6.5"/><line x1="6" y1="17.5" x2="6.01" y2="17.5"/>', 20),
  console: svg('<rect x="3" y="3" width="7" height="9" rx="1"/><rect x="14" y="3" width="7" height="5" rx="1"/><rect x="14" y="12" width="7" height="9" rx="1"/><rect x="3" y="16" width="7" height="5" rx="1"/>', 20),
}

export function formatGenderLabel(gender) {
  if (gender === 'male') return '男'
  if (gender === 'female') return '女'
  if (gender === 'other') return '其他'
  return ''
}

export function deriveAgeAndZodiac(birthday, now = new Date()) {
  if (!birthday || typeof birthday !== 'string') return null
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(birthday.trim())
  if (!m) return null
  const year = Number(m[1])
  const month = Number(m[2])
  const day = Number(m[3])
  if (month < 1 || month > 12 || day < 1 || day > 31) return null
  const dt = new Date(Date.UTC(year, month - 1, day))
  if (dt.getUTCFullYear() !== year || dt.getUTCMonth() + 1 !== month || dt.getUTCDate() !== day) {
    return null
  }
  const refYear = now.getUTCFullYear()
  const refMonth = now.getUTCMonth() + 1
  const refDay = now.getUTCDate()
  let age = refYear - year
  if (refMonth < month || (refMonth === month && refDay < day)) {
    age -= 1
  }
  if (!Number.isFinite(age) || age < 0 || age > 150) return null
  const boundaries = [
    [1, 20, '水瓶座'], [2, 19, '双鱼座'], [3, 21, '白羊座'], [4, 20, '金牛座'],
    [5, 21, '双子座'], [6, 22, '巨蟹座'], [7, 23, '狮子座'], [8, 23, '处女座'],
    [9, 23, '天秤座'], [10, 24, '天蝎座'], [11, 23, '射手座'], [12, 22, '摩羯座'],
  ]
  let zodiac = '摩羯座'
  for (let i = 0; i < boundaries.length; i++) {
    const [bm, bd, zName] = boundaries[i]
    const next = boundaries[(i + 1) % 12]
    if ((month === bm && day >= bd) || (month === next[0] && day < next[1])) {
      zodiac = zName
      break
    }
  }
  const monthDay = `${String(month).padStart(2, '0')}月${String(day).padStart(2, '0')}日`
  return { age, zodiac, monthDay }
}

export function sanitizeExternalUrl(raw) {
  if (!raw || typeof raw !== 'string') return ''
  const trimmed = raw.trim()
  if (!/^https?:\/\//i.test(trimmed)) return ''
  try {
    const u = new URL(trimmed)
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return ''
    return u.href
  } catch {
    return ''
  }
}

export function buildMomentLikeKey(momentId, likerAccountId, createdAt = '') {
  return `${String(momentId || '')}:${String(likerAccountId || '')}:${String(createdAt || '')}`
}

export function collectMomentActivityAlerts({
  moments,
  myAccountId,
  seenActivity,
  nowMs = Date.now(),
  resolveActorName = null,
}) {
  const allHistory = []
  const unreadAlerts = []
  const activeLikeKeys = []
  const activeCommentIds = []
  const allMomentLikeKeys = []
  const allMomentCommentIds = []

  if (!myAccountId || !Array.isArray(moments)) {
    return {
      allHistory,
      unreadAlerts,
      activeLikeKeys,
      activeCommentIds,
      allMomentLikeKeys,
      allMomentCommentIds,
    }
  }

  const initialized = Boolean(seenActivity?.initialized)
  const useLegacyFallback = initialized && Number(seenActivity?.version || 0) < 2
  const seenLikeSet = new Set(Array.isArray(seenActivity?.likeKeys) ? seenActivity.likeKeys : [])
  const seenCmtSet = new Set(Array.isArray(seenActivity?.commentIds) ? seenActivity.commentIds : [])
  const recentWindowMs = 24 * 3600 * 1000
  const pickName = (accountId, fallback) => {
    if (typeof resolveActorName === 'function') {
      const resolved = resolveActorName(accountId, fallback)
      if (resolved) return resolved
    }
    return String(fallback || '').trim() || String(accountId || '').slice(0, 8) || '好友'
  }
  const isWithinRecentWindow = (iso) => {
    const ts = Date.parse(iso || '')
    if (!Number.isFinite(ts)) return false
    const diff = nowMs - ts
    return diff <= recentWindowMs && diff >= -60000
  }

  for (const m of moments) {
    if (!m || !m.moment_id) continue
    const isMyMoment = m.author_account_id === myAccountId
    const momentPreview = String(m.content || '').trim().slice(0, 28) || (Array.isArray(m.media) && m.media.length > 0 ? '[图片动态]' : '[动态]')

    for (const lk of (Array.isArray(m.likes) ? m.likes : [])) {
      if (!lk || !lk.account_id) continue
      const key = buildMomentLikeKey(m.moment_id, lk.account_id, lk.created_at || '')
      allMomentLikeKeys.push(key)
      if (!isMyMoment || lk.account_id === myAccountId) continue

      activeLikeKeys.push(key)
      const legacyKey = `${m.moment_id}:${lk.account_id}`
      const isSeen = initialized
        ? (seenLikeSet.has(key) || (useLegacyFallback && seenLikeSet.has(legacyKey)))
        : !isWithinRecentWindow(lk.created_at)

      const actorName = pickName(lk.account_id, lk.display_name || '')
      const entry = {
        type: 'like',
        id: key,
        key,
        momentId: m.moment_id,
        momentPreview,
        actorAccountId: lk.account_id,
        actorName,
        content: '',
        createdAt: lk.created_at || '',
        text: `❤️ ${actorName} 赞了你的动态`,
        unread: !isSeen,
      }
      allHistory.push(entry)
      if (!isSeen) unreadAlerts.push(entry)
    }

    for (const cm of (Array.isArray(m.comments) ? m.comments : [])) {
      if (!cm || !cm.comment_id) continue
      allMomentCommentIds.push(cm.comment_id)
      if (!isMyMoment || cm.author_account_id === myAccountId) continue

      activeCommentIds.push(cm.comment_id)
      const isSeen = initialized
        ? seenCmtSet.has(cm.comment_id)
        : !isWithinRecentWindow(cm.created_at)

      const actorName = pickName(cm.author_account_id, cm.author_display_name || '')
      const snippet = String(cm.content || '').slice(0, 24)
      const entry = {
        type: 'comment',
        id: cm.comment_id,
        key: cm.comment_id,
        momentId: m.moment_id,
        momentPreview,
        actorAccountId: cm.author_account_id,
        actorName,
        content: String(cm.content || ''),
        createdAt: cm.created_at || '',
        text: `💬 ${actorName} 评论了你的动态：${snippet}`,
        unread: !isSeen,
      }
      allHistory.push(entry)
      if (!isSeen) unreadAlerts.push(entry)
    }
  }

  const byNewest = (a, b) => (Date.parse(b.createdAt || '') || 0) - (Date.parse(a.createdAt || '') || 0)
  allHistory.sort(byNewest)
  unreadAlerts.sort(byNewest)
  return {
    allHistory,
    unreadAlerts,
    activeLikeKeys,
    activeCommentIds,
    allMomentLikeKeys,
    allMomentCommentIds,
  }
}

export function playNotificationChime() {
  try {
    const AudioCtx = window.AudioContext || window.webkitAudioContext
    if (!AudioCtx) return
    const ctx = new AudioCtx()
    const now = ctx.currentTime
    const notes = [1046.5, 1318.5] // C6 -> E6
    notes.forEach((freq, idx) => {
      const osc = ctx.createOscillator()
      const gain = ctx.createGain()
      osc.type = 'sine'
      osc.frequency.setValueAtTime(freq, now + idx * 0.085)
      gain.gain.setValueAtTime(0.001, now + idx * 0.085)
      gain.gain.exponentialRampToValueAtTime(0.08, now + idx * 0.085 + 0.015)
      gain.gain.exponentialRampToValueAtTime(0.0001, now + idx * 0.085 + 0.22)
      osc.connect(gain)
      gain.connect(ctx.destination)
      osc.start(now + idx * 0.085)
      osc.stop(now + idx * 0.085 + 0.24)
    })
    setTimeout(() => {
      try { ctx.close() } catch {}
    }, 450)
  } catch {
    // 浏览器音频上下文受限时静默忽略
  }
}

export function downloadTextFile(filename, content, mime = 'text/markdown;charset=utf-8') {
  const blob = new Blob([String(content || '')], { type: mime })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  a.remove()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

export function estimateAccountStorageBytes(accountId) {
  if (!accountId) return 0
  try {
    const raw = localStorage.getItem(PREFS_PREFIX + accountId) || ''
    return new Blob([raw]).size
  } catch {
    return 0
  }
}

export function openAvatarCropperModal(file) {
  return new Promise((resolve) => {
    const prev = document.getElementById('avatar-cropper-modal')
    if (prev) prev.remove()

    const objectUrl = URL.createObjectURL(file)
    const img = new Image()
    let resolved = false
    const finish = (result) => {
      if (resolved) return
      resolved = true
      URL.revokeObjectURL(objectUrl)
      document.removeEventListener('keydown', onEsc)
      backdrop.remove()
      resolve(result)
    }

    const backdrop = document.createElement('div')
    backdrop.id = 'avatar-cropper-modal'
    backdrop.className = 'modal-backdrop'
    backdrop.innerHTML = `
      <div class="modal-card" style="max-width:420px;">
        <h3 style="margin:0 0 10px;">头像裁剪与缩放</h3>
        <div class="cropper-stage">
          <canvas id="cropper-canvas" class="cropper-canvas" width="260" height="260"></canvas>
        </div>
        <div class="cropper-controls">
          <span style="font-size:12px;color:var(--text-secondary);">缩放</span>
          <input type="range" id="cropper-zoom" min="1" max="3" step="0.05" value="1" style="flex:1;" />
          <button type="button" class="btn btn-sm" id="btn-crop-reset">复位</button>
        </div>
        <div style="font-size:12px;color:var(--text-muted);margin-bottom:12px;">可拖动画布微调居中位置，确认后将裁剪为 256×256 PNG 上传。</div>
        <div class="row-flex" style="justify-content:flex-end;">
          <button type="button" class="btn" id="btn-crop-cancel">取消</button>
          <button type="button" class="btn btn-primary" id="btn-crop-confirm">裁剪并上传</button>
        </div>
      </div>
    `

    const onEsc = (e) => {
      if (e.key === 'Escape') finish(null)
    }
    document.addEventListener('keydown', onEsc)

    img.onerror = () => finish(null)
    img.onload = () => {
      document.body.appendChild(backdrop)
      const canvas = backdrop.querySelector('#cropper-canvas')
      const ctx = canvas.getContext('2d')
      const zoomInput = backdrop.querySelector('#cropper-zoom')
      let zoom = 1
      let offsetX = 0
      let offsetY = 0
      let dragging = false
      let dragStartX = 0
      let dragStartY = 0

      const draw = () => {
        const size = canvas.width
        ctx.clearRect(0, 0, size, size)
        ctx.fillStyle = '#0f172a'
        ctx.fillRect(0, 0, size, size)

        const baseScale = Math.max(size / Math.max(1, img.naturalWidth), size / Math.max(1, img.naturalHeight))
        const s = baseScale * zoom
        const drawW = img.naturalWidth * s
        const drawH = img.naturalHeight * s
        const dx = (size - drawW) / 2 + offsetX
        const dy = (size - drawH) / 2 + offsetY
        ctx.drawImage(img, dx, dy, drawW, drawH)

        // 半透明遮罩标示圆形参考框
        ctx.save()
        ctx.fillStyle = 'rgba(15, 23, 42, 0.42)'
        ctx.beginPath()
        ctx.rect(0, 0, size, size)
        ctx.arc(size / 2, size / 2, size * 0.43, 0, Math.PI * 2, true)
        ctx.fill()
        ctx.strokeStyle = 'rgba(255, 255, 255, 0.9)'
        ctx.lineWidth = 2
        ctx.beginPath()
        ctx.arc(size / 2, size / 2, size * 0.43, 0, Math.PI * 2)
        ctx.stroke()
        ctx.restore()
      }

      draw()

      canvas.onmousedown = (e) => {
        dragging = true
        dragStartX = e.clientX - offsetX
        dragStartY = e.clientY - offsetY
      }
      const onMove = (e) => {
        if (!dragging) return
        offsetX = Math.max(-180, Math.min(180, e.clientX - dragStartX))
        offsetY = Math.max(-180, Math.min(180, e.clientY - dragStartY))
        draw()
      }
      const onUp = () => { dragging = false }
      window.addEventListener('mousemove', onMove)
      window.addEventListener('mouseup', onUp)

      const cleanupListeners = () => {
        window.removeEventListener('mousemove', onMove)
        window.removeEventListener('mouseup', onUp)
      }

      zoomInput.oninput = () => {
        zoom = Math.max(1, Math.min(3, Number(zoomInput.value || 1)))
        draw()
      }
      backdrop.querySelector('#btn-crop-reset').onclick = () => {
        zoom = 1
        offsetX = 0
        offsetY = 0
        zoomInput.value = '1'
        draw()
      }
      backdrop.querySelector('#btn-crop-cancel').onclick = () => {
        cleanupListeners()
        finish(null)
      }
      backdrop.onclick = (e) => {
        if (e.target === backdrop) {
          cleanupListeners()
          finish(null)
        }
      }
      backdrop.querySelector('#btn-crop-confirm').onclick = () => {
        const out = document.createElement('canvas')
        out.width = 256
        out.height = 256
        const octx = out.getContext('2d')
        const viewSize = canvas.width
        const baseScale = Math.max(viewSize / Math.max(1, img.naturalWidth), viewSize / Math.max(1, img.naturalHeight))
        const s = baseScale * zoom * (256 / viewSize)
        const drawW = img.naturalWidth * s
        const drawH = img.naturalHeight * s
        const dx = (256 - drawW) / 2 + offsetX * (256 / viewSize)
        const dy = (256 - drawH) / 2 + offsetY * (256 / viewSize)
        octx.drawImage(img, dx, dy, drawW, drawH)
        out.toBlob((blob) => {
          cleanupListeners()
          if (!blob) return finish(null)
          finish(new File([blob], 'avatar-cropped.png', { type: 'image/png' }))
        }, 'image/png')
      }
    }
    img.src = objectUrl
  })
}

export const LOCAL_SERVER_KEY = 'local'
const SERVERS_STORAGE_KEY = 'openchat.desktop.servers.v1'

/**
 * 规范化星语服务器基址，仅允许 http/https 协议，剔除多余路径/参数/尾部斜杠。
 */
export function normalizeServerUrl(raw) {
  if (typeof raw !== 'string') return ''
  const trimmed = raw.trim()
  if (!trimmed) return ''
  let candidate = trimmed
  if (/^[a-z][a-z0-9+.-]*:/i.test(candidate)) {
    if (!/^https?:\/\//i.test(candidate)) return ''
  } else {
    candidate = `http://${candidate}`
  }
  try {
    const u = new URL(candidate)
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return ''
    if (!u.hostname || u.username || u.password) return ''
    return `${u.protocol}//${u.host}`
  } catch {
    return ''
  }
}

function defaultLocalServerEntry(customName = '') {
  return {
    key: LOCAL_SERVER_KEY,
    name: (typeof customName === 'string' && customName.trim()) || '当前托管服务器',
    baseUrl: '',
    isDefault: true,
  }
}

export function loadSavedServers() {
  try {
    const raw = typeof localStorage !== 'undefined' ? localStorage.getItem(SERVERS_STORAGE_KEY) : null
    if (!raw) return [defaultLocalServerEntry()]
    const parsed = JSON.parse(raw)
    if (!Array.isArray(parsed)) return [defaultLocalServerEntry()]
    return normalizeServerList(parsed)
  } catch {
    return [defaultLocalServerEntry()]
  }
}

function normalizeServerList(list) {
  let localEntry = defaultLocalServerEntry()
  const remotes = []
  const seen = new Set()
  for (const item of Array.isArray(list) ? list : []) {
    if (!item || typeof item !== 'object') continue
    if (item.key === LOCAL_SERVER_KEY || item.baseUrl === '') {
      if (item.key === LOCAL_SERVER_KEY && typeof item.name === 'string' && item.name.trim()) {
        localEntry = defaultLocalServerEntry(item.name)
      }
      continue
    }
    const baseUrl = normalizeServerUrl(item.baseUrl || item.key || '')
    if (!baseUrl || seen.has(baseUrl)) continue
    seen.add(baseUrl)
    const cleanName = typeof item.name === 'string' && item.name.trim() ? item.name.trim() : baseUrl
    remotes.push({
      key: baseUrl,
      name: cleanName,
      baseUrl,
      isDefault: false,
      serverId: typeof item.serverId === 'string' ? item.serverId : '',
    })
  }
  return [localEntry, ...remotes]
}

export function saveSavedServers(list) {
  const normalized = normalizeServerList(list)
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(SERVERS_STORAGE_KEY, JSON.stringify(normalized))
    }
  } catch {
    // 忽略浏览器存储容量异常
  }
  return normalized
}

export function filterAccountsByServer(accounts, serverKey = LOCAL_SERVER_KEY) {
  const target = serverKey || LOCAL_SERVER_KEY
  if (!Array.isArray(accounts)) return []
  return accounts.filter((a) => a && ((a.server_key || LOCAL_SERVER_KEY) === target))
}

export function serverScopedPrefsKey(accountId, serverKey = LOCAL_SERVER_KEY) {
  if (!accountId) return ''
  const key = serverKey || LOCAL_SERVER_KEY
  return key === LOCAL_SERVER_KEY ? String(accountId) : `${key}::${accountId}`
}

export function buildServerConsoleUrl(baseUrl = '') {
  const norm = normalizeServerUrl(baseUrl)
  return norm ? `${norm}/console/` : '/console/'
}

export function isMobileViewport(width) {
  const w = Number(width)
  return Number.isFinite(w) && w > 0 && w <= 768
}

export function resolveMobileChatPaneMode({ isMobile = false, nav = 'chats', hasActiveChat = false, mobileChatOpen = false } = {}) {
  if (nav !== 'chats') return 'page'
  if (!isMobile) return 'split'
  return hasActiveChat && mobileChatOpen ? 'chat' : 'list'
}
