import test from 'node:test'
import assert from 'node:assert/strict'

import {
  EMOJI_GROUPS,
  ICONS,
  LOCAL_SERVER_KEY,
  avatarStyleFor,
  buildMomentLikeKey,
  buildServerConsoleUrl,
  collectMomentActivityAlerts,
  deriveAgeAndZodiac,
  encodePcmToWav,
  estimateAccountStorageBytes,
  filterAccountsByServer,
  formatDateDivider,
  formatFileSize,
  formatGenderLabel,
  hashPin,
  isMobileViewport,
  loadSavedServers,
  loadUserPrefs,
  normalizeServerUrl,
  parseWavDurationMs,
  resolveMobileChatPaneMode,
  sanitizeExternalUrl,
  saveSavedServers,
  saveUserPrefs,
  serverScopedPrefsKey,
} from '../public/app/ux.js'

function createMemoryStorage() {
  const store = new Map()
  return {
    getItem(key) {
      return store.has(key) ? store.get(key) : null
    },
    setItem(key, val) {
      store.set(String(key), String(val))
    },
    removeItem(key) {
      store.delete(String(key))
    },
    clear() {
      store.clear()
    },
  }
}

test('encodePcmToWav 与 parseWavDurationMs 往返准确且校验 RIFF/WAVE 头', () => {
  const sampleRate = 16000
  const samples = new Float32Array(sampleRate) // 精确 1.0 秒
  samples[0] = -2.0 // 越界应夹紧
  samples[1] = 2.0
  samples[2] = 0.5

  const wav = encodePcmToWav(samples, sampleRate)
  assert.ok(wav instanceof Uint8Array)
  assert.equal(wav.byteLength, 44 + sampleRate * 2)

  const ascii = (start, len) => String.fromCharCode(...wav.slice(start, start + len))
  assert.equal(ascii(0, 4), 'RIFF')
  assert.equal(ascii(8, 4), 'WAVE')
  assert.equal(ascii(12, 4), 'fmt ')
  assert.equal(ascii(36, 4), 'data')

  const dv = new DataView(wav.buffer, wav.byteOffset, wav.byteLength)
  assert.equal(dv.getUint16(20, true), 1) // PCM
  assert.equal(dv.getUint16(22, true), 1) // mono
  assert.equal(dv.getUint32(24, true), sampleRate)
  assert.equal(dv.getUint16(34, true), 16) // 16-bit
  assert.equal(dv.getInt16(44, true), -32768)
  assert.equal(dv.getInt16(46, true), 32767)

  assert.equal(parseWavDurationMs(wav), 1000)
})

test('parseWavDurationMs 拒绝畸形或截断的 WAV 字节', () => {
  assert.equal(parseWavDurationMs(new Uint8Array(10)), null)
  const fake = new Uint8Array(64)
  fake.set([0x41, 0x42, 0x43, 0x44], 0)
  assert.equal(parseWavDurationMs(fake), null)
})

test('hashPin 输出确定性 SHA-256 摘要并区分不同 PIN', async () => {
  const h1 = await hashPin('123456')
  const h2 = await hashPin('123456')
  const h3 = await hashPin('654321')
  assert.match(h1, /^[0-9a-f]{64}$/)
  assert.equal(h1, h2)
  assert.notEqual(h1, h3)
  assert.notEqual(await hashPin(''), h1)
})

test('EMOJI_GROUPS 包含 4 组 64 个非空不重复表情且 ICONS 全部为 SVG', () => {
  assert.equal(EMOJI_GROUPS.length, 4)
  const all = EMOJI_GROUPS.flatMap((g) => g.items)
  assert.equal(all.length, 64)
  assert.equal(new Set(all).size, 64)
  assert.ok(Object.keys(ICONS).length >= 25)
  for (const [name, markup] of Object.entries(ICONS)) {
    assert.ok(markup.startsWith('<svg '), `icon ${name} must be svg`)
    assert.ok(markup.endsWith('</svg>'), `icon ${name} must close svg`)
  }
})

test('loadUserPrefs / saveUserPrefs 按账号严格隔离并做边界夹紧与损坏 JSON 降级', () => {
  const mem = createMemoryStorage()
  const prevStorage = globalThis.localStorage
  globalThis.localStorage = mem
  try {
    saveUserPrefs('acc-alice', {
      pinnedConvs: ['conv-1'],
      mutedConvs: ['conv-2'],
      chatDrafts: { 'conv-1': 'hello alice' },
      sendMode: 'ctrl_enter',
      desktopNotify: true,
      soundEnabled: false,
      lockPinHash: 'abc123',
      fontSize: 'large',
      skin: 'indigo',
      listWidth: 360,
      recentEmojis: Array.from({ length: 25 }, (_, i) => `e${i}`),
      favoriteStickers: [{ media_id: 'm1' }, { invalid: true }],
      quickReplies: Array.from({ length: 30 }, (_, i) => `qr-${i}`),
      contactRemarks: { 'acc-bob': '老王' },
      seenMomentActivity: {
        initialized: true,
        likeKeys: ['m1:acc-bob', 'm1:acc-bob', 123],
        commentIds: ['c1', 'c2', null],
      },
    })

    const alice = loadUserPrefs('acc-alice')
    const bob = loadUserPrefs('acc-bob')

    assert.deepEqual(alice.pinnedConvs, ['conv-1'])
    assert.deepEqual(alice.mutedConvs, ['conv-2'])
    assert.equal(alice.chatDrafts['conv-1'], 'hello alice')
    assert.equal(alice.sendMode, 'ctrl_enter')
    assert.equal(alice.soundEnabled, false)
    assert.equal(alice.lockPinHash, 'abc123')
    assert.equal(alice.fontSize, 'large')
    assert.equal(alice.skin, 'indigo')
    assert.equal(alice.listWidth, 360)
    assert.equal(alice.recentEmojis.length, 16)
    assert.deepEqual(alice.favoriteStickers, [{ media_id: 'm1' }])
    assert.equal(alice.quickReplies.length, 20)
    assert.equal(alice.contactRemarks['acc-bob'], '老王')
    assert.equal(alice.seenMomentActivity.initialized, true)
    assert.deepEqual(alice.seenMomentActivity.likeKeys, ['m1:acc-bob'])
    assert.deepEqual(alice.seenMomentActivity.commentIds, ['c1', 'c2'])

    // Bob 必须与 Alice 完全隔离
    assert.deepEqual(bob.pinnedConvs, [])
    assert.equal(bob.lockPinHash, null)
    assert.deepEqual(bob.contactRemarks, {})
    assert.equal(bob.sendMode, 'enter')
    assert.equal(bob.listWidth, 292)
    assert.equal(bob.seenMomentActivity, null)

    // 越界宽度与非法枚举降级为默认值
    saveUserPrefs('acc-edge', { listWidth: 9999, skin: 'hacker', fontSize: 'giant' })
    const edge = loadUserPrefs('acc-edge')
    assert.equal(edge.listWidth, 292)
    assert.equal(edge.skin, '')
    assert.equal(edge.fontSize, '')

    // 损坏 JSON 自动降级不抛异常
    mem.setItem('openchat.desktop.prefs.v1.acc-bad', '{not-json')
    const bad = loadUserPrefs('acc-bad')
    assert.equal(bad.listWidth, 292)
    assert.equal(bad.sendMode, 'enter')

    assert.ok(estimateAccountStorageBytes('acc-alice') > 50)
    assert.equal(estimateAccountStorageBytes(''), 0)
  } finally {
    if (prevStorage === undefined) delete globalThis.localStorage
    else globalThis.localStorage = prevStorage
  }
})

test('avatarStyleFor / formatFileSize / formatDateDivider 边界行为安全稳定', () => {
  assert.equal(avatarStyleFor('alice'), avatarStyleFor('alice'))
  assert.match(avatarStyleFor('alice'), /^background:linear-gradient\(/)

  assert.equal(formatFileSize(512), '512 B')
  assert.equal(formatFileSize(2048), '2.0 KB')
  assert.equal(formatFileSize(3 * 1024 * 1024), '3.00 MB')

  const nowIso = new Date().toISOString()
  assert.equal(formatDateDivider(nowIso), '今天')
  const yesterdayIso = new Date(Date.now() - 86400000).toISOString()
  assert.equal(formatDateDivider(yesterdayIso), '昨天')
  assert.equal(formatDateDivider('2025-01-15T12:00:00.000Z'), '2025-01-15')

  // 畸形日期不得返回 NaN-NaN-NaN，也不能透出未转义标签
  const invalid = formatDateDivider('<img src=x onerror=alert(1)>')
  assert.ok(!invalid.includes('NaN'), `非法日期不得产出 NaN，实际：${invalid}`)
  assert.ok(!invalid.includes('<'), `非法日期不得透出原始 HTML 标签，实际：${invalid}`)
})

test('deriveAgeAndZodiac / formatGenderLabel / sanitizeExternalUrl 校验生日边界与外链协议', () => {
  assert.equal(formatGenderLabel('male'), '男')
  assert.equal(formatGenderLabel('female'), '女')
  assert.equal(formatGenderLabel('other'), '其他')
  assert.equal(formatGenderLabel('unspecified'), '')
  assert.equal(formatGenderLabel(null), '')

  const refNow = new Date(Date.UTC(2026, 11, 7)) // 2026-12-07
  assert.deepEqual(deriveAgeAndZodiac('1999-12-07', refNow), {
    age: 27,
    zodiac: '射手座',
    monthDay: '12月07日',
  })
  assert.deepEqual(deriveAgeAndZodiac('1999-12-08', refNow), {
    age: 26,
    zodiac: '射手座',
    monthDay: '12月08日',
  })
  assert.equal(deriveAgeAndZodiac('2001-02-29', refNow), null) // 非闰年 2/29
  assert.equal(deriveAgeAndZodiac('2099-01-01', refNow), null) // 未来日期
  assert.equal(deriveAgeAndZodiac('<script>', refNow), null)

  assert.equal(sanitizeExternalUrl('javascript:alert(1)'), '')
  assert.equal(sanitizeExternalUrl('data:text/html,hi'), '')
  assert.equal(sanitizeExternalUrl('ftp://example.com'), '')
  assert.equal(sanitizeExternalUrl('https://openchat.example/home'), 'https://openchat.example/home')
})

test('collectMomentActivityAlerts 覆盖新赞告警、取消后重赞再提醒、首次 24h 内不吞提醒及本人过滤', () => {
  const nowMs = Date.UTC(2026, 11, 7, 12, 0, 0)
  const freshIso = new Date(nowMs - 5 * 60 * 1000).toISOString() // 5 分钟前
  const staleIso = new Date(nowMs - 48 * 3600 * 1000).toISOString() // 48 小时前
  const relikeIso = new Date(nowMs - 10 * 1000).toISOString() // 10 秒前重新点赞

  const baseMoment = {
    moment_id: 'mom-1',
    author_account_id: 'acc-me',
    content: '今天天气不错',
    likes: [
      { account_id: 'acc-me', display_name: '我', created_at: freshIso },
      { account_id: 'acc-friend', display_name: '小李', created_at: freshIso },
      { account_id: 'acc-old', display_name: '老王', created_at: staleIso },
    ],
    comments: [
      { comment_id: 'cmt-1', author_account_id: 'acc-friend', author_display_name: '小李', content: '真棒', created_at: freshIso },
    ],
  }

  // 场景 1：首次冷启动（未初始化）不得吞掉最近 24h 内的赞和评论，同时超 24h 老赞自动入基线
  const cold = collectMomentActivityAlerts({
    moments: [baseMoment],
    myAccountId: 'acc-me',
    seenActivity: null,
    nowMs,
  })
  assert.equal(cold.unreadAlerts.length, 2, '冷启动应包含 5 分钟前的新赞与新评，并过滤本人自赞与 48h 前老赞')
  assert.ok(cold.unreadAlerts.some((a) => a.type === 'like' && a.actorName === '小李'))
  assert.ok(cold.unreadAlerts.some((a) => a.type === 'comment' && a.actorName === '小李'))

  // 场景 2：标为已读后，已读状态应清零未读
  const seenState = {
    initialized: true,
    version: 2,
    likeKeys: cold.allMomentLikeKeys,
    commentIds: cold.allMomentCommentIds,
  }
  const afterRead = collectMomentActivityAlerts({
    moments: [baseMoment],
    myAccountId: 'acc-me',
    seenActivity: seenState,
    nowMs,
  })
  assert.equal(afterRead.unreadAlerts.length, 0)

  // 场景 3：好友取消点赞后再重新点赞（产生新 created_at），必须产生新 key 并再次提醒
  const relikedMoment = {
    ...baseMoment,
    likes: [
      { account_id: 'acc-me', display_name: '我', created_at: freshIso },
      { account_id: 'acc-friend', display_name: '小李', created_at: relikeIso },
      { account_id: 'acc-old', display_name: '老王', created_at: staleIso },
    ],
  }
  assert.notEqual(
    buildMomentLikeKey('mom-1', 'acc-friend', freshIso),
    buildMomentLikeKey('mom-1', 'acc-friend', relikeIso),
  )
  const afterRelike = collectMomentActivityAlerts({
    moments: [relikedMoment],
    myAccountId: 'acc-me',
    seenActivity: seenState,
    nowMs,
  })
  assert.equal(afterRelike.unreadAlerts.length, 1, '取消点赞后重新点赞必须再次产生未读提醒')
  assert.equal(afterRelike.unreadAlerts[0].type, 'like')
  assert.equal(afterRelike.unreadAlerts[0].actorName, '小李')
})

test('多服务器地址规范化、列表持久化、账号与偏好按服务器严格隔离', () => {
  assert.equal(LOCAL_SERVER_KEY, 'local')
  assert.equal(normalizeServerUrl('http://127.0.0.1:18117/'), 'http://127.0.0.1:18117')
  assert.equal(normalizeServerUrl('192.168.1.8:17650/console/app/'), 'http://192.168.1.8:17650')
  assert.equal(normalizeServerUrl('https://chat.example.com:8443/console/'), 'https://chat.example.com:8443')
  assert.equal(normalizeServerUrl('javascript:alert(1)'), '')
  assert.equal(normalizeServerUrl('file:///etc/passwd'), '')
  assert.equal(normalizeServerUrl(''), '')

  assert.equal(buildServerConsoleUrl(''), '/console/')
  assert.equal(buildServerConsoleUrl('http://127.0.0.1:18117/'), 'http://127.0.0.1:18117/console/')

  const mem = createMemoryStorage()
  const prevStorage = globalThis.localStorage
  globalThis.localStorage = mem
  try {
    const initial = loadSavedServers()
    assert.equal(initial.length, 1)
    assert.equal(initial[0].key, 'local')
    assert.equal(initial[0].baseUrl, '')

    const saved = saveSavedServers([
      { key: 'http://127.0.0.1:18117', name: '二号测试服', baseUrl: 'http://127.0.0.1:18117/' },
      { key: 'http://127.0.0.1:18117', name: '重复项', baseUrl: 'http://127.0.0.1:18117' },
      { key: 'bad', name: '非法协议', baseUrl: 'javascript:alert(1)' },
    ])
    assert.equal(saved[0].key, 'local')
    assert.equal(saved.length, 2)
    assert.equal(saved[1].baseUrl, 'http://127.0.0.1:18117')

    const reloaded = loadSavedServers()
    assert.equal(reloaded.length, 2)
    assert.equal(reloaded[1].name, '二号测试服')
  } finally {
    if (prevStorage === undefined) delete globalThis.localStorage
    else globalThis.localStorage = prevStorage
  }

  const mixedAccounts = [
    { account_id: 'acc-legacy', username: 'legacy' }, // 老数据缺省 server_key 应归属 local
    { account_id: 'acc-local', username: 'alice', server_key: 'local' },
    { account_id: 'acc-remote', username: 'bob', server_key: 'http://127.0.0.1:18117' },
  ]
  assert.deepEqual(
    filterAccountsByServer(mixedAccounts, 'local').map((a) => a.account_id),
    ['acc-legacy', 'acc-local'],
  )
  assert.deepEqual(
    filterAccountsByServer(mixedAccounts, 'http://127.0.0.1:18117').map((a) => a.account_id),
    ['acc-remote'],
  )

  assert.equal(serverScopedPrefsKey('acc-1', 'local'), 'acc-1')
  assert.equal(serverScopedPrefsKey('acc-1', 'http://127.0.0.1:18117'), 'http://127.0.0.1:18117::acc-1')
  assert.equal(serverScopedPrefsKey('', 'local'), '')
})

test('isMobileViewport 与 resolveMobileChatPaneMode 正确判定手机单屏聊天模式并具备返回 SVG 图标', () => {
  assert.equal(isMobileViewport(360), true)
  assert.equal(isMobileViewport(768), true)
  assert.equal(isMobileViewport(769), false)
  assert.equal(isMobileViewport(1280), false)

  assert.equal(
    resolveMobileChatPaneMode({ isMobile: false, nav: 'chats', hasActiveChat: true, mobileChatOpen: false }),
    'split',
  )
  assert.equal(
    resolveMobileChatPaneMode({ isMobile: true, nav: 'chats', hasActiveChat: false, mobileChatOpen: false }),
    'list',
  )
  assert.equal(
    resolveMobileChatPaneMode({ isMobile: true, nav: 'chats', hasActiveChat: true, mobileChatOpen: false }),
    'list',
  )
  assert.equal(
    resolveMobileChatPaneMode({ isMobile: true, nav: 'chats', hasActiveChat: true, mobileChatOpen: true }),
    'chat',
  )
  assert.equal(
    resolveMobileChatPaneMode({ isMobile: true, nav: 'moments', hasActiveChat: true, mobileChatOpen: true }),
    'page',
  )
  assert.ok(typeof ICONS.back === 'string' && ICONS.back.startsWith('<svg '), '必须提供纯 SVG 返回图标 ICONS.back')
})
