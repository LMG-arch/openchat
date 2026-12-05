// 星语桌面端体验辅助模块（迁移 HuLa 桌面端高频交互，零外链、全离线可用）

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

const DEFAULT_PREFS = {
  pinnedConvs: [],
  mutedConvs: [],
  chatDrafts: {},
  sendMode: 'enter',
  desktopNotify: false,
  lockPinHash: null,
  fontSize: 'normal',
}

export function loadUserPrefs(accountId) {
  if (!accountId) return { ...DEFAULT_PREFS, pinnedConvs: [], mutedConvs: [], chatDrafts: {} }
  try {
    const raw = localStorage.getItem(PREFS_PREFIX + accountId)
    if (!raw) return { ...DEFAULT_PREFS, pinnedConvs: [], mutedConvs: [], chatDrafts: {} }
    const parsed = JSON.parse(raw)
    return {
      pinnedConvs: Array.isArray(parsed.pinnedConvs) ? parsed.pinnedConvs : [],
      mutedConvs: Array.isArray(parsed.mutedConvs) ? parsed.mutedConvs : [],
      chatDrafts: parsed.chatDrafts && typeof parsed.chatDrafts === 'object' ? parsed.chatDrafts : {},
      sendMode: parsed.sendMode === 'ctrl_enter' ? 'ctrl_enter' : 'enter',
      desktopNotify: !!parsed.desktopNotify,
      lockPinHash: typeof parsed.lockPinHash === 'string' ? parsed.lockPinHash : null,
      fontSize: parsed.fontSize === 'small' || parsed.fontSize === 'large' ? parsed.fontSize : 'normal',
    }
  } catch {
    return { ...DEFAULT_PREFS, pinnedConvs: [], mutedConvs: [], chatDrafts: {} }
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

export function hideContextMenu() {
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
    document.removeEventListener('click', onClose)
    document.removeEventListener('keydown', onEsc)
  }
  const onEsc = (ev) => {
    if (ev.key === 'Escape') onClose()
  }
  setTimeout(() => {
    document.addEventListener('click', onClose)
    document.addEventListener('keydown', onEsc)
  }, 0)
}

export function openImageLightbox(imgUrl, title = '图片预览') {
  const prev = document.getElementById('och-lightbox')
  if (prev) prev.remove()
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
    box.remove()
  }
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

export function formatDateDivider(iso) {
  if (!iso) return ''
  try {
    const d = new Date(iso)
    const now = new Date()
    const key = (dt) => `${dt.getFullYear()}-${String(dt.getMonth() + 1).padStart(2, '0')}-${String(dt.getDate()).padStart(2, '0')}`
    const k = key(d)
    if (k === key(now)) return '今天'
    const yesterday = new Date(now.getTime() - 86400000)
    if (k === key(yesterday)) return '昨天'
    return k
  } catch {
    return String(iso).slice(0, 10)
  }
}

export function linkifyEscapedText(escapedHtml) {
  return String(escapedHtml || '').replace(
    /(https?:\/\/[A-Za-z0-9\-._~:/?#[\]@!$&'()*+,;=%]+)/g,
    (url) => `<a class="msg-link" href="${url}" target="_blank" rel="noopener noreferrer">${url}</a>`,
  )
}

export function formatFileSize(bytes) {
  const n = Number(bytes || 0)
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / (1024 * 1024)).toFixed(2)} MB`
}
