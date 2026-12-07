import test from 'node:test'
import assert from 'node:assert/strict'

import {
  EMOJI_GROUPS,
  ICONS,
  avatarStyleFor,
  deriveAgeAndZodiac,
  encodePcmToWav,
  estimateAccountStorageBytes,
  formatDateDivider,
  formatFileSize,
  formatGenderLabel,
  hashPin,
  loadUserPrefs,
  parseWavDurationMs,
  sanitizeExternalUrl,
  saveUserPrefs,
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
